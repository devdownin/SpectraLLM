package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;

/**
 * L2-1 — Générateur reproductible à graine fixe du corpus de test pour les copies exactes (§5.1)
 * et second générateur volumétrique (jusqu'à 200 000 petits fichiers).
 */
public final class CleaningTestCorpusGenerator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CleaningTestCorpusGenerator() {}

    public record ExpectedCorpusResult(
            long seed,
            int exactGroups,
            int removableCopies,
            long reclaimableBytes,
            int emptyFiles,
            int temporaryFiles,
            boolean hardLinkCreated
    ) {}

    public static ExpectedCorpusResult generateExactCopyCorpus(Path rootDir, long seed) throws IOException {
        Random rng = new Random(seed);
        Path proj = Files.createDirectories(rootDir.resolve("Projets"));
        Path backup = Files.createDirectories(rootDir.resolve("Sauvegarde"));
        Path nested = Files.createDirectories(proj.resolve("SousDossier/Profond/TresProfond"));

        byte[] docA = randomBytes(rng, 4096);
        byte[] docB = randomBytes(rng, 2048);
        byte[] uniqueDoc = randomBytes(rng, 1024);

        Instant tOld = Instant.parse("2024-01-10T10:00:00Z");
        Instant tNew = Instant.parse("2025-06-15T10:00:00Z");

        // Group 1 (docA, 4096 bytes): 3 physical copies across folders + accented name
        writeWithTime(proj.resolve("Été_Contrat.pdf"), docA, tOld);
        writeWithTime(proj.resolve("Été_Contrat (1).pdf"), docA, tNew);
        writeWithTime(backup.resolve("Contrat_copie.pdf"), docA, tNew);

        // Hard link to docA if OS supports it (must contribute 0 reclaimable bytes when OS exposes fileKey)
        boolean hardLinkCreated = false;
        boolean fileKeyExposed = false;
        try {
            Path link = nested.resolve("Contrat_hardlink.pdf");
            Files.createLink(link, proj.resolve("Été_Contrat.pdf"));
            hardLinkCreated = true;
            var attrs = Files.readAttributes(link, java.nio.file.attribute.BasicFileAttributes.class);
            fileKeyExposed = attrs.fileKey() != null;
        } catch (UnsupportedOperationException | IOException ignored) {}

        // Group 2 (docB, 2048 bytes): 2 physical copies, one starting with '=' (CSV formula injection test)
        writeWithTime(proj.resolve("=SUM(A1).txt"), docB, tOld);
        writeWithTime(backup.resolve("budget_export.txt"), docB, tNew);

        // Unique file
        writeWithTime(nested.resolve("unique_note.txt"), uniqueDoc, tOld);

        // Empty file (0 bytes -> EMPTY, never grouped as duplicate)
        writeWithTime(proj.resolve("vide1.txt"), new byte[0], tOld);
        writeWithTime(backup.resolve("vide2.txt"), new byte[0], tOld);

        // Temporary files
        writeWithTime(proj.resolve("~$draft.docx"), randomBytes(rng, 512), tNew);
        writeWithTime(backup.resolve("cache.tmp"), randomBytes(rng, 512), tNew);

        int extraFromUnexposedHardLink = (hardLinkCreated && !fileKeyExposed) ? 1 : 0;
        int expectedRemovable = 3 + extraFromUnexposedHardLink;
        long expectedReclaimable = (4096L * (2L + extraFromUnexposedHardLink)) + (2048L * 1L);
        ExpectedCorpusResult expected = new ExpectedCorpusResult(
                seed, 2, expectedRemovable, expectedReclaimable, 2, 2, hardLinkCreated);
        Files.writeString(rootDir.resolve("expected.json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(expected), StandardCharsets.UTF_8);
        return expected;
    }

    /** Second générateur pour les tests de volume (ex. 200 000 petits fichiers). */
    public static void generateLargeCorpus(Path rootDir, int fileCount, long seed) throws IOException {
        Random rng = new Random(seed);
        Files.createDirectories(rootDir);
        int buckets = 100;
        Path[] dirs = new Path[buckets];
        for (int b = 0; b < buckets; b++) {
            dirs[b] = Files.createDirectories(rootDir.resolve("dir_" + String.format("%03d", b)));
        }
        byte[] sharedPayload = "shared-exact-duplicate-content-payload".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < fileCount; i++) {
            Path target = dirs[i % buckets].resolve("file_" + i + ".txt");
            if (i % 10 == 0) {
                Files.write(target, sharedPayload);
            } else {
                Files.writeString(target, "unique-" + i + "-" + rng.nextInt(1_000_000), StandardCharsets.UTF_8);
            }
        }
    }

    private static byte[] randomBytes(Random rng, int size) {
        byte[] b = new byte[size];
        rng.nextBytes(b);
        return b;
    }

    private static void writeWithTime(Path p, byte[] content, Instant mtime) throws IOException {
        Files.write(p, content);
        Files.setLastModifiedTime(p, FileTime.from(mtime));
    }
}
