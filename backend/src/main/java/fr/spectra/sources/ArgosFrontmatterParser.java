package fr.spectra.sources;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parseur léger et sûr de l'en-tête YAML {@code argos-rag-doc/v1} produit par Argos Architect
 * ({@code myarchitec rag-export}).
 *
 * <p>N'utilise aucun désérialiseur YAML générique (pas d'instanciation arbitraire) : seules les
 * clés scalaires {@code argos_*} attendues sont lues, bornées en longueur et nettoyées. Un fichier
 * Markdown qui ne porte pas de clé {@code argos_component_id} ni {@code argos_schema} est renvoyé
 * intact afin de ne jamais tronquer une règle horizontale {@code ---} légitime.</p>
 */
public final class ArgosFrontmatterParser {

    static final int MAX_FRONTMATTER_BYTES = 8 * 1024;
    static final int MAX_VALUE_LENGTH = 256;

    private static final Set<String> ALLOWED_KEYS = Set.of(
            "argos_schema",
            "argos_component_id",
            "argos_system",
            "argos_owner",
            "argos_doc_type",
            "argos_commit_sha",
            "argos_generated_at",
            "argos_source_file"
    );

    private ArgosFrontmatterParser() {}

    public record Parsed(
            boolean argosDocument,
            String componentId,
            String docType,
            String commitSha,
            Map<String, String> metadata,
            byte[] cleanContent
    ) {
        static Parsed plain(byte[] original) {
            return new Parsed(false, null, null, null, Map.of(), original);
        }
    }

    public static Parsed parse(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length < 8) {
            return Parsed.plain(rawBytes == null ? new byte[0] : rawBytes);
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        if (!text.startsWith("---\n") && !text.startsWith("---\r\n")) {
            return Parsed.plain(rawBytes);
        }
        int start = text.startsWith("---\r\n") ? 5 : 4;
        int searchLimit = Math.min(text.length(), MAX_FRONTMATTER_BYTES);
        int closingIdx = findClosingFence(text, start, searchLimit);
        if (closingIdx < 0) {
            return Parsed.plain(rawBytes);
        }

        String headerBlock = text.substring(start, closingIdx);
        Map<String, String> rawFields = new LinkedHashMap<>();
        for (String line : headerBlock.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                return Parsed.plain(rawBytes);
            }
            String key = trimmed.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (!ALLOWED_KEYS.contains(key)) {
                continue;
            }
            String value = unquote(trimmed.substring(colon + 1).trim());
            if (!value.isEmpty()) {
                rawFields.put(key, bound(value));
            }
        }

        String componentId = rawFields.get("argos_component_id");
        String schema = rawFields.get("argos_schema");
        if (componentId == null && (schema == null || !schema.startsWith("argos-rag-doc/"))) {
            return Parsed.plain(rawBytes);
        }

        String docType = rawFields.get("argos_doc_type");
        if (docType != null) {
            docType = docType.toUpperCase(Locale.ROOT);
        }
        String commitSha = rawFields.get("argos_commit_sha");

        Map<String, String> metadata = new LinkedHashMap<>();
        putIfPresent(metadata, "argosSchema", schema);
        putIfPresent(metadata, "argosComponentId", componentId);
        putIfPresent(metadata, "argosSystem", rawFields.get("argos_system"));
        putIfPresent(metadata, "argosOwner", rawFields.get("argos_owner"));
        putIfPresent(metadata, "argosDocType", docType);
        putIfPresent(metadata, "argosCommitSha", commitSha);
        putIfPresent(metadata, "argosGeneratedAt", rawFields.get("argos_generated_at"));
        putIfPresent(metadata, "argosSourceFile", rawFields.get("argos_source_file"));

        int bodyStart = skipClosingFence(text, closingIdx);
        String body = text.substring(bodyStart).replaceFirst("^\\R+", "");
        byte[] cleanBytes = body.isBlank() ? rawBytes : body.getBytes(StandardCharsets.UTF_8);

        return new Parsed(true, componentId, docType, commitSha, Map.copyOf(metadata), cleanBytes);
    }

    public static boolean isMarkdownFilename(String filename) {
        if (filename == null) return false;
        String lower = filename.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown");
    }

    private static int findClosingFence(String text, int start, int limit) {
        int pos = start;
        while (pos < limit) {
            int nl = text.indexOf('\n', pos);
            int lineEnd = nl < 0 ? text.length() : nl;
            String line = text.substring(pos, lineEnd);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if ("---".equals(line)) {
                return pos;
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        return -1;
    }

    private static int skipClosingFence(String text, int closingIdx) {
        int nl = text.indexOf('\n', closingIdx);
        return nl < 0 ? text.length() : nl + 1;
    }

    private static String unquote(String raw) {
        if (raw.length() >= 2 && ((raw.startsWith("\"") && raw.endsWith("\""))
                || (raw.startsWith("'") && raw.endsWith("'")))) {
            String inner = raw.substring(1, raw.length() - 1);
            return inner.replace("\\\"", "\"").replace("\\\\", "\\").trim();
        }
        return raw.trim();
    }

    private static String bound(String value) {
        StringBuilder sb = new StringBuilder(Math.min(value.length(), MAX_VALUE_LENGTH));
        for (int i = 0; i < value.length() && sb.length() < MAX_VALUE_LENGTH; i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c != 0x7f) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static void putIfPresent(Map<String, String> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
}
