package fr.spectra.cleaning;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class CleaningVague2PerfAndFiltersTest {

    @TempDir
    static Path rootDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_vague2_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
    }

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningVersionService versionService;
    @Autowired private CleaningCorrectionService correctionService;
    @Autowired private CleaningController cleaningController;
    @Autowired private CleaningScanRepository scanRepo;
    @Autowired private CleaningScanFolderRepository folderRepo;
    @Autowired private CleaningVersionFamilyRepository familyRepo;
    @Autowired private CleaningVersionMemberRepository memberRepo;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetDb() {
        for (CleaningScanEntity s : scanRepo.findAll()) {
            scanService.deleteScan(s.getId());
        }
    }

    @Test
    void listFiles_filtersByReasonServerSide() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("reason-filter"));
        Files.writeString(dir.resolve("a.txt"), "alpha-content-001");
        Files.writeString(dir.resolve("b.txt"), "beta-content-002");
        Files.writeString(dir.resolve("c.txt"), "gamma-content-003");

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Reason Filter Test",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), 1, "ReasonDir")),
                List.of(), false, null, false));
        String scanId = scan.getId();

        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM cleaning_files WHERE scan_id = ? ORDER BY id ASC", Long.class, scanId);
        assertThat(ids).hasSize(3);

        // Set 2 rows to REVIEW with different reasons
        jdbcTemplate.update("UPDATE cleaning_files SET suggestion = 'REVIEW', reason = 'HARD_LINK' WHERE id = ?", ids.get(0));
        jdbcTemplate.update("UPDATE cleaning_files SET suggestion = 'REVIEW', reason = 'SYNCED_SHAREPOINT_PAIR' WHERE id = ?", ids.get(1));

        CleaningDtos.CursorPage<CleaningDtos.FileItem> hardLinks = queryService.listFiles(
                scanId, null, "REVIEW", "HARD_LINK", null, null, "id", null, 50);
        assertThat(hardLinks.total()).isEqualTo(1L);
        assertThat(hardLinks.items()).hasSize(1);
        assertThat(hardLinks.items().get(0).id()).isEqualTo(ids.get(0));
        assertThat(hardLinks.items().get(0).reason()).isEqualTo("HARD_LINK");

        // Verify controller endpoint delegates reason parameter
        ResponseEntity<?> ctrlResp = cleaningController.listFiles(
                scanId, null, "REVIEW", "HARD_LINK", null, null, null, "id", null, 50);
        assertThat(ctrlResp.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        CleaningDtos.CursorPage<CleaningDtos.FileItem> body = (CleaningDtos.CursorPage<CleaningDtos.FileItem>) ctrlResp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.total()).isEqualTo(1L);
        assertThat(body.items()).hasSize(1);
    }

    @Test
    void listExactGroups_batchedSampleCopiesAndDistinctFolders() throws Exception {
        Path dirA = Files.createDirectories(rootDir.resolve("exact-batch-a"));
        Path dirB = Files.createDirectories(rootDir.resolve("exact-batch-b"));

        byte[] big = "group-big-exact-duplicate-payload-".repeat(40).getBytes();
        byte[] small = "group-small-duplicate-".repeat(10).getBytes();

        // Group 1: 6 copies across 2 folders -> 1 ref + 5 copies (sampleCopies=4, remaining=1, acrossFolders=true)
        Files.write(dirA.resolve("big_ref.txt"), big);
        Files.write(dirA.resolve("big_copy_1.txt"), big);
        Files.write(dirA.resolve("big_copy_2.txt"), big);
        Files.write(dirB.resolve("big_copy_3.txt"), big);
        Files.write(dirB.resolve("big_copy_4.txt"), big);
        Files.write(dirB.resolve("big_copy_5.txt"), big);

        // Group 2: 2 copies in same folder (acrossFolders=false)
        Files.write(dirA.resolve("small_1.txt"), small);
        Files.write(dirA.resolve("small_2.txt"), small);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Batched Exact Groups",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), 1, "DirA"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "DirB")
                ),
                List.of(), false, null, false));

        var p1 = queryService.listExactGroups(scan.getId(), null, null, "reclaimable", null, null, 1);
        assertThat(p1.total()).isEqualTo(2L);
        assertThat(p1.items()).hasSize(1);
        assertThat(p1.nextCursor()).isNotNull();

        CleaningDtos.ExactGroupItem g1 = p1.items().get(0);
        assertThat(g1.fileCount()).isEqualTo(6);
        assertThat(g1.sampleCopies()).hasSize(4);
        assertThat(g1.remainingCount()).isEqualTo(1);
        assertThat(g1.acrossFolders()).isTrue();
        assertThat(g1.sampleCopies()).noneMatch(c -> c.id() == g1.referenceFile().id());

        var p2 = queryService.listExactGroups(scan.getId(), null, null, "reclaimable", null, p1.nextCursor(), 1);
        assertThat(p2.items()).hasSize(1);
        assertThat(p2.nextCursor()).isNull();
        CleaningDtos.ExactGroupItem g2 = p2.items().get(0);
        assertThat(g2.sha256()).isNotEqualTo(g1.sha256());
        assertThat(g2.fileCount()).isEqualTo(2);
        assertThat(g2.sampleCopies()).hasSize(1);
        assertThat(g2.remainingCount()).isEqualTo(0);
        assertThat(g2.acrossFolders()).isFalse();
    }

    @Test
    void listRelationGroups_keysetPaginationWithoutDuplicates() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("rel-keyset"));
        for (int i = 1; i <= 6; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "unique-file-content-" + i);
        }

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Relation Keyset Test",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), 1, "RelDir")),
                List.of(), false, null, false));
        String scanId = scan.getId();

        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM cleaning_files WHERE scan_id = ? ORDER BY id ASC", Long.class, scanId);
        assertThat(ids).hasSize(6);

        // Insert 3 relation groups with different (has_diff, score) combinations
        jdbcTemplate.update("""
                INSERT INTO cleaning_relations (scan_id, reference_file_id, file_id, relation_type, score, different_values)
                VALUES (?, ?, ?, 'NEAR_COPY', 0.85, FALSE)
                """, scanId, ids.get(0), ids.get(1));
        jdbcTemplate.update("""
                INSERT INTO cleaning_relations (scan_id, reference_file_id, file_id, relation_type, score, different_values)
                VALUES (?, ?, ?, 'NEAR_COPY', 0.92, TRUE)
                """, scanId, ids.get(2), ids.get(3));
        jdbcTemplate.update("""
                INSERT INTO cleaning_relations (scan_id, reference_file_id, file_id, relation_type, score, different_values)
                VALUES (?, ?, ?, 'SAME_TEXT', 1.00, FALSE)
                """, scanId, ids.get(4), ids.get(5));

        List<CleaningDtos.RelationGroupItem> collected = new ArrayList<>();
        String cursor = null;
        int guard = 0;
        do {
            var page = queryService.listRelationGroups(scanId, "REVIEW", null, null, null, cursor, 1);
            assertThat(page.total()).isEqualTo(3L);
            collected.addAll(page.items());
            cursor = page.nextCursor();
            guard++;
        } while (cursor != null && guard < 10);

        assertThat(collected).hasSize(3);
        // Group with different_values=true MUST come first, then score 1.00, then score 0.85
        assertThat(collected.get(0).hasDifferentValues()).isTrue();
        assertThat(collected.get(0).referenceFileId()).isEqualTo(ids.get(2));
        assertThat(collected.get(0).members()).hasSize(1);
        assertThat(collected.get(1).referenceFileId()).isEqualTo(ids.get(4));
        assertThat(collected.get(2).referenceFileId()).isEqualTo(ids.get(0));
    }

    @Test
    void listFamilies_keysetPaginationAndBatchHydration() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("fam-keyset"));
        for (int i = 1; i <= 6; i++) {
            Files.writeString(dir.resolve("doc_" + i + ".docx"), "version-family-content-" + i);
        }
        Files.writeString(dir.resolve("doc_1.pdf"), "companion-pdf-content");

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Family Keyset Test",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), 1, "FamDir")),
                List.of(), false, null, false));
        String scanId = scan.getId();

        List<Long> docxIds = jdbcTemplate.queryForList(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND extension = 'docx' ORDER BY file_name_lower ASC", Long.class, scanId);
        Long pdfId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND extension = 'pdf'", Long.class, scanId);
        assertThat(docxIds).hasSize(6);
        assertThat(pdfId).isNotNull();

        // Give doc_1.docx and doc_1.pdf the same text_hash so companion hydration is tested
        jdbcTemplate.update("UPDATE cleaning_files SET text_hash = 'th-shared-1' WHERE id IN (?, ?)", docxIds.get(0), pdfId);

        CleaningVersionFamilyEntity fUnknown = familyRepo.save(new CleaningVersionFamilyEntity(
                scanId, "Famille Unknown", CleaningModels.FamilyMembership.POSSIBLE,
                CleaningModels.OrderStatus.UNKNOWN, false, false, 2, null));
        CleaningVersionFamilyEntity fEstablished = familyRepo.save(new CleaningVersionFamilyEntity(
                scanId, "Famille Established", CleaningModels.FamilyMembership.CONFIRMED_BY_RULE,
                CleaningModels.OrderStatus.ESTABLISHED, false, false, 2, null));
        CleaningVersionFamilyEntity fGedOld = familyRepo.save(new CleaningVersionFamilyEntity(
                scanId, "Famille GED Alert", CleaningModels.FamilyMembership.CONFIRMED_BY_RULE,
                CleaningModels.OrderStatus.PROBABLE, true, true, 2, null));

        memberRepo.saveAll(List.of(
                new CleaningVersionMemberEntity(fGedOld.getId(), scanId, docxIds.get(0), 1, CleaningModels.VersionRole.CURRENT, "v2", CleaningModels.ChoiceSource.RULE),
                new CleaningVersionMemberEntity(fGedOld.getId(), scanId, docxIds.get(1), 2, CleaningModels.VersionRole.OLD, "v1", CleaningModels.ChoiceSource.RULE),
                new CleaningVersionMemberEntity(fEstablished.getId(), scanId, docxIds.get(2), 1, CleaningModels.VersionRole.CURRENT, "v2", CleaningModels.ChoiceSource.RULE),
                new CleaningVersionMemberEntity(fEstablished.getId(), scanId, docxIds.get(3), 2, CleaningModels.VersionRole.OLD, "v1", CleaningModels.ChoiceSource.RULE),
                new CleaningVersionMemberEntity(fUnknown.getId(), scanId, docxIds.get(4), null, CleaningModels.VersionRole.UNORDERED, "", CleaningModels.ChoiceSource.RULE),
                new CleaningVersionMemberEntity(fUnknown.getId(), scanId, docxIds.get(5), null, CleaningModels.VersionRole.UNORDERED, "", CleaningModels.ChoiceSource.RULE)
        ));

        List<CleaningDtos.VersionFamilyDto> collected = new ArrayList<>();
        String cursor = null;
        int guard = 0;
        do {
            var page = versionService.listFamilies(scanId, null, null, null, null, cursor, 1);
            assertThat(page.total()).isEqualTo(3L);
            collected.addAll(page.items());
            cursor = page.nextCursor();
            guard++;
        } while (cursor != null && guard < 10);

        assertThat(collected).hasSize(3);
        // Order: hasGedOld DESC, gedAlertPriority DESC, ESTABLISHED(0) < PROBABLE(1) < UNKNOWN(2)
        assertThat(collected.get(0).label()).isEqualTo("Famille GED Alert");
        assertThat(collected.get(0).members()).hasSize(2);
        assertThat(collected.get(0).members().get(0).companionFormats()).contains("pdf");
        assertThat(collected.get(1).label()).isEqualTo("Famille Established");
        assertThat(collected.get(2).label()).isEqualTo("Famille Unknown");
    }

    @Test
    void patchGroup_updatesLocalAndSharePointReclaimableSplit() throws Exception {
        Path dirA = Files.createDirectories(rootDir.resolve("split-a"));
        Path dirB = Files.createDirectories(rootDir.resolve("split-b"));

        byte[] content = "split-reclaimable-local-vs-sp-".repeat(30).getBytes();
        Files.write(dirA.resolve("doc.txt"), content);
        Files.write(dirB.resolve("doc_copy.txt"), content);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Split Summary Test",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), 1, "LocalA"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "LocalB")
                ),
                List.of(), false, null, false));
        String scanId = scan.getId();

        // Add a SharePoint folder + duplicate group to test both local and SharePoint counters
        CleaningScanFolderEntity spFolder = folderRepo.save(new CleaningScanFolderEntity(
                scanId, CleaningModels.SourceType.SHAREPOINT, "drive:d1", "SharePoint Lib", 2, null));
        long spSize = 2048L;
        jdbcTemplate.update("""
                INSERT INTO cleaning_files (scan_id, folder_id, relative_path, relative_path_lower, file_name_lower,
                    size_bytes, sha256, suggestion, reason, choice_source, group_size, reclaimable_bytes, ged_known)
                VALUES (?, ?, 'sp1.pdf', 'sp1.pdf', 'sp1.pdf', ?, 'sha-sp-1', 'KEEP', 'OLDEST_MODIFIED', 'RULE', 2, ?, FALSE)
                """, scanId, spFolder.getId(), spSize, spSize);
        Long spRefId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND sha256 = 'sha-sp-1'", Long.class, scanId);
        jdbcTemplate.update("UPDATE cleaning_files SET reference_file_id = ? WHERE id = ?", spRefId, spRefId);
        jdbcTemplate.update("""
                INSERT INTO cleaning_files (scan_id, folder_id, relative_path, relative_path_lower, file_name_lower,
                    size_bytes, sha256, suggestion, reason, reference_file_id, choice_source, group_size, reclaimable_bytes, ged_known)
                VALUES (?, ?, 'sp2.pdf', 'sp2.pdf', 'sp2.pdf', ?, 'sha-sp-1', 'REMOVE_CANDIDATE', 'EXACT_COPY', ?, 'RULE', 2, 0, FALSE)
                """, scanId, spFolder.getId(), spSize, spRefId);

        // Patch the local group to KEEP_ALL -> local reclaimable becomes 0, SharePoint stays spSize
        var groups = queryService.listExactGroups(scanId, null, null, "reclaimable", null, null, 10);
        String localSha = groups.items().stream()
                .map(CleaningDtos.ExactGroupItem::sha256)
                .filter(s -> !"sha-sp-1".equals(s))
                .findFirst().orElseThrow();

        correctionService.patchGroup(scanId, localSha, new CleaningDtos.GroupPatchRequest("KEEP_ALL", null));
        CleaningDtos.ScanSummary afterLocalKeepAll = queryService.parseSummary(scanRepo.findById(scanId).orElseThrow());
        assertThat(afterLocalKeepAll.reclaimableBytesLocal()).isEqualTo(0L);
        assertThat(afterLocalKeepAll.reclaimableBytesSharePoint()).isEqualTo(spSize);
        assertThat(afterLocalKeepAll.reclaimableBytes()).isEqualTo(spSize);

        // Now patch SharePoint group to KEEP_ALL -> both become 0
        correctionService.patchGroup(scanId, "sha-sp-1", new CleaningDtos.GroupPatchRequest("KEEP_ALL", null));
        CleaningDtos.ScanSummary afterSpKeepAll = queryService.parseSummary(scanRepo.findById(scanId).orElseThrow());
        assertThat(afterSpKeepAll.reclaimableBytesLocal()).isEqualTo(0L);
        assertThat(afterSpKeepAll.reclaimableBytesSharePoint()).isEqualTo(0L);
        assertThat(afterSpKeepAll.reclaimableBytes()).isEqualTo(0L);
    }
}
