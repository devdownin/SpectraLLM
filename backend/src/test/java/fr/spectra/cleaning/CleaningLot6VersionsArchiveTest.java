package fr.spectra.cleaning;

import fr.spectra.model.ExtractedDocument;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.service.extraction.DocxExtractor;
import fr.spectra.service.extraction.PdfExtractor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Recette complète du Lot 6 (L6-1 à L6-8) :
 * - L6-1 : métadonnées internes DOCX/PDF, zéro extrait de texte en base
 * - L6-2 : familles de versions, exclusion séries factures/rapports, DOCX+PDF = 1 version
 * - L6-3 : ordre ESTABLISHED / PROBABLE / UNKNOWN (mtime seule -> UNKNOWN, contradiction -> UNKNOWN)
 * - L6-4 : confirmation famille -> TO_ARCHIVE (jamais REMOVE_CANDIDATE), lot réservé à ESTABLISHED, alerte GED RAG
 * - L6-6 : ajout manuel refuse REMOVE_CANDIDATE (409), retrait sans défaire la famille, rejet préserve ajouts manuels
 * - L6-7 : archive.xlsx (feuilles À archiver + À lire, =formula texte, contrôle live modifié/supprimé, 20 000 lignes < 30 s)
 */
@SpringBootTest
class CleaningLot6VersionsArchiveTest {

    @TempDir
    static Path rootDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_lot6_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.concurrency", () -> "2");
        registry.add("spectra.cleaning.min-words", () -> "50");
    }

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningVersionService versionService;
    @Autowired private CleaningArchiveExportService archiveExportService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private DocxExtractor docxExtractor;
    @Autowired private PdfExtractor pdfExtractor;
    @Autowired private IngestedFileRepository ingestedFileRepo;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<String> createdScanIds = new ArrayList<>();
    private final List<String> createdGedShas = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String id : createdScanIds) {
            try { scanService.deleteScan(id); } catch (Exception ignored) {}
        }
        createdScanIds.clear();
        for (String sha : createdGedShas) {
            try { ingestedFileRepo.deleteById(sha); } catch (Exception ignored) {}
        }
        createdGedShas.clear();
    }

    @Test
    void l6_1_extractorsProvideInternalModifiedDateAndDocxRevisionWithoutBreakingText() throws Exception {
        Path docx = rootDir.resolve("meta-test-" + UUID.randomUUID() + ".docx");
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(docx)) {
            doc.getProperties().getCoreProperties().setRevision("7");
            doc.getProperties().getCoreProperties().setModified("2026-02-03T10:15:30Z");
            doc.createParagraph().createRun().setText("Procedure accueil interne revision sept.");
            doc.write(out);
        }
        try (var in = Files.newInputStream(docx)) {
            ExtractedDocument extracted = docxExtractor.extract("meta.docx", in);
            assertThat(extracted.text()).contains("Procedure accueil interne");
            assertThat(extracted.metadata().get("revision")).isEqualTo("7");
            assertThat(extracted.metadata().get("modifiedDate")).startsWith("2026-02-03");
        }

        Path pdf = rootDir.resolve("meta-test-" + UUID.randomUUID() + ".pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            PDDocumentInformation info = new PDDocumentInformation();
            Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            cal.set(2026, Calendar.FEBRUARY, 5, 12, 0, 0);
            info.setModificationDate(cal);
            doc.setDocumentInformation(info);
            doc.save(pdf.toFile());
        }
        try (var in = Files.newInputStream(pdf)) {
            ExtractedDocument extracted = pdfExtractor.extract("meta.pdf", in);
            assertThat(extracted.metadata().get("modifiedDate")).startsWith("2026-02-05");
        }
    }

    @Test
    void l6_2_3_4_6_7_versionsFamiliesOrderGedAlertArchiveAndLiveExcelCheck() throws Exception {
        Path root = rootDir.resolve("corpus-l6-" + UUID.randomUUID());
        Files.createDirectories(root);

        String secretSnippet = "EXTRAIT_SECRET_INTERDIT_L6";
        String baseProcedure = "Procedure interne d accueil et d integration des nouveaux collaborateurs "
                + "au sein de la direction informatique et des services documentaires " + secretSnippet + " "
                + "decrivant la remise du materiel, la creation des comptes applicatifs, la sensibilisation "
                + "a la securite des donnees, les regles d archivage, la gestion des acces reseau, "
                + "les points de controle avec le responsable d equipe, les formations obligatoires "
                + "et le suivi trimestriel de la periode d integration dans l entreprise. ";

        // 1. ESTABLISHED family: Procedure_accueil v2, v3, v4 (+ exported PDF of v4 = SAME_TEXT -> still 3 logical versions!)
        Path v2 = root.resolve("Procedure_accueil_v2.txt");
        Path v3 = root.resolve("Procedure_accueil_v3.txt");
        Path v4Docx = root.resolve("Procedure_accueil_v4.docx");
        Path v4Pdf = root.resolve("Procedure_accueil_v4.pdf");
        Files.writeString(v2, baseProcedure + "Version 2 publiee pour l annee precedente.", StandardCharsets.UTF_8);
        Files.writeString(v3, baseProcedure + "Version 3 avec mise a jour des acces.", StandardCharsets.UTF_8);
        String v4Text = baseProcedure + "Version 4 annule et remplace la version 3.";
        writeDocx(v4Docx, v4Text);
        writePdf(v4Pdf, v4Text);

        // Set increasing timestamps so OS mtime does NOT contradict ESTABLISHED order
        Files.setLastModifiedTime(v2, FileTime.from(Instant.parse("2024-01-10T10:00:00Z")));
        Files.setLastModifiedTime(v3, FileTime.from(Instant.parse("2025-03-12T10:00:00Z")));
        Files.setLastModifiedTime(v4Docx, FileTime.from(Instant.parse("2026-02-03T10:00:00Z")));
        Files.setLastModifiedTime(v4Pdf, FileTime.from(Instant.parse("2026-02-03T10:00:00Z")));

        // Mark v3 as INGESTED in GED (while v4 is NOT!) -> triggers hasGedOld + gedAlertPriority!
        String v3Sha = sha256File(v3);
        jdbcTemplate.update("""
                INSERT INTO ingested_files (sha256, file_name, format, chunks_created, ingested_at, collection_name, lifecycle)
                VALUES (?, 'Procedure_accueil_v3.txt', 'TXT', 3, ?, 'spectra_documents', 'INGESTED')
                """, v3Sha, Timestamp.from(Instant.now()));
        createdGedShas.add(v3Sha);

        // 2. CONTRADICTORY family -> MUST be UNKNOWN with contradictionNote!
        String baseCharte = "Charte informatique et reglement d utilisation des postes de travail et messageries "
                + "professionnelles definissant les droits et devoirs des utilisateurs, la protection des mots de passe, "
                + "le chiffrement des supports amovibles, le signalement des incidents de securite et les regles de "
                + "teletravail applicables a l ensemble du personnel permanent et des prestataires externes. ";
        Path contra1 = root.resolve("Charte_v1.txt");
        Path contra3 = root.resolve("Charte_v3.txt");
        Files.writeString(contra1, baseCharte + "Charte version 1 initiale.", StandardCharsets.UTF_8);
        Files.writeString(contra3, baseCharte + "Charte version 2 publiee officiellement.", StandardCharsets.UTF_8);

        // 3. WEAK-ONLY family (only status words / mtime, NO version numbers) -> MUST be UNKNOWN (mtime alone never marks OLD!)
        String basePolitique = "Politique generale de sauvegarde et de continuite d activite couvrant les serveurs "
                + "de production, les bases relationnelles, la replication hors site, les tests de restauration "
                + "semestriels, les objectifs de temps de reprise et les responsabilites d astreinte technique. ";
        Path weakA = root.resolve("Politique_draft.txt");
        Path weakB = root.resolve("Politique_final.txt");
        Files.writeString(weakA, basePolitique + "Politique interne edition un.", StandardCharsets.UTF_8);
        Files.writeString(weakB, basePolitique + "Politique interne edition deux.", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(weakA, FileTime.from(Instant.parse("2023-01-01T10:00:00Z")));
        Files.setLastModifiedTime(weakB, FileTime.from(Instant.parse("2026-01-01T10:00:00Z")));

        // 4. SERIES EXCLUSION (must NOT form families!): numbered invoices & monthly reports
        String baseFacture = "Facture commerciale de prestations de maintenance logicielle emise pour le compte "
                + "du client avec detail des jours consommes, coordonnees bancaires, conditions de reglement "
                + "a trente jours et mentions legales obligatoires de l entreprise prestataire. ";
        Files.writeString(root.resolve("Facture_2024-118.txt"), baseFacture + "Facture numero 118 montant 1200 euros.", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Facture_2024-119.txt"), baseFacture + "Facture numero 119 montant 3400 euros.", StandardCharsets.UTF_8);
        String baseRapport = "Rapport d activite mensuel presentant les indicateurs de performance, le nombre "
                + "de tickets resolus, le temps moyen de reponse, les evolutions deployees en production "
                + "et le plan d actions prevu pour le mois suivant par l equipe exploitation. ";
        Files.writeString(root.resolve("Rapport_2024-03.txt"), baseRapport + "Rapport mensuel mars 2024.", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Rapport_2024-04.txt"), baseRapport + "Rapport mensuel avril 2024.", StandardCharsets.UTF_8);

        // 5. Exact copy pair + formula-injection filename for manual archive test
        Path exact1 = root.resolve("Guide_Ref.txt");
        Path exact2 = root.resolve("Guide_Ref_Copie.txt");
        byte[] exactBytes = "Guide de reference exacte identique binaire.".repeat(20).getBytes(StandardCharsets.UTF_8);
        Files.write(exact1, exactBytes);
        Files.write(exact2, exactBytes);
        Path evilFile = root.resolve("=SUM(1+1)_manuel.txt");
        Files.writeString(evilFile, "Document manuel avec nom commençant par egal.", StandardCharsets.UTF_8);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Test Lot 6",
                List.of(new CleaningDtos.FolderRequest("LOCAL", root.toString(), 1, "Docs")),
                List.of(), true, 0.85, true));
        createdScanIds.add(scan.getId());
        assertThat(scan.getStatus()).isEqualTo(CleaningModels.ScanStatus.COMPLETED);

        // L6-1: Zero text snippet stored in version_signals_json
        Integer leakedSignals = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND version_signals_json LIKE ?",
                Integer.class, scan.getId(), "%" + secretSnippet + "%");
        assertThat(leakedSignals).isZero();

        // List families
        CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> famPage =
                versionService.listFamilies(scan.getId(), null, null, null, null, null, 50);
        List<CleaningDtos.VersionFamilyDto> families = famPage.items();

        // L6-2: Facture_2024-118/119 and Rapport_2024-03/04 MUST NOT form families!
        assertThat(families).noneMatch(f -> f.label().toLowerCase(Locale.ROOT).contains("facture"));
        assertThat(families).noneMatch(f -> f.label().toLowerCase(Locale.ROOT).contains("rapport"));

        // Find Procedure accueil family (should be FIRST because hasGedOld + gedAlertPriority!)
        CleaningDtos.VersionFamilyDto procFam = families.stream()
                .filter(f -> f.label().toLowerCase(Locale.ROOT).contains("procedure"))
                .findFirst().orElseThrow();
        assertThat(families.get(0).id()).isEqualTo(procFam.id());
        assertThat(procFam.orderStatus()).isEqualTo("ESTABLISHED");
        assertThat(procFam.hasGedOld()).isTrue();
        assertThat(procFam.gedAlertPriority()).isTrue();
        // DOCX + PDF of v4 count as 1 logical version -> 3 members (v4, v3, v2)!
        assertThat(procFam.memberCount()).isEqualTo(3);

        // Contradictory family -> UNKNOWN with contradictionNote
        CleaningDtos.VersionFamilyDto contraFam = families.stream()
                .filter(f -> f.label().toLowerCase(Locale.ROOT).contains("charte"))
                .findFirst().orElseThrow();
        assertThat(contraFam.orderStatus()).isEqualTo("UNKNOWN");
        assertThat(contraFam.contradictionNote()).isNotBlank();
        assertThat(contraFam.members()).allMatch(m -> "UNORDERED".equals(m.role()));

        // Weak-only family -> UNKNOWN (mtime alone never marks OLD!)
        CleaningDtos.VersionFamilyDto weakFam = families.stream()
                .filter(f -> f.label().toLowerCase(Locale.ROOT).contains("politique"))
                .findFirst().orElseThrow();
        assertThat(weakFam.orderStatus()).isEqualTo("UNKNOWN");
        assertThat(weakFam.members()).allMatch(m -> "UNORDERED".equals(m.role()));

        // L6-4: Batch confirm confirms ONLY ESTABLISHED (procFam), ignores UNKNOWN (contraFam, weakFam)
        CleaningDtos.BatchConfirmResult batchRes = versionService.confirmEstablishedBatch(scan.getId());
        assertThat(batchRes.confirmedFamilies()).isEqualTo(1L);
        assertThat(batchRes.archivedFiles()).isEqualTo(2L); // v3 and v2
        // La confirmation en lot est mémorisée pour les analyses suivantes, comme la confirmation individuelle.
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cleaning_decisions WHERE source_scan_id = ?",
                Long.class, scan.getId())).isPositive();

        // No old version ever gets REMOVE_CANDIDATE!
        Integer oldRemoveCandidates = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cleaning_files f
                JOIN cleaning_version_members m ON m.file_id = f.id
                WHERE f.scan_id = ? AND m.role = 'OLD' AND f.suggestion = 'REMOVE_CANDIDATE'
                """, Integer.class, scan.getId());
        assertThat(oldRemoveCandidates).isZero();

        // L6-6: Manual add refuses REMOVE_CANDIDATE (409) with referenceFileId
        Long copyFileId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND suggestion = 'REMOVE_CANDIDATE' LIMIT 1",
                Long.class, scan.getId());
        assertThatThrownBy(() -> versionService.addManualArchive(scan.getId(), copyFileId))
                .isInstanceOf(CleaningVersionService.ExactCopyArchiveConflictException.class);

        // Manual add of =SUM(1+1)_manuel.txt succeeds
        Long evilFileId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND relative_path = '=SUM(1+1)_manuel.txt'",
                Long.class, scan.getId());
        versionService.addManualArchive(scan.getId(), evilFileId);

        // Archive list now has 3 items (v2, v3, =SUM(1+1)_manuel.txt)
        CleaningDtos.ArchiveListResponse arch = versionService.listArchive(scan.getId(), CleaningVersionService.ArchiveFilter.NONE, "folder", null, 50);
        assertThat(arch.totalCount()).isEqualTo(3L);

        // Sans display-path : chemin complet du serveur, jamais « libellé/chemin relatif »
        assertThat(arch.items()).allSatisfy(i -> {
            assertThat(Path.of(i.file().displayPath())).isAbsolute();
            assertThat(i.file().displayPath()).endsWith(i.file().relativePath());
        });

        // Recherche : même résultat à l'écran et dans l'Excel ; « _ » n'est pas un joker
        var search = new CleaningVersionService.ArchiveFilter(null, null, null, "ACCUEIL_v2");
        assertThat(versionService.listArchive(scan.getId(), search, "folder", null, 50).displayedCount()).isEqualTo(1L);
        assertThat(versionService.listArchive(scan.getId(),
                new CleaningVersionService.ArchiveFilter(null, null, null, "accueil%v2"), "folder", null, 50).displayedCount()).isZero();
        ByteArrayOutputStream filtered = new ByteArrayOutputStream();
        archiveExportService.writeArchiveXlsx(scan.getId(), search, filtered);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(filtered.toByteArray()))) {
            assertThat(wb.getSheet("À archiver").getLastRowNum()).isEqualTo(1);
            assertThat(wb.getSheet("À archiver").getRow(1).getCell(2).getStringCellValue())
                    .isEqualTo(v2.toRealPath().toString());
            List<String> notes = new ArrayList<>();
            wb.getSheet("À lire").forEach(row -> notes.add(row.getCell(0).getStringCellValue()));
            assertThat(notes).contains("Liste filtrée", "Avertissement chemins");
        }

        // L6-7: Live pre-export check — modify v2 and delete evilFile before generating archive.xlsx!
        Files.writeString(v2, "MODIFIED_AFTER_SCAN", StandardCharsets.UTF_8);
        Files.delete(evilFile);

        ByteArrayOutputStream xlsxBytes = new ByteArrayOutputStream();
        archiveExportService.writeArchiveXlsx(scan.getId(), xlsxBytes);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsxBytes.toByteArray()))) {
            Sheet archiveSheet = wb.getSheet("À archiver");
            Sheet readmeSheet = wb.getSheet("À lire");
            assertThat(archiveSheet).isNotNull();
            assertThat(readmeSheet).isNotNull();
            assertThat(archiveSheet.getLastRowNum()).isEqualTo(3);

            boolean foundEvilAsString = false;
            boolean foundModifiedWarning = false;
            boolean foundMissingWarning = false;
            for (int r = 1; r <= archiveSheet.getLastRowNum(); r++) {
                Row row = archiveSheet.getRow(r);
                Cell nameCell = row.getCell(1);
                Cell verifyCell = row.getCell(12);
                String name = nameCell.getStringCellValue();
                String verify = verifyCell.getStringCellValue();
                if ("=SUM(1+1)_manuel.txt".equals(name)) {
                    assertThat(nameCell.getCellType()).isEqualTo(CellType.STRING);
                    foundEvilAsString = true;
                    if (verify.contains("introuvable")) foundMissingWarning = true;
                }
                if ("Procedure_accueil_v2.txt".equals(name) && verify.contains("modifié")) {
                    foundModifiedWarning = true;
                }
            }
            assertThat(foundEvilAsString).isTrue();
            assertThat(foundModifiedWarning).isTrue();
            assertThat(foundMissingWarning).isTrue();
        }

        // L6-6: Removing v2 from archive does NOT break/unconfirm procFam!
        Long v2FileId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND relative_path = 'Procedure_accueil_v2.txt'",
                Long.class, scan.getId());
        versionService.removeFromArchive(scan.getId(), v2FileId);
        CleaningDtos.VersionFamilyDto procAfterRemove = versionService.listFamilies(scan.getId(), null, null, null, "procedure", null, 10)
                .items().get(0);
        assertThat(procAfterRemove.userStatus()).isEqualTo("CONFIRMED");

        // L6-6: Rejecting procFam removes v3 (OLD_VERSION_CONFIRMED) but PRESERVES manual =SUM(1+1)_manuel.txt (USER_ARCHIVE)!
        versionService.patchFamily(scan.getId(), procFam.id(),
                new CleaningDtos.FamilyPatchRequest("REJECT", null, null, null));
        CleaningDtos.ArchiveListResponse archAfterReject = versionService.listArchive(scan.getId(), CleaningVersionService.ArchiveFilter.NONE, "folder", null, 50);
        assertThat(archAfterReject.totalCount()).isEqualTo(1L);
        assertThat(archAfterReject.items().get(0).file().relativePath()).isEqualTo("=SUM(1+1)_manuel.txt");
    }

    @Test
    void l6_7_benchmark20kRowsStreamingArchiveXlsxUnder30Seconds() throws Exception {
        String scanId = "bench-l6-20k-" + UUID.randomUUID();
        createdScanIds.add(scanId);
        Instant now = Instant.now();

        jdbcTemplate.update("""
                INSERT INTO cleaning_scans (id, label, status, files_seen, files_failed, bytes_seen, created_at, completed_at)
                VALUES (?, 'Benchmark 20k Archive', 'COMPLETED', 20000, 0, 20480000, ?, ?)
                """, scanId, Timestamp.from(now), Timestamp.from(now));
        jdbcTemplate.update("""
                INSERT INTO cleaning_scan_folders (scan_id, source_type, folder_path, label, position, status, files_seen, bytes_seen)
                VALUES (?, 'LOCAL', ?, 'Partage20k', 0, 'COMPLETED', 20000, 20480000)
                """, scanId, rootDir.toAbsolutePath().toString());
        Long folderId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_scan_folders WHERE scan_id = ?", Long.class, scanId);

        int totalRows = 20_000;
        List<Object[]> batch = new ArrayList<>(1000);
        for (int i = 1; i <= totalRows; i++) {
            String rel = "d" + (i % 100) + "/doc_" + i + "_v1.pdf";
            // Leave real_path null so benchmark measures pure H2 + POI SXSSFWorkbook streaming throughput
            batch.add(new Object[]{
                    scanId, folderId, rel, null, "doc_" + i + "_v1.pdf", rel, "pdf",
                    1024L * (1 + (i % 500)), Timestamp.from(now), "sha" + i,
                    "TO_ARCHIVE", "OLD_VERSION_CONFIRMED", "USER"
            });
            if (batch.size() == 1000) {
                jdbcTemplate.batchUpdate("""
                        INSERT INTO cleaning_files (
                            scan_id, folder_id, relative_path, real_path, file_name_lower, relative_path_lower,
                            extension, size_bytes, modified_at, sha256, suggestion, reason, choice_source
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, batch);
                batch.clear();
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long t0 = System.nanoTime();
        archiveExportService.writeArchiveXlsx(scanId, out);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        System.out.printf(Locale.ROOT,
                "L6-7 20k archive.xlsx benchmark: duration=%dms, sizeKB=%d%n",
                elapsedMs, out.size() / 1024);

        assertThat(out.size()).isGreaterThan(100_000);
        assertThat(elapsedMs).isLessThan(30_000L);
    }

    private static void writeDocx(Path target, String text) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(target)) {
            doc.createParagraph().createRun().setText(text);
            doc.write(out);
        }
    }

    private static void writePdf(Path target, String text) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                cs.newLineAtOffset(40, 720);
                String[] words = text.split("\\s+");
                StringBuilder line = new StringBuilder();
                for (String w : words) {
                    if (line.length() + w.length() + 1 > 80) {
                        cs.showText(line.toString());
                        cs.newLineAtOffset(0, -14);
                        line.setLength(0);
                    }
                    if (!line.isEmpty()) line.append(' ');
                    line.append(w);
                }
                if (!line.isEmpty()) cs.showText(line.toString());
                cs.endText();
            }
            doc.save(target.toFile());
        }
    }

    private static String sha256File(Path p) throws Exception {
        var md = java.security.MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(p));
        return HexFormat.of().formatHex(md.digest());
    }
}
