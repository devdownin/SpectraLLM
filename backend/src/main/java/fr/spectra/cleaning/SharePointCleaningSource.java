package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Source SharePoint Online via Microsoft Graph en lecture seule stricte (Lot 3 — L3-2, L3-3, §4.16).
 *
 * <ul>
 *   <li>Authentification Entra ID par variables d'environnement uniquement (zéro secret en base/logs/exports).</li>
 *   <li>Uniquement des requêtes HTTP {@code GET} vers Microsoft Graph (zéro écriture).</li>
 *   <li>Gestion des réponses {@code 429} / {@code 503} avec respect de {@code Retry-After}.</li>
 *   <li>Parcours par niveaux ou {@code delta}, identité {@code driveId:itemId}, comptage des raccourcis
 *       {@code remoteItem} et carnets OneNote ignorés.</li>
 * </ul>
 */
@Component
public class SharePointCleaningSource implements CleaningSource {

    private static final Logger log = LoggerFactory.getLogger(SharePointCleaningSource.class);
    private static final int MAX_THROTTLE_RETRIES = 5;

    public static class SharePointAccessRevokedException extends IOException {
        public SharePointAccessRevokedException(String message) { super(message); }
    }

    public record ConnectionTestResult(String status, String message, String siteId, int driveCount) {}

    public record SharePointWalkedFile(
            String relativePath,
            String fileName,
            String extension,
            long sizeBytes,
            Instant modifiedAt,
            String externalId, // driveId:itemId
            String driveId,
            String itemId,
            String quickXorHash,
            String webUrl,
            String etag
    ) {}

    public record SharePointWalkSummary(
            String deltaToken,
            long skippedShortcuts,
            long skippedOneNote,
            boolean throttled
    ) {}

    @FunctionalInterface
    public interface SharePointWalkVisitor {
        boolean onFile(SharePointWalkedFile file);
    }

    private record CachedToken(String accessToken, Instant expiresAt) {}

    private final CleaningProperties properties;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, CachedToken> tokenCache = new ConcurrentHashMap<>();
    private volatile Function<String, String> envResolver = System::getenv;

    public SharePointCleaningSource(CleaningProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** Hook réservé aux tests pour résoudre les variables d'environnement sans exposer de secrets. */
    void setEnvResolverForTests(Function<String, String> resolver) {
        this.envResolver = resolver != null ? resolver : System::getenv;
        this.tokenCache.clear();
    }

    public void clearTokenCache() {
        this.tokenCache.clear();
    }

    public boolean isEnabledAndConfigured() {
        CleaningProperties.SharePointProperties sp = properties.getSharepoint();
        return sp.isEnabled() && !sp.getConnections().isEmpty();
    }

    public Optional<CleaningProperties.SharePointConnectionConfig> findConnection(String connectionId) {
        if (connectionId == null || connectionId.isBlank()) return Optional.empty();
        return properties.getSharepoint().getConnections().stream()
                .filter(c -> connectionId.equals(c.getId()))
                .findFirst();
    }

    public boolean isSiteAllowed(CleaningProperties.SharePointConnectionConfig conn, String siteUrl) {
        if (conn == null || siteUrl == null || siteUrl.isBlank()) return false;
        String norm = normalizeUrl(siteUrl);
        return conn.getSites().stream().anyMatch(s -> normalizeUrl(s.getUrl()).equals(norm));
    }

    // ── L3-2: Test de connexion par site ─────────────────────────────────────

    public ConnectionTestResult testConnection(String connectionId, String siteUrl) {
        CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId)
                .orElseThrow(() -> new IllegalArgumentException("Connexion SharePoint inconnue : " + connectionId));
        if (siteUrl != null && !siteUrl.isBlank() && !isSiteAllowed(conn, siteUrl)) {
            return new ConnectionTestResult("SITE_NOT_GRANTED",
                    "Ce site ne figure pas dans la liste des sites SharePoint autorisés par l'administrateur.", null, 0);
        }
        String targetSiteUrl = (siteUrl != null && !siteUrl.isBlank())
                ? siteUrl
                : (conn.getSites().isEmpty() ? null : conn.getSites().get(0).getUrl());
        if (targetSiteUrl == null || targetSiteUrl.isBlank()) {
            return new ConnectionTestResult("SITE_NOT_FOUND", "Aucun site configuré pour cette connexion.", null, 0);
        }

        String token;
        try {
            token = acquireAccessToken(conn, true);
        } catch (EntraCertificate.InvalidCertificateException e) {
            return new ConnectionTestResult("INVALID_CREDENTIALS", e.getMessage(), null, 0);
        } catch (IllegalStateException e) {
            return new ConnectionTestResult("INVALID_CREDENTIALS",
                    "Identifiants Entra ID refusés : vérifiez tenantId, clientId et la variable d'environnement du secret/certificat.",
                    null, 0);
        } catch (IOException e) {
            return new ConnectionTestResult("INVALID_CREDENTIALS",
                    "Impossible d'obtenir un jeton Entra ID : " + e.getMessage(), null, 0);
        }

        try {
            String sitePath = toGraphSiteLookupPath(targetSiteUrl);
            HttpResponse<String> resp = sendGraphGet(token, sitePath, null);
            int code = resp.statusCode();
            if (code == 401) {
                return new ConnectionTestResult("INVALID_CREDENTIALS",
                        "Identifiants Entra ID refusés par Microsoft Graph.", null, 0);
            }
            if (code == 403) {
                return new ConnectionTestResult("SITE_NOT_GRANTED",
                        "Site non accordé à l'application Entra ID (vérifiez la permission Sites.Selected en lecture pour ce site).",
                        null, 0);
            }
            if (code == 404) {
                return new ConnectionTestResult("SITE_NOT_FOUND",
                        "Site SharePoint introuvable à l'adresse configurée.", null, 0);
            }
            if (code >= 200 && code < 300) {
                JsonNode node = mapper.readTree(resp.body());
                String siteId = node.path("id").asText("");
                int driveCount = 0;
                if (!siteId.isBlank()) {
                    HttpResponse<String> drivesResp = sendGraphGet(token, "/sites/" + urlEncode(siteId) + "/drives", null);
                    if (drivesResp.statusCode() >= 200 && drivesResp.statusCode() < 300) {
                        JsonNode values = mapper.readTree(drivesResp.body()).path("value");
                        if (values.isArray()) driveCount = values.size();
                    }
                }
                return new ConnectionTestResult("OK", "Connexion SharePoint vérifiée en lecture seule.", siteId, driveCount);
            }
            return new ConnectionTestResult("ERROR", "Réponse inattendue de Microsoft Graph (HTTP " + code + ").", null, 0);
        } catch (Exception e) {
            return new ConnectionTestResult("ERROR", "Erreur de communication Microsoft Graph : " + e.getClass().getSimpleName(), null, 0);
        }
    }

    // ── Browsing pour le sélecteur UI (§4.11 / L3-7) ─────────────────────────

    public FolderListResult listNodes(String connectionId, String parent, String q, int limit) {
        if (!isEnabledAndConfigured()) {
            return new FolderListResult(List.of(), false, 0);
        }
        int safeLimit = Math.max(1, Math.min(LocalCleaningSource.MAX_SUBFOLDERS_PER_LEVEL, limit <= 0 ? 100 : limit));
        String needle = q != null && !q.isBlank() ? q.trim().toLowerCase(Locale.ROOT) : null;

        if (connectionId == null || connectionId.isBlank()) {
            List<FolderEntry> entries = properties.getSharepoint().getConnections().stream()
                    .map(c -> new FolderEntry("conn:" + c.getId(), c.getId(),
                            c.getLabel() != null && !c.getLabel().isBlank() ? c.getLabel() : c.getId(), true))
                    .filter(e -> needle == null || e.label().toLowerCase(Locale.ROOT).contains(needle))
                    .limit(safeLimit)
                    .toList();
            return new FolderListResult(entries, false, entries.size());
        }

        CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId)
                .orElseThrow(() -> new IllegalArgumentException("Connexion SharePoint inconnue : " + connectionId));

        if (parent == null || parent.isBlank()) {
            List<FolderEntry> sites = conn.getSites().stream()
                    .map(s -> new FolderEntry("site:" + s.getUrl(), s.getUrl(),
                            s.getLabel() != null && !s.getLabel().isBlank() ? s.getLabel() : s.getUrl(), true))
                    .filter(e -> needle == null || e.label().toLowerCase(Locale.ROOT).contains(needle))
                    .limit(safeLimit)
                    .toList();
            return new FolderListResult(sites, false, sites.size());
        }

        try {
            String token = acquireAccessToken(conn, false);
            List<FolderEntry> out = new ArrayList<>();
            if (parent.startsWith("site:")) {
                String siteUrl = parent.substring("site:".length());
                if (!isSiteAllowed(conn, siteUrl)) {
                    throw new IllegalArgumentException("Site SharePoint non autorisé");
                }
                HttpResponse<String> siteResp = sendGraphGet(token, toGraphSiteLookupPath(siteUrl), null);
                if (siteResp.statusCode() < 200 || siteResp.statusCode() >= 300) {
                    throw new IllegalArgumentException("Impossible d'accéder au site SharePoint (HTTP " + siteResp.statusCode() + ")");
                }
                String siteId = mapper.readTree(siteResp.body()).path("id").asText();
                HttpResponse<String> drivesResp = sendGraphGet(token, "/sites/" + urlEncode(siteId) + "/drives", null);
                if (drivesResp.statusCode() >= 200 && drivesResp.statusCode() < 300) {
                    for (JsonNode d : mapper.readTree(drivesResp.body()).path("value")) {
                        String dId = d.path("id").asText();
                        String dName = d.path("name").asText(dId);
                        if (needle != null && !dName.toLowerCase(Locale.ROOT).contains(needle)) continue;
                        out.add(new FolderEntry("drive:" + dId, dName, dName, true));
                    }
                }
            } else if (parent.startsWith("drive:") || parent.startsWith("item:")) {
                String driveId;
                String graphPath;
                if (parent.startsWith("drive:")) {
                    driveId = parent.substring("drive:".length());
                    graphPath = "/drives/" + urlEncode(driveId) + "/root/children?$select=id,name,folder";
                } else {
                    String rest = parent.substring("item:".length());
                    int sep = rest.indexOf(':');
                    if (sep <= 0) throw new IllegalArgumentException("Identifiant de dossier SharePoint invalide");
                    driveId = rest.substring(0, sep);
                    String itemId = rest.substring(sep + 1);
                    graphPath = "/drives/" + urlEncode(driveId) + "/items/" + urlEncode(itemId) + "/children?$select=id,name,folder";
                }
                HttpResponse<String> resp = sendGraphGet(token, graphPath, null);
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    for (JsonNode child : mapper.readTree(resp.body()).path("value")) {
                        if (!child.has("folder")) continue;
                        String cId = child.path("id").asText();
                        String cName = child.path("name").asText(cId);
                        if (needle != null && !cName.toLowerCase(Locale.ROOT).contains(needle)) continue;
                        int childCount = child.path("folder").path("childCount").asInt(0);
                        out.add(new FolderEntry("item:" + driveId + ":" + cId, cName, cName, childCount > 0));
                    }
                }
            }
            boolean truncated = out.size() > safeLimit;
            return new FolderListResult(truncated ? out.subList(0, safeLimit) : out, truncated, out.size());
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Erreur de navigation SharePoint : " + e.getMessage(), e);
        }
    }

    // ── L3-3: Parcours Microsoft Graph (delta ou niveaux) ────────────────────

    public SharePointWalkSummary walkSharePointFolder(
            String connectionId,
            String driveId,
            String itemId,
            String previousDeltaToken,
            List<String> excludePatterns,
            BooleanSupplier cancelled,
            Consumer<String> onThrottled,
            SharePointWalkVisitor visitor) throws IOException {

        CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId)
                .orElseThrow(() -> new IOException("Connexion SharePoint introuvable : " + connectionId));
        String token = acquireAccessToken(conn, false);

        List<PathMatcher> excludeMatchers = buildMatchers(excludePatterns);
        long[] skippedShortcuts = {0L};
        long[] skippedOneNote = {0L};
        boolean[] throttled = {false};
        Consumer<String> throttleHook = msg -> {
            throttled[0] = true;
            if (onThrottled != null) onThrottled.accept(msg);
        };

        String newDeltaToken = previousDeltaToken;

        if (itemId == null || itemId.isBlank() || "root".equalsIgnoreCase(itemId)) {
            // Library-wide walk via Microsoft Graph delta endpoint (§4.16.3)
            String nextUrl = (previousDeltaToken != null && !previousDeltaToken.isBlank())
                    ? previousDeltaToken
                    : "/drives/" + urlEncode(driveId) + "/root/delta";
            while (nextUrl != null && !cancelled.getAsBoolean()) {
                HttpResponse<String> resp = sendGraphGet(token, nextUrl, throttleHook);
                checkWalkStatus(resp.statusCode());
                JsonNode root = mapper.readTree(resp.body());
                for (JsonNode item : root.path("value")) {
                    if (cancelled.getAsBoolean()) break;
                    if (!processGraphItem(item, driveId, "", excludeMatchers, skippedShortcuts, skippedOneNote, visitor)) {
                        return new SharePointWalkSummary(newDeltaToken, skippedShortcuts[0], skippedOneNote[0], throttled[0]);
                    }
                }
                if (root.has("@odata.nextLink")) {
                    nextUrl = root.path("@odata.nextLink").asText(null);
                } else {
                    if (root.has("@odata.deltaLink")) {
                        newDeltaToken = root.path("@odata.deltaLink").asText(null);
                    }
                    nextUrl = null;
                }
            }
        } else {
            // Subfolder level-by-level walk via /children (§4.16.3)
            Deque<String[]> queue = new ArrayDeque<>();
            queue.add(new String[]{itemId, ""});
            while (!queue.isEmpty() && !cancelled.getAsBoolean()) {
                String[] current = queue.poll();
                String curId = current[0];
                String prefix = current[1];
                String nextUrl = "/drives/" + urlEncode(driveId) + "/items/" + urlEncode(curId) + "/children";
                while (nextUrl != null && !cancelled.getAsBoolean()) {
                    HttpResponse<String> resp = sendGraphGet(token, nextUrl, throttleHook);
                    checkWalkStatus(resp.statusCode());
                    JsonNode root = mapper.readTree(resp.body());
                    for (JsonNode item : root.path("value")) {
                        if (cancelled.getAsBoolean()) break;
                        if (item.has("remoteItem")) {
                            skippedShortcuts[0]++;
                            continue;
                        }
                        if (isOneNote(item)) {
                            skippedOneNote[0]++;
                            continue;
                        }
                        String name = item.path("name").asText("");
                        String rel = prefix.isEmpty() ? name : (prefix + "/" + name);
                        if (item.has("folder")) {
                            if (!isExcluded(rel, excludeMatchers)) {
                                queue.add(new String[]{item.path("id").asText(), rel});
                            }
                            continue;
                        }
                        if (!processGraphItem(item, driveId, prefix, excludeMatchers, skippedShortcuts, skippedOneNote, visitor)) {
                            return new SharePointWalkSummary(newDeltaToken, skippedShortcuts[0], skippedOneNote[0], throttled[0]);
                        }
                    }
                    nextUrl = root.has("@odata.nextLink") ? root.path("@odata.nextLink").asText(null) : null;
                }
            }
        }

        return new SharePointWalkSummary(newDeltaToken, skippedShortcuts[0], skippedOneNote[0], throttled[0]);
    }

    private boolean processGraphItem(
            JsonNode item,
            String driveId,
            String forcedPrefix,
            List<PathMatcher> excludeMatchers,
            long[] skippedShortcuts,
            long[] skippedOneNote,
            SharePointWalkVisitor visitor) {
        if (item.has("deleted")) return true;
        if (item.has("remoteItem")) {
            skippedShortcuts[0]++;
            return true;
        }
        if (isOneNote(item)) {
            skippedOneNote[0]++;
            return true;
        }
        if (item.has("folder") || !item.has("file")) return true;

        String name = item.path("name").asText("");
        String relPath = buildRelativePath(item, forcedPrefix, name);
        if (isExcluded(relPath, excludeMatchers)) return true;

        String itemId = item.path("id").asText();
        long size = item.path("size").asLong(0L);
        Instant modified = null;
        String modRaw = item.path("lastModifiedDateTime").asText(null);
        if (modRaw != null && !modRaw.isBlank()) {
            try { modified = Instant.parse(modRaw); } catch (Exception ignored) {}
        }
        String quickXor = item.path("file").path("hashes").path("quickXorHash").asText(null);
        if (quickXor != null && quickXor.isBlank()) quickXor = null;
        String webUrl = item.path("webUrl").asText(null);
        String etag = item.path("eTag").asText(null);
        String ext = extractExtension(name);

        return visitor.onFile(new SharePointWalkedFile(
                relPath, name, ext, size, modified,
                driveId + ":" + itemId, driveId, itemId,
                quickXor, webUrl, etag));
    }

    /** Ouvre le contenu d'un fichier SharePoint en flux direct (zéro fichier temporaire laissé sur disque). */
    public InputStream openSharePointStream(String connectionId, String driveId, String itemId) throws IOException {
        CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId)
                .orElseThrow(() -> new IOException("Connexion SharePoint introuvable : " + connectionId));
        String token = acquireAccessToken(conn, false);
        String url = resolveGraphUrl("/drives/" + urlEncode(driveId) + "/items/" + urlEncode(itemId) + "/content");

        for (int attempt = 0; attempt <= MAX_THROTTLE_RETRIES; attempt++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .timeout(Duration.ofSeconds(60))
                    .build();
            try {
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int code = resp.statusCode();
                if ((code == 429 || code == 503) && attempt < MAX_THROTTLE_RETRIES) {
                    try (InputStream ignored = resp.body()) {}
                    sleepRetryAfter(resp.headers().firstValue("Retry-After").orElse("1"), null);
                    continue;
                }
                if (code >= 200 && code < 300) {
                    return resp.body();
                }
                try (InputStream ignored = resp.body()) {}
                throw new IOException("Téléchargement SharePoint refusé (HTTP " + code + ")");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Téléchargement SharePoint interrompu", e);
            }
        }
        throw new IOException("Téléchargement SharePoint expiré après limitation 429/503");
    }

    /** Lit l'étiquette de rétention d'un fichier SharePoint (§4.16.6, L3-6). Retourne null si absente, "UNREADABLE" si illisible. */
    public String fetchRetentionLabel(String connectionId, String driveId, String itemId) {
        try {
            CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId).orElse(null);
            if (conn == null) return "UNREADABLE";
            String token = acquireAccessToken(conn, false);
            HttpResponse<String> resp = sendGraphGet(token,
                    "/drives/" + urlEncode(driveId) + "/items/" + urlEncode(itemId) + "/retentionLabel", null);
            if (resp.statusCode() == 404) return null;
            if (resp.statusCode() == 403 || resp.statusCode() == 401) return "UNREADABLE";
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode node = mapper.readTree(resp.body());
                String name = node.path("name").asText(null);
                return (name != null && !name.isBlank()) ? name : null;
            }
            return "UNREADABLE";
        } catch (Exception e) {
            return "UNREADABLE";
        }
    }

    /**
     * Versions natives SharePoint d'un fichier (§4.16.5) : nombre total (version courante incluse)
     * et volume cumulé des versions antérieures. Les pages {@code @odata.nextLink} sont suivies,
     * uniquement si elles restent sur l'hôte Microsoft Graph configuré (jeton jamais envoyé ailleurs).
     */
    public record NativeVersions(int count, long olderVersionsBytes) {}

    /** Nombre maximal de pages {@code /versions} lues pour un même fichier (garde-fou). */
    static final int MAX_VERSION_PAGES = 50;

    /** Lit les versions natives SharePoint (appelé uniquement pour les membres d'une famille — §4.16.5). Null si illisible. */
    public NativeVersions fetchNativeVersions(String connectionId, String driveId, String itemId) {
        try {
            CleaningProperties.SharePointConnectionConfig conn = findConnection(connectionId).orElse(null);
            if (conn == null) return null;
            String token = acquireAccessToken(conn, false);
            String next = "/drives/" + urlEncode(driveId) + "/items/" + urlEncode(itemId)
                    + "/versions?$select=id,size,lastModifiedDateTime";
            int count = 0;
            long totalBytes = 0L;
            long currentSize = -1L;
            String currentModified = null;
            for (int page = 0; next != null && page < MAX_VERSION_PAGES; page++) {
                HttpResponse<String> resp = sendGraphGet(token, next, null);
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) return null;
                JsonNode root = mapper.readTree(resp.body());
                JsonNode arr = root.path("value");
                if (!arr.isArray()) return null;
                for (JsonNode v : arr) {
                    count++;
                    long size = Math.max(0L, v.path("size").asLong(0L));
                    totalBytes += size;
                    // Version courante = la plus récente (ISO-8601 UTC : l'ordre lexicographique suit l'ordre chronologique).
                    String mod = v.path("lastModifiedDateTime").asText("");
                    if (currentSize < 0 || mod.compareTo(currentModified) > 0) {
                        currentSize = size;
                        currentModified = mod;
                    }
                }
                String link = root.path("@odata.nextLink").asText(null);
                next = (link != null && !link.isBlank() && isTrustedGraphUrl(link)) ? link : null;
            }
            long older = count > 1 ? Math.max(0L, totalBytes - Math.max(0L, currentSize)) : 0L;
            return new NativeVersions(count, older);
        } catch (Exception e) {
            return null;
        }
    }

    /** Lit le nombre de versions natives SharePoint (version courante incluse). */
    public Integer fetchNativeVersionCount(String connectionId, String driveId, String itemId) {
        NativeVersions v = fetchNativeVersions(connectionId, driveId, itemId);
        return v != null ? v.count() : null;
    }

    /** Vrai si l'URL absolue pointe vers le même schéma/hôte/port que l'URL Graph configurée. */
    private boolean isTrustedGraphUrl(String url) {
        try {
            URI target = URI.create(url);
            URI base = URI.create(properties.getSharepoint().getGraphBaseUrl());
            return target.getScheme() != null && target.getScheme().equalsIgnoreCase(base.getScheme())
                    && target.getHost() != null && target.getHost().equalsIgnoreCase(base.getHost())
                    && target.getPort() == base.getPort();
        } catch (Exception e) {
            return false;
        }
    }

    // ── CleaningSource interface methods ─────────────────────────────────────

    @Override
    public CleaningModels.SourceType sourceType() {
        return CleaningModels.SourceType.SHAREPOINT;
    }

    @Override
    public List<RootInfo> listRoots() {
        if (!isEnabledAndConfigured()) return List.of();
        List<RootInfo> out = new ArrayList<>();
        for (CleaningProperties.SharePointConnectionConfig conn : properties.getSharepoint().getConnections()) {
            for (CleaningProperties.SharePointSiteConfig site : conn.getSites()) {
                out.add(new RootInfo(
                        conn.getId() + ":" + site.getUrl(),
                        site.getLabel() != null && !site.getLabel().isBlank() ? site.getLabel() : site.getUrl(),
                        site.getUrl(),
                        site.getUrl(),
                        true,
                        true));
            }
        }
        return out;
    }

    @Override
    public FolderListResult listSubfolders(String parent, String q, int limit) {
        return listNodes(null, parent, q, limit);
    }

    @Override
    public Path resolveAndValidateFolder(String folderPath) {
        throw new UnsupportedOperationException("Utiliser walkSharePointFolder pour les sources SharePoint.");
    }

    @Override
    public void walk(Path validatedRoot, List<String> excludePatterns, BooleanSupplier cancelled, WalkVisitor visitor) {
        throw new UnsupportedOperationException("Utiliser walkSharePointFolder pour les sources SharePoint.");
    }

    @Override
    public InputStream openStream(Path file) {
        throw new UnsupportedOperationException("Utiliser openSharePointStream pour les sources SharePoint.");
    }

    @Override
    public Optional<String> resolveDisplayPath(String serverPath) {
        return Optional.ofNullable(serverPath);
    }

    // ── Internal HTTP & OAuth2 helpers ───────────────────────────────────────

    private String acquireAccessToken(CleaningProperties.SharePointConnectionConfig conn, boolean forceRefresh) throws IOException {
        if (!forceRefresh) {
            CachedToken cached = tokenCache.get(conn.getId());
            if (cached != null && cached.expiresAt().isAfter(Instant.now().plusSeconds(60))) {
                return cached.accessToken();
            }
        }
        String secretEnv = conn.getSecretEnv();
        String certEnv = conn.getCertificateEnv();
        String secretVal = (secretEnv != null && !secretEnv.isBlank()) ? envResolver.apply(secretEnv) : null;
        boolean useSecret = secretVal != null && !secretVal.isBlank();
        String certVal = !useSecret && certEnv != null && !certEnv.isBlank() ? envResolver.apply(certEnv) : null;
        if (!useSecret && (certVal == null || certVal.isBlank())) {
            throw new IllegalStateException("Variable d'environnement secret/certificat non définie pour la connexion " + conn.getId());
        }

        String tokenUrl = properties.getSharepoint().getTokenEndpointTemplate()
                .replace("{tenantId}", conn.getTenantId() != null ? conn.getTenantId() : "common");

        String clientId = conn.getClientId() != null ? conn.getClientId() : "";
        String credential;
        if (useSecret) {
            credential = "&client_secret=" + urlEncode(secretVal);
        } else {
            // Relu à chaque jeton : un certificat renouvelé sur disque est pris en compte sans redémarrage.
            Instant now = Instant.now();
            credential = "&client_assertion_type=" + urlEncode("urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                    + "&client_assertion=" + urlEncode(EntraCertificate.load(certVal, now).clientAssertion(clientId, tokenUrl, now));
        }
        String form = "grant_type=client_credentials"
                + "&client_id=" + urlEncode(clientId)
                + credential
                + "&scope=" + urlEncode("https://graph.microsoft.com/.default");

        HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .timeout(Duration.ofSeconds(20))
                .build();
        try {
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 400 || resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw new IllegalStateException("Identifiants Entra ID refusés (HTTP " + resp.statusCode() + ")");
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Erreur serveur de jetons Entra ID (HTTP " + resp.statusCode() + ")");
            }
            JsonNode json = mapper.readTree(resp.body());
            String accessToken = json.path("access_token").asText(null);
            long expiresIn = json.path("expires_in").asLong(3600L);
            if (accessToken == null || accessToken.isBlank()) {
                throw new IllegalStateException("Réponse Entra ID sans access_token");
            }
            tokenCache.put(conn.getId(), new CachedToken(accessToken, Instant.now().plusSeconds(expiresIn)));
            return accessToken;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Acquisition du jeton Entra ID interrompue", e);
        }
    }

    private HttpResponse<String> sendGraphGet(String token, String pathOrUrl, Consumer<String> onThrottled) throws IOException {
        String url = resolveGraphUrl(pathOrUrl);
        for (int attempt = 0; attempt <= MAX_THROTTLE_RETRIES; attempt++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(Duration.ofSeconds(30))
                    .build();
            try {
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                if ((code == 429 || code == 503) && attempt < MAX_THROTTLE_RETRIES) {
                    String retryAfter = resp.headers().firstValue("Retry-After").orElse("1");
                    log.debug("Module Désherber : SharePoint HTTP {} (Retry-After={}), nouvelle tentative {}/{}",
                            code, retryAfter, attempt + 1, MAX_THROTTLE_RETRIES);
                    sleepRetryAfter(retryAfter, onThrottled);
                    continue;
                }
                return resp;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Requête Microsoft Graph interrompue", e);
            }
        }
        throw new IOException("Limitation SharePoint 429/503 persistante");
    }

    private void sleepRetryAfter(String retryAfterHeader, Consumer<String> onThrottled) throws IOException {
        if (onThrottled != null) {
            onThrottled.accept("SharePoint demande de patienter");
        }
        long seconds = 1L;
        try { seconds = Math.max(0L, Math.min(60L, Long.parseLong(retryAfterHeader.trim()))); } catch (Exception ignored) {}
        long delayMs = seconds * properties.getSharepoint().getRetryBaseDelayMs();
        if (delayMs > 0L) {
            try { Thread.sleep(delayMs); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Attente Retry-After interrompue", e);
            }
        }
    }

    private void checkWalkStatus(int statusCode) throws IOException {
        if (statusCode == 401 || statusCode == 403) {
            throw new SharePointAccessRevokedException("Accès SharePoint retiré ou refusé en cours d'analyse (HTTP " + statusCode + ").");
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw new IOException("Erreur Microsoft Graph lors du parcours (HTTP " + statusCode + ").");
        }
    }

    private String resolveGraphUrl(String pathOrUrl) {
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) return pathOrUrl;
        String base = properties.getSharepoint().getGraphBaseUrl();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return pathOrUrl.startsWith("/") ? (base + pathOrUrl) : (base + "/" + pathOrUrl);
    }

    private static String toGraphSiteLookupPath(String siteUrl) {
        URI uri = URI.create(siteUrl.trim());
        String host = uri.getHost();
        String path = uri.getPath();
        if (path == null || path.isBlank() || "/".equals(path)) {
            return "/sites/" + host;
        }
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return "/sites/" + host + ":" + path;
    }

    private static String buildRelativePath(JsonNode item, String forcedPrefix, String name) {
        if (forcedPrefix != null && !forcedPrefix.isEmpty()) {
            return forcedPrefix + "/" + name;
        }
        String parentPath = item.path("parentReference").path("path").asText("");
        int rootIdx = parentPath.indexOf("root:");
        if (rootIdx >= 0) {
            String sub = parentPath.substring(rootIdx + "root:".length());
            if (sub.startsWith("/")) sub = sub.substring(1);
            if (!sub.isEmpty()) return sub + "/" + name;
        }
        return name;
    }

    private static boolean isOneNote(JsonNode item) {
        if ("oneNote".equalsIgnoreCase(item.path("package").path("type").asText(""))) return true;
        String name = item.path("name").asText("").toLowerCase(Locale.ROOT);
        return name.endsWith(".one") || name.endsWith(".onetoc2");
    }

    private static String extractExtension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static List<PathMatcher> buildMatchers(List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) return List.of();
        List<PathMatcher> out = new ArrayList<>();
        var fs = FileSystems.getDefault();
        for (String p : patterns) {
            if (p == null || p.isBlank()) continue;
            try { out.add(fs.getPathMatcher("glob:" + p.trim())); } catch (Exception ignored) {}
        }
        return out;
    }

    private static boolean isExcluded(String relPath, List<PathMatcher> matchers) {
        if (matchers.isEmpty()) return false;
        Path p = Path.of(relPath);
        Path fn = p.getFileName();
        for (PathMatcher m : matchers) {
            if (m.matches(p) || (fn != null && m.matches(fn))) return true;
        }
        return false;
    }

    private static String normalizeUrl(String url) {
        if (url == null) return "";
        String t = url.trim().toLowerCase(Locale.ROOT);
        return t.endsWith("/") ? t.substring(0, t.length() - 1) : t;
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
