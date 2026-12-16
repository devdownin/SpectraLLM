package fr.spectra.cleaning;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Empreinte déterministe du contenu interne des fichiers Office Open XML ({@code .docx}, {@code .xlsx},
 * {@code .pptx} — §4.16.4, L3-5).
 *
 * <p>Exclut les parties modifiées automatiquement par SharePoint à l'envoi : {@code docProps/},
 * {@code customXml/}, {@code _rels/}, {@code *.rels} et {@code [Content_Types].xml}. Trie les
 * parties restantes dans un ordre lexicographique fixe avant de calculer le SHA-256.</p>
 */
public final class CleaningOfficeContentHash {

    private static final int MAX_TOTAL_UNCOMPRESSED_BYTES = 50 * 1024 * 1024; // 50 MB zip-bomb guard
    private static final int MAX_ENTRIES = 5_000;

    private CleaningOfficeContentHash() {}

    public static boolean isOfficeZipExtension(String ext) {
        if (ext == null || ext.isBlank()) return false;
        String clean = ext.startsWith(".") ? ext.substring(1).toLowerCase(Locale.ROOT) : ext.toLowerCase(Locale.ROOT);
        return "docx".equals(clean) || "xlsx".equals(clean) || "pptx".equals(clean);
    }

    public static boolean isExcludedPart(String entryName) {
        if (entryName == null || entryName.isBlank()) return true;
        String norm = entryName.replace('\\', '/');
        if (norm.startsWith("/")) norm = norm.substring(1);
        String lower = norm.toLowerCase(Locale.ROOT);
        return lower.startsWith("docprops/")
                || lower.startsWith("customxml/")
                || lower.startsWith("_rels/")
                || lower.contains("/_rels/")
                || lower.endsWith(".rels")
                || lower.equals("[content_types].xml");
    }

    /**
     * Calcule {@code office_content_hash} (hex SHA-256) à partir d'un flux ZIP Office.
     * Retourne {@code null} si le flux n'est pas un conteneur Office ZIP valide ou dépasse les bornes.
     */
    public static String computeHex(InputStream in) {
        try (ZipInputStream zis = new ZipInputStream(in, StandardCharsets.UTF_8)) {
            TreeMap<String, byte[]> entryHashes = new TreeMap<>();
            byte[] buf = new byte[16 * 1024];
            long totalRead = 0L;
            int entries = 0;

            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_ENTRIES) return null;
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                if (isExcludedPart(name)) continue;

                MessageDigest entryMd = MessageDigest.getInstance("SHA-256");
                int n;
                while ((n = zis.read(buf)) != -1) {
                    totalRead += n;
                    if (totalRead > MAX_TOTAL_UNCOMPRESSED_BYTES) return null;
                    entryMd.update(buf, 0, n);
                }
                entryHashes.put(name, entryMd.digest());
            }

            if (entryHashes.isEmpty()) return null;

            MessageDigest master = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, byte[]> e : entryHashes.entrySet()) {
                master.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                master.update((byte) 0);
                master.update(e.getValue());
                master.update((byte) '\n');
            }
            return HexFormat.of().formatHex(master.digest());
        } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Helper pour les tests : calcule le hash depuis un tableau d'octets. */
    public static String computeHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try (var bais = new java.io.ByteArrayInputStream(bytes)) {
            return computeHex(bais);
        } catch (IOException e) {
            return null;
        }
    }

    @SuppressWarnings("unused")
    private static byte[] readAllBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > maxBytes) throw new IOException("Size limit exceeded");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
