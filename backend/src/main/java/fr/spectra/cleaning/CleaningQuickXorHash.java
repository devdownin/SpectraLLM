package fr.spectra.cleaning;

import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.function.BooleanSupplier;

/**
 * Implémentation en flux de l'empreinte Microsoft {@code QuickXorHash} (160 bits, encodée en Base64 — §4.16.4, L3-4).
 *
 * <p>Permet de repérer les candidats entre un dossier local et SharePoint sans télécharger les fichiers.
 * <strong>Ne suffit jamais à attribuer {@code REMOVE_CANDIDATE}</strong> : chaque candidat doit être
 * confirmé par SHA-256 en flux.</p>
 */
public final class CleaningQuickXorHash {

    private static final int WIDTH_IN_BITS = 160;
    private static final int SHIFT = 11;
    private static final int BUFFER_SIZE = 64 * 1024;

    private final long[] data = new long[3]; // 192 bits backing the 160-bit ring (last 32 bits unused)
    private long lengthSoFar = 0L;
    private int shiftSoFar = 0;

    public void update(byte[] buf, int offset, int len) {
        int currentShift = this.shiftSoFar;
        int vectorArrayIndex = currentShift / 64;
        int vectorOffset = currentShift % 64;
        int iterations = Math.min(len, WIDTH_IN_BITS);

        for (int i = 0; i < iterations; i++) {
            boolean isLastCell = (vectorArrayIndex == data.length - 1);
            int bitsInVectorCell = isLastCell ? 32 : 64;

            if (vectorOffset <= bitsInVectorCell - 8) {
                for (int j = i + offset; j < len + offset; j += WIDTH_IN_BITS) {
                    data[vectorArrayIndex] ^= (buf[j] & 0xFFL) << vectorOffset;
                }
            } else {
                int index1 = vectorArrayIndex;
                int index2 = isLastCell ? 0 : (vectorArrayIndex + 1);
                int low = bitsInVectorCell - vectorOffset;
                byte xoredByte = 0;
                for (int j = i + offset; j < len + offset; j += WIDTH_IN_BITS) {
                    xoredByte ^= buf[j];
                }
                int u = xoredByte & 0xFF;
                data[index1] ^= ((long) u) << vectorOffset;
                data[index2] ^= ((long) u) >>> low;
            }
            vectorOffset += SHIFT;
            while (vectorOffset >= bitsInVectorCell) {
                vectorArrayIndex = isLastCell ? 0 : (vectorArrayIndex + 1);
                vectorOffset -= bitsInVectorCell;
                isLastCell = (vectorArrayIndex == data.length - 1);
                bitsInVectorCell = isLastCell ? 32 : 64;
            }
        }
        this.shiftSoFar = (int) ((this.shiftSoFar + (long) SHIFT * (len % WIDTH_IN_BITS)) % WIDTH_IN_BITS);
        this.lengthSoFar += len;
    }

    public String digestBase64() {
        byte[] rgb = new byte[20];
        for (int i = 0; i < 8; i++) rgb[i] = (byte) ((data[0] >>> (i * 8)) & 0xFFL);
        for (int i = 0; i < 8; i++) rgb[8 + i] = (byte) ((data[1] >>> (i * 8)) & 0xFFL);
        for (int i = 0; i < 4; i++) rgb[16 + i] = (byte) ((data[2] >>> (i * 8)) & 0xFFL);

        // XOR 64-bit little-endian file length into the last 8 bytes (offset 12..19)
        for (int i = 0; i < 8; i++) {
            rgb[12 + i] ^= (byte) ((lengthSoFar >>> (i * 8)) & 0xFFL);
        }
        return Base64.getEncoder().encodeToString(rgb);
    }

    public static String computeBase64(InputStream in, BooleanSupplier cancelled) throws IOException {
        CleaningQuickXorHash hasher = new CleaningQuickXorHash();
        byte[] buf = new byte[BUFFER_SIZE];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            hasher.update(buf, 0, n);
        }
        return hasher.digestBase64();
    }

    public static String computeBase64(byte[] bytes) {
        CleaningQuickXorHash hasher = new CleaningQuickXorHash();
        hasher.update(bytes, 0, bytes.length);
        return hasher.digestBase64();
    }
}
