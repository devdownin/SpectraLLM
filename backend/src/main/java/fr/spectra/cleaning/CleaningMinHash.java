package fr.spectra.cleaning;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Normalisation versionnée, empreinte des nombres/dates, signature MinHash déterministe (128 valeurs,
 * 5-grammes de mots, graine fixe) et recherche de candidats LSH (16 bandes × 8 valeurs — §4.5, L5-1 à L5-4).
 *
 * <p>Indépendant de {@code TextCleanerService} afin que l'évolution du nettoyage RAG ne change jamais
 * les empreintes du module Désherber (§4.2).</p>
 */
public final class CleaningMinHash {

    public static final String NORMALIZATION_VERSION = "norm-1.0";
    public static final int NUM_HASHES = 128;
    public static final int SIGNATURE_BYTES = NUM_HASHES * 4;
    public static final int SHINGLE_SIZE = 5;
    public static final int LSH_BANDS = 16;
    public static final int LSH_ROWS = 8;
    private static final long SEED = 0x5EC7A110L;
    private static final long PRIME = 2_147_483_647L; // 2^31 - 1 (Mersenne prime)
    private static final int MAX_PAIRWISE_BUCKET = 500;

    private static final long[] COEFF_A = new long[NUM_HASHES];
    private static final long[] COEFF_B = new long[NUM_HASHES];

    static {
        SplittableRandom rng = new SplittableRandom(SEED);
        for (int i = 0; i < NUM_HASHES; i++) {
            COEFF_A[i] = 1L + rng.nextLong(PRIME - 1L);
            COEFF_B[i] = rng.nextLong(PRIME);
        }
    }

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    // Word tokens: sequences of letters/digits keeping internal numeric punctuation (.,/-)
    private static final Pattern WORD_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+(?:[.,/\\-][\\p{N}]+)*");

    // Dates (dd/mm/yyyy, yyyy-mm-dd, textual FR/EN months) and numbers/amounts
    private static final Pattern VALUE_TOKEN = Pattern.compile(
            "\\b\\d{4}[/\\-.]\\d{1,2}[/\\-.]\\d{1,2}\\b"
                    + "|\\b\\d{1,2}[/\\-.]\\d{1,2}[/\\-.]\\d{2,4}\\b"
                    + "|\\b\\d{1,2}\\s+(?:janvier|février|fevrier|mars|avril|mai|juin|juillet|août|aout|septembre|octobre|novembre|décembre|decembre"
                    + "|january|february|march|april|may|june|july|august|september|october|november|december)\\s+\\d{2,4}\\b"
                    + "|\\b\\d+(?:[\\s\\u00A0.,]\\d+)*\\b");

    private CleaningMinHash() {}

    /**
     * Normalise le texte : Unicode NFKC, minuscules, espaces réduits, conservation des chiffres
     * et de la ponctuation interne aux nombres (§4.5).
     */
    public static String normalizeText(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        String lower = nfkc.toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(lower).replaceAll(" ").trim();
    }

    /** Découpe le texte normalisé en mots (conserve les nombres et dates comme tokens). */
    public static List<String> tokenizeWords(String normalized) {
        if (normalized == null || normalized.isEmpty()) return List.of();
        List<String> words = new ArrayList<>();
        Matcher m = WORD_TOKEN.matcher(normalized);
        while (m.find()) {
            words.add(m.group());
        }
        return words;
    }

    /** SHA-256 hexadécimal du texte normalisé. */
    public static String computeTextHash(String normalized) {
        return sha256Hex(normalized != null ? normalized : "");
    }

    /**
     * Empreinte SHA-256 de la séquence des nombres et dates du texte normalisé (L5-2).
     * Deux factures issues du même modèle avec un montant ou une date différents auront une
     * empreinte différente, déclenchant l'alerte {@code DIFFERENT_VALUES}.
     */
    public static String computeValuesHash(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return sha256Hex("");
        }
        StringBuilder sb = new StringBuilder();
        Matcher m = VALUE_TOKEN.matcher(normalized);
        while (m.find()) {
            String token = m.group().replace('\u00A0', ' ').trim();
            // Canonicalize internal spaces in numbers (e.g. "1 250,00" -> "1250.00") while keeping date words
            if (!token.contains(" ") || token.matches("\\d+(?:\\s+\\d+)*(?:[.,]\\d+)?")) {
                token = token.replace(" ", "").replace(',', '.');
            }
            if (!sb.isEmpty()) sb.append('|');
            sb.append(token);
        }
        return sha256Hex(sb.toString());
    }

    /**
     * Calcule la signature MinHash de 128 entiers (512 octets big-endian) sur des séquences de 5 mots.
     * Retourne {@code null} si le texte contient moins de {@code minWords} mots (§4.5).
     */
    public static byte[] computeMinHash(List<String> words, int minWords) {
        if (words == null || words.size() < Math.max(SHINGLE_SIZE, minWords)) {
            return null;
        }
        int[] sig = new int[NUM_HASHES];
        Arrays.fill(sig, Integer.MAX_VALUE);

        StringBuilder shingle = new StringBuilder(64);
        int limit = words.size() - SHINGLE_SIZE + 1;
        for (int start = 0; start < limit; start++) {
            shingle.setLength(0);
            for (int k = 0; k < SHINGLE_SIZE; k++) {
                if (k > 0) shingle.append('\0');
                shingle.append(words.get(start + k));
            }
            long h = fnv1a64ModPrime(shingle);
            for (int i = 0; i < NUM_HASHES; i++) {
                int val = (int) ((COEFF_A[i] * h + COEFF_B[i]) % PRIME);
                if (val < sig[i]) {
                    sig[i] = val;
                }
            }
        }
        return toBytes(sig);
    }

    public static byte[] toBytes(int[] sig) {
        if (sig == null || sig.length != NUM_HASHES) return null;
        ByteBuffer bb = ByteBuffer.allocate(SIGNATURE_BYTES);
        for (int v : sig) bb.putInt(v);
        return bb.array();
    }

    public static int[] fromBytes(byte[] bytes) {
        if (bytes == null || bytes.length != SIGNATURE_BYTES) return null;
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        int[] sig = new int[NUM_HASHES];
        for (int i = 0; i < NUM_HASHES; i++) sig[i] = bb.getInt();
        return sig;
    }

    /** Similarité de Jaccard estimée à partir de deux signatures MinHash de 128 valeurs. */
    public static double estimateJaccard(int[] a, int[] b) {
        if (a == null || b == null || a.length != NUM_HASHES || b.length != NUM_HASHES) return 0.0;
        int matches = 0;
        for (int i = 0; i < NUM_HASHES; i++) {
            if (a[i] == b[i]) matches++;
        }
        return (double) matches / NUM_HASHES;
    }

    public record CandidatePair(int idxA, int idxB, double score) {}

    /**
     * Recherche de paires candidates par LSH (traitement bande par bande pour maîtriser la mémoire
     * jusqu'à 200 000 signatures — L5-3).
     *
     * @param signatures liste de signatures de 128 entiers
     * @param bands      nombre de bandes (16 pour L5-3, 32 pour L6-2)
     * @param rows       valeurs par bande (8 pour L5-3, 4 pour L6-2)
     * @param threshold  seuil minimal de similarité de Jaccard estimée
     */
    public static List<CandidatePair> findCandidatePairsLsh(
            List<int[]> signatures, int bands, int rows, double threshold) {
        int n = signatures.size();
        if (n < 2) return List.of();
        if (bands * rows != NUM_HASHES) {
            throw new IllegalArgumentException("bands * rows must equal " + NUM_HASHES);
        }

        // Packed pair key: (long) min << 32 | max
        Set<Long> seenPairs = new HashSet<>();
        List<CandidatePair> verified = new ArrayList<>();

        // Process one band at a time so only one HashMap exists in heap at any moment!
        for (int b = 0; b < bands; b++) {
            int offset = b * rows;
            // Primitive-friendly map: first index stored directly; collisions spill into overflow map
            Map<Long, Integer> firstHit = new HashMap<>(Math.min(n, 65_536));
            Map<Long, IntList> buckets = new HashMap<>();

            for (int docIdx = 0; docIdx < n; docIdx++) {
                int[] sig = signatures.get(docIdx);
                if (sig == null) continue;
                long key = hashBand(sig, offset, rows);
                Integer prev = firstHit.putIfAbsent(key, docIdx);
                if (prev != null) {
                    IntList list = buckets.get(key);
                    if (list == null) {
                        list = new IntList(4);
                        list.add(prev);
                        buckets.put(key, list);
                    }
                    list.add(docIdx);
                }
            }
            // Release firstHit immediately before pairwise scoring
            firstHit.clear();

            for (IntList bucket : buckets.values()) {
                int sz = bucket.size();
                if (sz <= MAX_PAIRWISE_BUCKET) {
                    for (int i = 0; i < sz; i++) {
                        int u = bucket.get(i);
                        int[] sigU = signatures.get(u);
                        for (int j = i + 1; j < sz; j++) {
                            int v = bucket.get(j);
                            int a = Math.min(u, v);
                            int c = Math.max(u, v);
                            long pairKey = (((long) a) << 32) | (c & 0xFFFFFFFFL);
                            if (seenPairs.add(pairKey)) {
                                double score = estimateJaccard(sigU, signatures.get(v));
                                if (score >= threshold) {
                                    verified.add(new CandidatePair(a, c, score));
                                }
                            }
                        }
                    }
                } else {
                    // Pathological identical-band bucket (>500 docs): compare directly against first anchor
                    int anchor = bucket.get(0);
                    int[] sigAnchor = signatures.get(anchor);
                    for (int i = 1; i < sz; i++) {
                        int v = bucket.get(i);
                        int a = Math.min(anchor, v);
                        int c = Math.max(anchor, v);
                        long pairKey = (((long) a) << 32) | (c & 0xFFFFFFFFL);
                        if (seenPairs.add(pairKey)) {
                            double score = estimateJaccard(sigAnchor, signatures.get(v));
                            if (score >= threshold) {
                                verified.add(new CandidatePair(a, c, score));
                            }
                        }
                    }
                }
            }
        }
        return verified;
    }

    private static long hashBand(int[] sig, int offset, int rows) {
        long h = 0xcbf29ce484222325L;
        for (int r = 0; r < rows; r++) {
            h ^= (sig[offset + r] & 0xFFFFFFFFL);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static long fnv1a64ModPrime(CharSequence s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            h ^= (c & 0xFFL);
            h *= 0x100000001b3L;
            if (c > 0xFF) {
                h ^= ((c >>> 8) & 0xFFL);
                h *= 0x100000001b3L;
            }
        }
        long nonNeg = h & Long.MAX_VALUE;
        return nonNeg % PRIME;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Compact primitive int list to avoid boxing overhead during LSH bucketing at 200k scale. */
    private static final class IntList {
        private int[] data;
        private int size;

        IntList(int initialCapacity) {
            this.data = new int[initialCapacity];
        }

        void add(int v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = v;
        }

        int size() { return size; }
        int get(int i) { return data[i]; }
    }
}
