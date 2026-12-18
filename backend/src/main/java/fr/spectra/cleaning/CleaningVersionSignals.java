package fr.spectra.cleaning;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extraction d'indices normalisés de version (L6-1 — §4.15.1, §4.15.2).
 *
 * <p>Garantie stricte : seules des valeurs normalisées (type, valeur, force) sont produites et
 * sérialisées en JSON ; <strong>aucun extrait de texte brut</strong> n'est jamais enregistré.</p>
 */
public final class CleaningVersionSignals {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Explicit version markers in filenames: v2, V1.3, version 4, version_3.2, rev B, rev. 2, ind. C, indice 2
    private static final Pattern NAME_VERSION_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s_\\-.])(?:version|ver\\.?|v|rev\\.?|indice|ind\\.?)\\s*[._\\-]?\\s*(\\d+(?:\\.\\d+){0,2}|[a-z])(?=$|[\\s_\\-.])");

    // Status words in filenames
    private static final Pattern NAME_STATUS_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s_\\-.])(brouillon|draft|final|d[eé]finitif|ancien|old|obsol[eè]te)(?=$|[\\s_\\-.])");

    // Copy markers in filenames: (1), - Copie, _copy
    private static final Pattern NAME_COPY_PATTERN = Pattern.compile(
            "(?i)(?:\\s*[-_]?\\s*(?:copie|copy)(?:\\s*\\d*)?|\\s*\\(\\d+\\))(?=$|[\\s_\\-.])");

    // Archive folder segments
    private static final Pattern ARCHIVE_FOLDER_PATTERN = Pattern.compile(
            "(?i)(?:^|/)(?:archives?|anciens?|old|obsol[eè]tes?)(?:/|$)");

    // Text signals (applied on normalized lowercase NFKC text)
    private static final Pattern TEXT_SUPERSEDES_PATTERN = Pattern.compile(
            "annule\\s+et\\s+remplace(?:\\s+la\\s+version|\\s+l[ae]\\s+v(?:ersion)?\\.?|\\s+v)?\\s*(\\d+(?:\\.\\d+){0,2}|[a-z])?");
    private static final Pattern TEXT_VERSION_PATTERN = Pattern.compile(
            "(?:^|[\\s,;:(])(?:version|v\\.?|r[eé]vision|indice)\\s*[:\\-]?\\s*(\\d+(?:\\.\\d+){0,2})(?=$|[\\s,;.)])");
    private static final Pattern TEXT_EFFECTIVE_DATE_PATTERN = Pattern.compile(
            "(?:date\\s+d['’]?effet|applicable\\s+au|en\\s+vigueur\\s+au)\\s*[:\\-]?\\s*(\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}|\\d{1,2}[-/]\\d{1,2}[-/]\\d{2,4})");
    private static final Pattern TEXT_DOC_REF_PATTERN = Pattern.compile(
            "\\b((?:ref|doc|proc|pol|note)[\\-_][a-z0-9]{2,12}(?:[\\-_][a-z0-9]{1,8})?)\\b");

    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");

    private static final Pattern YEAR_TOKEN = Pattern.compile("(?:19|20)\\d{2}");

    private CleaningVersionSignals() {}

    /** Édition annuelle d'un document : {@code baseKey} est le nom sans l'année. */
    public record YearEdition(String baseKey, int year) {}

    /**
     * Reconnaît « budget 2023 » à partir d'un {@code nameKey}. Renvoie {@code null} si le nom contient un autre
     * nombre : « rapport 2024 03 » et « facture 2024 118 » sont des séries, pas des éditions.
     */
    public static YearEdition parseYearEdition(String nameKey) {
        if (nameKey == null || nameKey.isBlank()) return null;
        Integer year = null;
        StringJoiner base = new StringJoiner(" ");
        for (String token : nameKey.split(" ")) {
            if (YEAR_TOKEN.matcher(token).matches() && year == null) {
                year = Integer.parseInt(token);
            } else if (token.chars().allMatch(Character::isDigit)) {
                return null;
            } else {
                base.add(token);
            }
        }
        return year == null || base.length() == 0 ? null : new YearEdition(base.toString(), year);
    }

    public record NameSignals(
            String nameKey,
            String cleanLabel,
            String nameVersion,
            String statusWord,
            boolean inArchiveFolder,
            boolean hasVersionOrStatusMarker
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SignalPayload(
            String nameVersion,
            String statusWord,
            boolean inArchiveFolder,
            boolean hasVersionOrStatusMarker,
            String textVersion,
            boolean supersedesMention,
            String supersedesTarget,
            String effectiveDate,
            String docRef,
            String internalModifiedDate,
            Integer docxRevision
    ) {
        public static SignalPayload empty() {
            return new SignalPayload(null, null, false, false, null, false, null, null, null, null, null);
        }
    }

    /**
     * Analyse le nom de fichier et le chemin relatif sans retirer les numéros de série
     * (Facture_2024-118 ≠ Facture_2024-119) ni les dates de rapports périodiques
     * (Rapport_2024-03 ≠ Rapport_2024-04) (§4.15.1).
     */
    public static NameSignals parseFileName(String relativePath, String fileName) {
        String rawName = fileName != null ? fileName : "";
        int dot = rawName.lastIndexOf('.');
        String stem = dot > 0 ? rawName.substring(0, dot) : rawName;

        String nfkc = Normalizer.normalize(stem, Normalizer.Form.NFKC);

        String nameVersion = null;
        boolean hasMarker = false;
        Matcher vm = NAME_VERSION_PATTERN.matcher(nfkc);
        while (vm.find()) {
            String candidate = vm.group(1);
            // Ignore single letter 'v' only if it's obviously part of a word; regex already checks boundary
            nameVersion = candidate.toLowerCase(Locale.ROOT);
            hasMarker = true;
        }

        String statusWord = null;
        Matcher sm = NAME_STATUS_PATTERN.matcher(nfkc);
        while (sm.find()) {
            String rawSt = sm.group(1).toLowerCase(Locale.ROOT);
            if (rawSt.startsWith("brouillon") || rawSt.equals("draft")) statusWord = "DRAFT";
            else if (rawSt.startsWith("final") || rawSt.startsWith("definitif") || rawSt.startsWith("définitif")) statusWord = "FINAL";
            else statusWord = "OLD";
            hasMarker = true;
        }

        // Strip ONLY explicit version markers, status words, and copy markers.
        // Standalone numbers and dates (Facture_2024-118, Rapport_2024-03) are INTENTIONALLY preserved!
        String stripped = NAME_VERSION_PATTERN.matcher(nfkc).replaceAll(" ");
        stripped = NAME_STATUS_PATTERN.matcher(stripped).replaceAll(" ");
        stripped = NAME_COPY_PATTERN.matcher(stripped).replaceAll(" ");

        String cleanLabel = stripped.replaceAll("[_\\-]+", " ").replaceAll("\\s+", " ").trim();
        if (cleanLabel.isEmpty()) cleanLabel = stem.trim();

        String nameKey = NON_ALNUM.matcher(cleanLabel.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
        boolean inArchiveFolder = relativePath != null && ARCHIVE_FOLDER_PATTERN.matcher(relativePath).find();

        return new NameSignals(nameKey, cleanLabel, nameVersion, statusWord, inArchiveFolder, hasMarker);
    }

    /**
     * Extrait uniquement des valeurs normalisées depuis le texte normalisé et les métadonnées
     * d'extracteur (jamais d'extrait de texte).
     */
    public static SignalPayload extractSignals(NameSignals ns, String normalizedText, Map<String, String> metadata) {
        String textVersion = null;
        boolean supersedesMention = false;
        String supersedesTarget = null;
        String effectiveDate = null;
        String docRef = null;

        if (normalizedText != null && !normalizedText.isEmpty()) {
            Matcher sup = TEXT_SUPERSEDES_PATTERN.matcher(normalizedText);
            if (sup.find()) {
                supersedesMention = true;
                String tgt = sup.group(1);
                if (tgt != null && !tgt.isBlank()) {
                    supersedesTarget = tgt.toLowerCase(Locale.ROOT);
                }
            }

            // Pick highest explicit version mentioned in text (e.g. revision table or header)
            Matcher tv = TEXT_VERSION_PATTERN.matcher(normalizedText);
            while (tv.find()) {
                String cand = tv.group(1).toLowerCase(Locale.ROOT);
                if (textVersion == null || compareVersionStrings(cand, textVersion) > 0) {
                    textVersion = cand;
                }
            }

            Matcher ed = TEXT_EFFECTIVE_DATE_PATTERN.matcher(normalizedText);
            if (ed.find()) {
                effectiveDate = normalizeDateString(ed.group(1));
            }

            Matcher dr = TEXT_DOC_REF_PATTERN.matcher(normalizedText);
            if (dr.find()) {
                docRef = dr.group(1).toUpperCase(Locale.ROOT);
            }
        }

        String internalMod = null;
        Integer docxRev = null;
        if (metadata != null) {
            String rawMod = metadata.get("modifiedDate");
            if (rawMod != null && !rawMod.isBlank()) {
                try {
                    internalMod = Instant.parse(rawMod.trim()).toString();
                } catch (Exception ignored) {}
            }
            String rawRev = metadata.get("revision");
            if (rawRev != null && !rawRev.isBlank()) {
                try {
                    docxRev = Integer.parseInt(rawRev.trim());
                } catch (NumberFormatException ignored) {}
            }
        }

        return new SignalPayload(
                ns.nameVersion(),
                ns.statusWord(),
                ns.inArchiveFolder(),
                ns.hasVersionOrStatusMarker(),
                textVersion,
                supersedesMention,
                supersedesTarget,
                effectiveDate,
                docRef,
                internalMod,
                docxRev);
    }

    public static String toJson(SignalPayload payload) {
        if (payload == null) return null;
        try { return MAPPER.writeValueAsString(payload); }
        catch (Exception e) { return null; }
    }

    public static SignalPayload fromJson(String json) {
        if (json == null || json.isBlank()) return SignalPayload.empty();
        try { return MAPPER.readValue(json, SignalPayload.class); }
        catch (Exception e) { return SignalPayload.empty(); }
    }

    /**
     * Compare deux chaînes de version normalisées ("1.2" < "1.10", "2" < "3", "a" < "b").
     */
    public static int compareVersionStrings(String a, String b) {
        if (Objects.equals(a, b)) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            String sa = i < pa.length ? pa[i] : "0";
            String sb = i < pb.length ? pb[i] : "0";
            boolean numA = sa.matches("\\d+");
            boolean numB = sb.matches("\\d+");
            int cmp;
            if (numA && numB) {
                cmp = Integer.compare(Integer.parseInt(sa), Integer.parseInt(sb));
            } else {
                cmp = sa.compareToIgnoreCase(sb);
            }
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static String normalizeDateString(String raw) {
        if (raw == null) return null;
        String clean = raw.trim().replace('/', '-');
        String[] parts = clean.split("-");
        if (parts.length != 3) return null;
        try {
            int y, m, d;
            if (parts[0].length() == 4) {
                y = Integer.parseInt(parts[0]);
                m = Integer.parseInt(parts[1]);
                d = Integer.parseInt(parts[2]);
            } else {
                d = Integer.parseInt(parts[0]);
                m = Integer.parseInt(parts[1]);
                y = Integer.parseInt(parts[2]);
                if (y < 100) y += 2000;
            }
            return LocalDate.of(y, m, d).toString();
        } catch (Exception e) {
            return null;
        }
    }
}
