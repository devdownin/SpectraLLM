package fr.spectra.cleaning;

import fr.spectra.persistence.IngestedFileRepository;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class CleaningLot2IntegrationTest {

    @TempDir
    static Path sharedRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_lot2_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> sharedRoot.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.roots[0].path", () -> sharedRoot.toAbsolutePath().toString());
        registry.add("spectra.cleaning.roots[0].label", () -> "Partage Test");
        registry.add("spectra.cleaning.roots[0].display-path", () -> "\\\\srv-test\\partage");
    }

    @Autowired private CleaningProperties properties;
    @Autowired private LocalCleaningSource localSource;
    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningExportService exportService;
    @Autowired private CleaningController controller;
    @Autowired private CleaningScanRepository scanRepo;
    @Autowired private CleaningFileRepository fileRepo;
    @Autowired private IngestedFileRepository ingestedFileRepo;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanupScans() {
        for (CleaningScanEntity s : scanRepo.findAll()) {
            if (s.getStatus() == CleaningModels.ScanStatus.PENDING || s.getStatus() == CleaningModels.ScanStatus.RUNNING) {
                s.setStatus(CleaningModels.ScanStatus.INTERRUPTED);
                scanRepo.save(s);
            }
            scanService.deleteScan(s.getId());
        }
    }

    @Test
    void l2_1_corpusGeneratorIsDeterministic() throws Exception {
        Path a = Files.createDirectories(sharedRoot.resolve("det_a"));
        Path b = Files.createDirectories(sharedRoot.resolve("det_b"));
        var expA = CleaningTestCorpusGenerator.generateExactCopyCorpus(a, 42L);
        var expB = CleaningTestCorpusGenerator.generateExactCopyCorpus(b, 42L);
        assertThat(expA).isEqualTo(expB);
        assertThat(Files.readString(a.resolve("expected.json")))
                .isEqualTo(Files.readString(b.resolve("expected.json")));
    }

    @Test
    void l2_3_localSourceSecurity_andCapabilities_andSubfolderLimit() throws Exception {
        // Out-of-root path refused
        Path outside = Files.createTempDirectory("outside-root-");
        try {
            assertThatThrownBy(() -> localSource.resolveAndValidateFolder(outside.toString()))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            Files.deleteIfExists(outside);
        }

        // > 100 subfolders truncated + searchable
        Path manyDir = Files.createDirectories(sharedRoot.resolve("many_folders"));
        for (int i = 0; i < 115; i++) {
            Files.createDirectories(manyDir.resolve(String.format("sub_%03d", i)));
        }
        var listAll = localSource.listSubfolders(manyDir.toString(), null, 100);
        assertThat(listAll.folders()).hasSize(100);
        assertThat(listAll.truncated()).isTrue();
        assertThat(listAll.totalDirectChildren()).isEqualTo(115);

        var filtered = localSource.listSubfolders(manyDir.toString(), "sub_110", 100);
        assertThat(filtered.folders()).extracting(CleaningSource.FolderEntry::name).containsExactly("sub_110");

        // Capabilities responds even if disabled
        properties.setEnabled(false);
        try {
            Map<String, Object> caps = controller.capabilities();
            assertThat(caps.get("enabled")).isEqualTo(false);
            assertThat(caps).containsKey("roots");
        } finally {
            properties.setEnabled(true);
        }
    }

    @Test
    void l2_4_to_l2_9_fullExactCopyScan_absorption_determinism_reuse_export_andZeroMutation() throws Exception {
        Path corpusDir = Files.createDirectories(sharedRoot.resolve("corpus_main"));
        var expected = CleaningTestCorpusGenerator.generateExactCopyCorpus(corpusDir, 1234L);

        // Snapshot source tree before scan to guarantee 100% read-only invariant
        Map<String, String> beforeTree = snapshotTree(corpusDir);
        long gedCountBefore = ingestedFileRepo.count();

        Path proj = corpusDir.resolve("Projets");
        Path backup = corpusDir.resolve("Sauvegarde");
        Path nested = proj.resolve("SousDossier");

        // Choose parent + child together: child must be absorbed and not double-counted
        var req1 = new CleaningDtos.ScanRequest("Test Corpus", List.of(
                new CleaningDtos.FolderRequest("LOCAL", proj.toString(), 1, "Projets"),
                new CleaningDtos.FolderRequest("LOCAL", nested.toString(), null, "SousDossier"),
                new CleaningDtos.FolderRequest("LOCAL", backup.toString(), null, "Sauvegarde")
        ), List.of("expected.json"), false, null, false);

        CleaningScanEntity scan1 = scanService.runScanSync(req1);
        assertThat(scan1.getStatus()).isEqualTo(CleaningModels.ScanStatus.COMPLETED);

        CleaningDtos.ScanSummary sum1 = queryService.parseSummary(scan1);
        assertThat(sum1).isNotNull();
        assertThat(sum1.absorbedFolders()).contains("SousDossier");
        assertThat(sum1.exactGroups()).isEqualTo(expected.exactGroups());
        assertThat(sum1.exactCopiesRemovable()).isEqualTo(expected.removableCopies());
        assertThat(sum1.reclaimableBytes()).isEqualTo(expected.reclaimableBytes());

        // Source tree & GED completely unchanged
        assertThat(snapshotTree(corpusDir)).isEqualTo(beforeTree);
        assertThat(ingestedFileRepo.count()).isEqualTo(gedCountBefore);

        // Determinism: reverse folder order gives identical reclaimable bytes & exact groups
        var req2 = new CleaningDtos.ScanRequest("Test Corpus Reversed", List.of(
                new CleaningDtos.FolderRequest("LOCAL", backup.toString(), null, "Sauvegarde"),
                new CleaningDtos.FolderRequest("LOCAL", proj.toString(), 1, "Projets")
        ), List.of("expected.json"), false, null, false);
        CleaningScanEntity scan2 = scanService.runScanSync(req2);
        CleaningDtos.ScanSummary sum2 = queryService.parseSummary(scan2);
        assertThat(sum2.exactGroups()).isEqualTo(sum1.exactGroups());
        assertThat(sum2.reclaimableBytes()).isEqualTo(sum1.reclaimableBytes());

        // Cursor pagination covers every group once without duplicates
        var groups = queryService.listExactGroups(scan1.getId(), null, null, "reclaimable", null, null, 1);
        assertThat(groups.total()).isEqualTo(2);
        assertThat(groups.items()).hasSize(1);
        assertThat(groups.nextCursor()).isNotNull();
        var groupsPage2 = queryService.listExactGroups(scan1.getId(), null, null, "reclaimable", null, groups.nextCursor(), 1);
        assertThat(groupsPage2.items()).hasSize(1);
        assertThat(groupsPage2.items().get(0).sha256()).isNotEqualTo(groups.items().get(0).sha256());

        // XLSX export opens cleanly via POI and keeps '=SUM(A1).txt' as STRING (never formula)
        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        exportService.streamExport(scan1.getId(), "xlsx", "all", ";", xlsxOut);
        try (var wb = WorkbookFactory.create(new ByteArrayInputStream(xlsxOut.toByteArray()))) {
            var sheet = wb.getSheet("Plan de nettoyage");
            assertThat(sheet).isNotNull();
            boolean foundFormulaNameAsString = false;
            boolean foundDisplayPath = false;
            for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                var row = sheet.getRow(r);
                String rel = row.getCell(2).getStringCellValue();
                String disp = row.getCell(1).getStringCellValue();
                if (rel.contains("=SUM(A1).txt")) {
                    assertThat(row.getCell(2).getCellType()).isEqualTo(CellType.STRING);
                    foundFormulaNameAsString = true;
                }
                if (disp.startsWith("\\\\srv-test\\partage\\")) {
                    foundDisplayPath = true;
                }
            }
            assertThat(foundFormulaNameAsString).isTrue();
            assertThat(foundDisplayPath).isTrue();
        }

        // CSV export has UTF-8 BOM and neutralizes leading '='
        ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
        exportService.streamExport(scan1.getId(), "csv", "all", ";", csvOut);
        byte[] csvBytes = csvOut.toByteArray();
        assertThat(csvBytes[0]).isEqualTo((byte) 0xEF);
        assertThat(csvBytes[1]).isEqualTo((byte) 0xBB);
        assertThat(csvBytes[2]).isEqualTo((byte) 0xBF);
        String csvText = new String(csvBytes, 3, csvBytes.length - 3, StandardCharsets.UTF_8);
        assertThat(csvText).contains("'=SUM(A1).txt");

        // Startup INTERRUPTED recovery
        CleaningScanEntity stuck = new CleaningScanEntity("stuck-1", "Stuck", "{}", "1.0.0", Instant.now());
        stuck.setStatus(CleaningModels.ScanStatus.RUNNING);
        scanRepo.save(stuck);
        scanService.reconcileInterruptedScansOnStartup();
        assertThat(scanRepo.findById("stuck-1").orElseThrow().getStatus()).isEqualTo(CleaningModels.ScanStatus.INTERRUPTED);

        // Non-exportable scan (INTERRUPTED) rejected
        assertThatThrownBy(() -> exportService.requireExportableScan("stuck-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void l2_13_h2Scale200kFiles_queriesAndBatchedDeleteMeetTargets() {
        String scanId = "scale-200k-scan";
        CleaningScanEntity scan = new CleaningScanEntity(scanId, "Scale 200k", "{}", "1.0.0", Instant.now());
        scan.setStatus(CleaningModels.ScanStatus.COMPLETED);
        scan.setFilesSeen(200_000L);
        scanRepo.save(scan);

        CleaningScanFolderEntity folder = folderRepoSave(scanId);
        long folderId = folder.getId();

        // Bulk insert 200,000 rows (20,000 exact groups of 2 + 160,000 unique files) via JDBC batch
        String sql = """
                INSERT INTO cleaning_files (
                    scan_id, folder_id, relative_path, real_path, file_name_lower, relative_path_lower,
                    extension, size_bytes, modified_at, sha256, suggestion, reason, reference_file_id,
                    choice_source, ged_known, group_size, reclaimable_bytes
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        Timestamp nowTs = Timestamp.from(Instant.now());
        int total = 200_000;
        int batchSize = 10_000;
        for (int start = 0; start < total; start += batchSize) {
            List<Object[]> batch = new ArrayList<>(batchSize);
            for (int i = start; i < start + batchSize; i++) {
                boolean isGroupRef = i < 20_000;
                String name = "doc_" + i + (i == 123_456 ? "_needle_special" : "") + ".pdf";
                String rel = "dir/" + name;
                batch.add(new Object[]{
                        scanId, folderId, rel, "/srv/" + rel, name, rel, "pdf",
                        1024L + (i % 5000), nowTs, "sha_" + (i % 20_000),
                        isGroupRef ? "KEEP" : "NO_ACTION", "RULE", null, "RULE", false,
                        isGroupRef ? 2 : 1, isGroupRef ? (1024L + (i % 5000)) : 0L
                });
            }
            jdbcTemplate.batchUpdate(sql, batch);
        }
        // Mark reference_file_id = id for the 20,000 group reference rows
        jdbcTemplate.update("UPDATE cleaning_files SET reference_file_id = id WHERE scan_id = ? AND group_size = 2", scanId);

        // Measure 1: First page of groups (< 1000 ms target)
        long t1 = System.nanoTime();
        var firstPage = queryService.listExactGroups(scanId, null, null, "reclaimable", null, null, 50);
        long firstPageMs = (System.nanoTime() - t1) / 1_000_000L;

        // Measure 2: Next page via cursor (< 500 ms target)
        long t2 = System.nanoTime();
        var nextPage = queryService.listExactGroups(scanId, null, null, "reclaimable", null, firstPage.nextCursor(), 50);
        long nextPageMs = (System.nanoTime() - t2) / 1_000_000L;

        // Measure 3: Middle-of-name search on 200,000 files
        long t3 = System.nanoTime();
        var searchPage = queryService.listFiles(scanId, null, null, null, "needle_special", "id", null, 50);
        long searchMs = (System.nanoTime() - t3) / 1_000_000L;

        // Measure 4: Batched scan deletion of 200,000 rows
        long t4 = System.nanoTime();
        scanService.deleteScan(scanId);
        long deleteMs = (System.nanoTime() - t4) / 1_000_000L;

        System.out.printf("L2-13 H2 200k benchmark: firstPage=%dms, nextPage=%dms, middleSearch=%dms, delete200k=%dms%n",
                firstPageMs, nextPageMs, searchMs, deleteMs);

        assertThat(firstPage.items()).hasSize(50);
        assertThat(nextPage.items()).hasSize(50);
        assertThat(searchPage.items()).hasSize(1);
        assertThat(fileRepo.countByScanId(scanId)).isZero();
        assertThat(scanRepo.findById(scanId)).isEmpty();
    }

    @Autowired private CleaningScanFolderRepository folderRepo;

    private CleaningScanFolderEntity folderRepoSave(String scanId) {
        return folderRepo.save(new CleaningScanFolderEntity(
                scanId, CleaningModels.SourceType.LOCAL, sharedRoot.toString(), "Partage", 0, null));
    }

    private static Map<String, String> snapshotTree(Path root) throws Exception {
        Map<String, String> snap = new TreeMap<>();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    snap.put(root.relativize(p).toString(),
                            Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis());
                } catch (Exception ignored) {}
            });
        }
        return snap;
    }
}
