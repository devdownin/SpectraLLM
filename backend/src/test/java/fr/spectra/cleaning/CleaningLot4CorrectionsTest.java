package fr.spectra.cleaning;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class CleaningLot4CorrectionsTest {

    @TempDir
    static Path rootDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_lot4_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
    }

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningCorrectionService correctionService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningScanRepository scanRepo;
    @Autowired private CleaningScanFolderRepository folderRepo;
    @Autowired private CleaningFileRepository fileRepo;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private CleaningController cleaningController;

    @BeforeEach
    void resetDb() {
        for (CleaningScanEntity s : scanRepo.findAll()) {
            scanService.deleteScan(s.getId());
        }
    }

    @Test
    void l4_1_groupCorrections_updateVolumeWithoutRescan_andManualChoiceSurvivesPreferredFolders() throws Exception {
        Path dirA = Files.createDirectories(rootDir.resolve("FolderA"));
        Path dirB = Files.createDirectories(rootDir.resolve("FolderB"));

        byte[] content1 = "duplicate-group-one-content-1234".repeat(50).getBytes();
        byte[] content2 = "duplicate-group-two-content-5678".repeat(50).getBytes();
        Files.write(dirA.resolve("doc1.txt"), content1);
        Files.write(dirB.resolve("doc1_copy.txt"), content1);
        Files.write(dirA.resolve("doc2.txt"), content2);
        Files.write(dirB.resolve("doc2_copy.txt"), content2);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Lot4 Test",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), 1, "FolderA"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "FolderB")
                ),
                List.of(), false, null, false));
        String scanId = scan.getId();
        var groups = queryService.listExactGroups(scanId, null, null, "reclaimable", null, null, 10);
        assertThat(groups.items()).hasSize(2);

        var g1 = groups.items().get(0);
        var g2 = groups.items().get(1);
        long initialReclaimable = queryService.parseSummary(scanRepo.findById(scanId).orElseThrow()).reclaimableBytes();
        assertThat(initialReclaimable).isEqualTo(content1.length + content2.length);

        // 1. KEEP_ALL on group 1 -> reclaimable drops immediately without rescan
        var keepAllRes = correctionService.patchGroup(scanId, g1.sha256(),
                new CleaningDtos.GroupPatchRequest("KEEP_ALL", null));
        assertThat(keepAllRes.reclaimableBytes()).isEqualTo(initialReclaimable - g1.reclaimableBytes());
        assertThat(keepAllRes.undoToken()).isNotBlank();

        // L'annulation est conservée en base : elle survit à un redémarrage du serveur.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_undo WHERE token = ? AND scan_id = ?", Long.class,
                keepAllRes.undoToken(), scanId)).isEqualTo(1L);

        // 2. Undo restores exact initial reclaimable bytes
        var undoRes = correctionService.undo(scanId, keepAllRes.undoToken());
        assertThat(undoRes.reclaimableBytes()).isEqualTo(initialReclaimable);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_undo WHERE token = ?", Long.class, keepAllRes.undoToken())).isZero();
        assertThatThrownBy(() -> correctionService.undo(scanId, keepAllRes.undoToken()))
                .isInstanceOf(java.util.NoSuchElementException.class);

        // Un format d'export inconnu est une erreur de la requête (400), pas du serveur (500).
        assertThat(cleaningController.startExportJob(scanId, "pdf", "removable", ";").getStatusCode().value())
                .isEqualTo(400);

        // 3. SET_REFERENCE manually to copy in FolderB for group 1
        var copyInB = g1.sampleCopies().get(0);
        var setRefRes = correctionService.patchGroup(scanId, g1.sha256(),
                new CleaningDtos.GroupPatchRequest("SET_REFERENCE", copyInB.id()));
        assertThat(setRefRes.reclaimableBytes()).isEqualTo(initialReclaimable);

        // Invalid SET_REFERENCE (cannot keep nothing) rejected
        assertThatThrownBy(() -> correctionService.patchGroup(scanId, g1.sha256(),
                new CleaningDtos.GroupPatchRequest("SET_REFERENCE", -999L)))
                .isInstanceOf(IllegalArgumentException.class);

        // 4. Change preferred folders to FolderB -> group 2 (RULE) switches to FolderB,
        //    and group 1 (USER) keeps its manual choice!
        long folderAId = scanService.getScanFolders(scanId).stream().filter(f -> "FolderA".equals(f.getLabel())).findFirst().orElseThrow().getId();
        long folderBId = scanService.getScanFolders(scanId).stream().filter(f -> "FolderB".equals(f.getLabel())).findFirst().orElseThrow().getId();

        // Switch preferred to FolderA: g1 was manually set to FolderB (USER) -> MUST survive!
        correctionService.updatePreferredFolders(scanId, new CleaningDtos.PreferredFoldersRequest(List.of(folderAId)));
        List<CleaningFileEntity> g1After = fileRepo.findByScanIdAndSha256OrderByIdAsc(scanId, g1.sha256());
        CleaningFileEntity g1Ref = g1After.stream().filter(f -> f.getId().equals(f.getReferenceFileId())).findFirst().orElseThrow();
        assertThat(g1Ref.getFolderId()).isEqualTo(folderBId);
        assertThat(g1Ref.getChoiceSource()).isEqualTo(CleaningModels.ChoiceSource.USER);

        // Switch preferred to FolderB: g2 (RULE) now chooses FolderB!
        correctionService.updatePreferredFolders(scanId, new CleaningDtos.PreferredFoldersRequest(List.of(folderBId)));
        List<CleaningFileEntity> g2After = fileRepo.findByScanIdAndSha256OrderByIdAsc(scanId, g2.sha256());
        CleaningFileEntity g2Ref = g2After.stream().filter(f -> f.getId().equals(f.getReferenceFileId())).findFirst().orElseThrow();
        assertThat(g2Ref.getFolderId()).isEqualTo(folderBId);
    }

    @Test
    void l4_2_bulkCountMismatch_returnsMismatch_and10kBulkWithAtomicUndoUnder10s() throws Exception {
        String scanId = "bulk-10k-scan";
        CleaningScanEntity scan = new CleaningScanEntity(scanId, "Bulk 10k", "{}", "1.0.0", Instant.now());
        scan.setStatus(CleaningModels.ScanStatus.COMPLETED);
        scanRepo.save(scan);

        CleaningScanFolderEntity folder = folderRepo.save(new CleaningScanFolderEntity(
                scanId, CleaningModels.SourceType.LOCAL, rootDir.toString(), "Partage", 0, null));
        long folderId = folder.getId();

        // Insert 10,000 exact groups (20,000 files total: 10k KEEP + 10k REMOVE_CANDIDATE)
        int groupCount = 10_000;
        String sql = """
                INSERT INTO cleaning_files (
                    scan_id, folder_id, relative_path, real_path, file_name_lower, relative_path_lower,
                    extension, size_bytes, modified_at, sha256, suggestion, reason, reference_file_id,
                    choice_source, ged_known, group_size, reclaimable_bytes
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        Timestamp nowTs = Timestamp.from(Instant.now());
        for (int start = 0; start < groupCount; start += 2000) {
            List<Object[]> batch = new ArrayList<>(4000);
            for (int g = start; g < start + 2000; g++) {
                String sha = "sha-bulk-" + g;
                batch.add(new Object[]{
                        scanId, folderId, "a/f_" + g + ".pdf", "/srv/a/f_" + g + ".pdf", "f_" + g + ".pdf",
                        "a/f_" + g + ".pdf", "pdf", 1000L, nowTs, sha, "KEEP", "OLDEST_MODIFIED", null, "RULE", false, 2, 1000L
                });
                batch.add(new Object[]{
                        scanId, folderId, "b/f_" + g + ".pdf", "/srv/b/f_" + g + ".pdf", "f_" + g + ".pdf",
                        "b/f_" + g + ".pdf", "pdf", 1000L, nowTs, sha, "REMOVE_CANDIDATE", "EXACT_COPY", null, "RULE", false, 2, 0L
                });
            }
            jdbcTemplate.batchUpdate(sql, batch);
        }
        jdbcTemplate.update("UPDATE cleaning_files SET reference_file_id = id WHERE scan_id = ? AND suggestion = 'KEEP'", scanId);
        jdbcTemplate.update("""
                UPDATE cleaning_files c
                SET reference_file_id = (SELECT r.id FROM cleaning_files r WHERE r.scan_id = c.scan_id AND r.sha256 = c.sha256 AND r.suggestion = 'KEEP' LIMIT 1)
                WHERE c.scan_id = ? AND c.suggestion = 'REMOVE_CANDIDATE'
                """, scanId);

        // 1. Expected count mismatch -> throws CountMismatchException with actualCount=10,000
        assertThatThrownBy(() -> correctionService.executeBulk(scanId,
                new CleaningDtos.BulkActionRequest("KEEP_ALL", null, new CleaningDtos.BulkCriteria(null, null, null, null), null, 9999L)))
                .isInstanceOf(CleaningCorrectionService.CountMismatchException.class)
                .satisfies(ex -> {
                    var cm = (CleaningCorrectionService.CountMismatchException) ex;
                    assertThat(cm.getActualCount()).isEqualTo(10_000L);
                    assertThat(cm.getExpectedCount()).isEqualTo(9999L);
                });

        // 2. Execute bulk KEEP_ALL on all 10,000 groups (> 1,000 -> async job) and measure wall-clock time
        long t0 = System.nanoTime();
        var dispatched = correctionService.executeBulk(scanId,
                new CleaningDtos.BulkActionRequest("KEEP_ALL", null, new CleaningDtos.BulkCriteria(null, null, null, null), null, 10_000L));
        assertThat(dispatched.async()).isTrue();
        String jobId = dispatched.asyncJob().jobId();

        CleaningDtos.BulkJobStatus done = null;
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            done = correctionService.getBulkJob(jobId).orElseThrow();
            if ("COMPLETED".equals(done.status()) || "FAILED".equals(done.status())) break;
            Thread.sleep(25);
        }
        long bulkElapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertThat(done).isNotNull();
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(done.reclaimableBytes()).isZero();
        assertThat(done.exactCopiesRemovable()).isZero();
        assertThat(done.undoToken()).isNotBlank();

        // 3. Atomic undo restores all 10,000 groups & 10,000,000 reclaimable bytes!
        long tUndo = System.nanoTime();
        var undone = correctionService.undo(scanId, done.undoToken());
        long undoElapsedMs = (System.nanoTime() - tUndo) / 1_000_000L;

        System.out.printf("L4-2 H2 10k groups (20k files) benchmark: bulkKeepAll=%dms, atomicUndo=%dms%n",
                bulkElapsedMs, undoElapsedMs);

        assertThat(undone.reclaimableBytes()).isEqualTo(10_000_000L);
        assertThat(undone.exactCopiesRemovable()).isEqualTo(10_000L);
        assertThat(bulkElapsedMs).isLessThan(10_000L);
        assertThat(undoElapsedMs).isLessThan(10_000L);
    }
}
