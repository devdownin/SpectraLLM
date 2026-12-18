package fr.spectra.cleaning;

import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.service.GedService;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lots B et C : documents anciens, actions en lot, éditions annuelles, réimport de l'Excel, décisions. */
@SpringBootTest
class CleaningBulkArchiveAndImportTest {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        rootDir = Files.createTempDirectory("spectra-cleaning-lots-bc").toRealPath();
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:lotsbc;DB_CLOSE_DELAY=-1");
        registry.add("spectra.sources.local-roots", () -> rootDir.toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.min-words", () -> "20");
    }

    static Path rootDir;

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningVersionService versionService;
    @Autowired private CleaningArchiveExportService exportService;
    @Autowired private CleaningArchiveImportService importService;
    @Autowired private CleaningDecisionService decisionService;
    @Autowired private CleaningDecisionRepository decisionRepo;
    @Autowired private IngestedFileRepository ingestedFileRepo;
    @Autowired private GedService gedService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<String> scans = new ArrayList<>();
    private final List<String> gedShas = new ArrayList<>();

    @AfterEach
    void cleanup() {
        scans.forEach(scanService::deleteScan);
        gedShas.forEach(ingestedFileRepo::deleteById);
        decisionRepo.deleteAll();
    }

    private String scan(Path dir) {
        String id = scanService.runScanSync(new CleaningDtos.ScanRequest("Lots B et C",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), 1, "Docs")),
                List.of(), true, null, false)).getId();
        scans.add(id);
        return id;
    }

    private static Path write(Path dir, String name, String content, int yearsOld) throws Exception {
        Path f = Files.writeString(dir.resolve(name), content);
        Files.setLastModifiedTime(f, FileTime.from(Instant.now().minus(365L * yearsOld + 30, ChronoUnit.DAYS)));
        return f;
    }

    private static CleaningDtos.ArchiveBulkRequest byIds(String action, List<Long> ids) {
        return new CleaningDtos.ArchiveBulkRequest(action, ids, null, null, null, null, null, null);
    }

    @Test
    void staleDocumentsAreListedOldestFirstAndArchivedInBulk() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("stale"));
        for (int i = 1; i <= 5; i++) write(dir, "vieux_" + i + ".txt", "contenu ancien " + "x".repeat(i), 5 + i);
        write(dir, "recent.txt", "contenu recent", 1);
        write(dir, "copie_a.txt", "meme contenu exact", 8);
        write(dir, "copie_b.txt", "meme contenu exact", 8);
        String id = scan(dir);

        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            var page = queryService.listFiles(id, null, null, null, null, null, 5, null, cursor, 2);
            // La copie en trop et le document récent sont écartés.
            assertThat(page.total()).isEqualTo(6L);
            page.items().forEach(f -> seen.add(f.relativePath()));
            cursor = page.nextCursor();
        } while (cursor != null);
        assertThat(seen).hasSize(6).doesNotHaveDuplicates().startsWith("vieux_5.txt", "vieux_4.txt")
                .endsWith("vieux_1.txt").doesNotContain("recent.txt");

        // Nombre affiché périmé : rien ne change.
        var wrong = new CleaningDtos.ArchiveBulkRequest("ADD", null, 5, null, null, null, "vieux", 9L);
        assertThatThrownBy(() -> versionService.bulkArchive(id, wrong)).isInstanceOf(IllegalStateException.class);
        assertThat(versionService.listArchive(id, CleaningVersionService.ArchiveFilter.NONE, "name", null, 50).totalCount()).isZero();

        var all = versionService.bulkArchive(id,
                new CleaningDtos.ArchiveBulkRequest("ADD", null, 5, null, null, null, "vieux", 5L));
        assertThat(all.changed()).isEqualTo(5L);
        assertThat(all.archiveCount()).isEqualTo(5L);

        var asc = versionService.listArchive(id, CleaningVersionService.ArchiveFilter.NONE, "size", "asc", null, 50);
        assertThat(asc.items()).extracting(i -> i.file().relativePath()).startsWith("vieux_1.txt").endsWith("vieux_5.txt");
        var desc = versionService.listArchive(id, CleaningVersionService.ArchiveFilter.NONE, "name", "desc", null, 50);
        assertThat(desc.items().get(0).file().relativePath()).isEqualTo("vieux_5.txt");

        // Sélection : une copie exacte en trop est ignorée et comptée.
        Long extra = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND suggestion = 'REMOVE_CANDIDATE'", Long.class, id);
        Long recent = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND relative_path = 'recent.txt'", Long.class, id);
        var picked = versionService.bulkArchive(id, byIds("ADD", List.of(extra, recent)));
        assertThat(picked.changed()).isEqualTo(1L);
        assertThat(picked.skipped()).isEqualTo(1L);
        assertThat(versionService.bulkArchive(id, byIds("REMOVE", List.of(recent))).archiveCount()).isEqualTo(5L);

        // Retrait de toute la liste filtrée.
        var removed = versionService.bulkArchive(id,
                new CleaningDtos.ArchiveBulkRequest("REMOVE", null, null, null, null, null, "vieux_1", 1L));
        assertThat(removed.archiveCount()).isEqualTo(4L);

        assertThatThrownBy(() -> versionService.bulkArchive(id, byIds("ADD", List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> versionService.bulkArchive(id,
                new CleaningDtos.ArchiveBulkRequest("ADD", null, null, null, null, null, null, 7L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void yearlyEditionsFormAProbableFamilyButSeriesDoNot() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("years"));
        String budget = "budget annuel du service informatique couvrant les licences les serveurs la formation des agents "
                + "la maintenance du parc les contrats de support les prestations externes et les renouvellements prevus "
                + "par la direction generale apres validation du comite financier et des responsables de chaque pole ";
        write(dir, "Budget_2023.txt", budget + "exercice precedent", 2);
        write(dir, "Budget_2024_final.txt", budget + "exercice courant", 1);
        write(dir, "Rapport_2024-03.txt", budget + "rapport de mars", 1);
        write(dir, "Rapport_2024-04.txt", budget + "rapport de avril", 1);
        write(dir, "Planning_2023.txt", "planning des conges des equipes techniques pour la periode estivale avec les remplacements "
                + "prevus les astreintes du week end les numeros a appeler et les consignes de passation entre agents", 2);
        write(dir, "Planning_2024.txt", "nouvelle organisation entierement differente fondee sur des cycles de trois semaines sans "
                + "astreinte avec un outil partage une equipe volante et des regles simples de validation par chaque chef", 1);
        String id = scan(dir);

        var families = versionService.listFamilies(id, null, null, null, null, null, 10).items();
        assertThat(families).hasSize(1);
        var family = families.get(0);
        assertThat(family.orderStatus()).isEqualTo("PROBABLE");
        assertThat(family.contradictionNote()).contains("Éditions annuelles");
        assertThat(family.members().get(0).file().relativePath()).isEqualTo("Budget_2024_final.txt");
        // La confirmation en lot reste réservée aux ordres établis.
        assertThat(versionService.confirmEstablishedBatch(id).confirmedFamilies()).isZero();
    }

    @Test
    void yearEditionParsing() {
        assertThat(CleaningVersionSignals.parseYearEdition("budget 2023"))
                .isEqualTo(new CleaningVersionSignals.YearEdition("budget", 2023));
        for (String series : new String[]{"rapport 2024 03", "facture 2024 118", "2024", "plan 2023 2024", "note 1234", "budget"}) {
            assertThat(CleaningVersionSignals.parseYearEdition(series)).as(series).isNull();
        }
    }

    @Test
    void importArchivesOnlyDatedDocumentsKnownToGed() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("import"));
        for (String n : List.of("a", "b", "c", "d", "e")) write(dir, n + ".txt", "document " + n + " a archiver", 6);
        String id = scan(dir);
        versionService.bulkArchive(id, new CleaningDtos.ArchiveBulkRequest("ADD", null, 5, null, null, null, null, 5L));
        Map<String, String> shas = new java.util.HashMap<>();
        for (var i : versionService.listArchive(id, CleaningVersionService.ArchiveFilter.NONE, "name", null, 50).items()) {
            shas.put(i.file().relativePath().substring(0, 1), i.file().sha256());
        }
        for (String n : List.of("a", "b", "d", "e")) {
            jdbcTemplate.update("""
                    INSERT INTO ingested_files (sha256, file_name, format, chunks_created, ingested_at, collection_name, lifecycle)
                    VALUES (?, ?, 'TXT', 1, ?, 'spectra_documents', 'INGESTED')
                    """, shas.get(n), n + ".txt", Timestamp.from(Instant.now()));
            gedShas.add(shas.get(n));
        }
        jdbcTemplate.update("UPDATE cleaning_files SET ged_known = TRUE, ged_lifecycle = 'INGESTED' WHERE scan_id = ?", id);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        exportService.writeArchiveXlsx(id, out);
        byte[] filled;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(out.toByteArray()))) {
            Sheet s = wb.getSheet("À archiver");
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.createDataFormat().getFormat("dd/mm/yyyy"));
            for (Row r : s) {
                switch (r.getCell(1).getStringCellValue()) {
                    case "a.txt" -> { // vraie date Excel
                        r.createCell(14).setCellValue(LocalDate.of(2026, 1, 15));
                        r.getCell(14).setCellStyle(dateStyle);
                        r.createCell(15).setCellValue("\\\\coffre\\2026\\a.txt");
                    }
                    case "b.txt" -> r.createCell(14).setCellValue("15/02/2026"); // date saisie en texte
                    case "c.txt" -> r.createCell(14).setCellValue("2026-03-01"); // inconnu de la GED
                    case "d.txt" -> r.createCell(14).setCellValue("fait");
                    default -> { }
                }
            }
            // Copie de b.txt encore en place ailleurs dans la liste.
            Row copy = s.createRow(s.getLastRowNum() + 1);
            copy.createCell(1).setCellValue("b-bis.txt");
            copy.createCell(13).setCellValue(shas.get("b"));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            wb.write(o);
            filled = o.toByteArray();
        }

        var preview = importService.importWorkbook(new ByteArrayInputStream(filled), false, "moi");
        assertThat(preview.filledRows()).isEqualTo(4);
        assertThat(preview.counts()).containsOnly(Map.entry("READY", 1), Map.entry("COPY_PENDING", 1),
                Map.entry("NOT_IN_GED", 1), Map.entry("INVALID_DATE", 1));
        assertThat(lifecycle(shas.get("a"))).isEqualTo("INGESTED");

        var applied = importService.importWorkbook(new ByteArrayInputStream(filled), true, "moi");
        assertThat(applied.counts()).containsEntry("ARCHIVED", 1).doesNotContainKey("READY");
        assertThat(lifecycle(shas.get("a"))).isEqualTo("ARCHIVED");
        for (String n : List.of("b", "d", "e")) assertThat(lifecycle(shas.get(n))).as(n).isEqualTo("INGESTED");
        assertThat(gedService.getAuditTrail(shas.get("a"))).anySatisfy(e -> {
            assertThat(e.getActor()).isEqualTo("moi");
            assertThat(e.getDetails()).contains("2026-01-15", "coffre");
        });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT ged_lifecycle FROM cleaning_files WHERE scan_id = ? AND sha256 = ?", String.class, id, shas.get("a")))
                .isEqualTo("ARCHIVED");

        // Réimporter le même fichier ne change plus rien.
        assertThat(importService.importWorkbook(new ByteArrayInputStream(filled), true, "moi").counts())
                .containsEntry("ALREADY_ARCHIVED", 1).doesNotContainKey("ARCHIVED");
    }

    private String lifecycle(String sha) {
        return ingestedFileRepo.findById(sha).map(IngestedFileEntity::getLifecycle).orElseThrow().name();
    }

    @Test
    void importRejectsForeignFiles() throws Exception {
        assertThatThrownBy(() -> importService.importWorkbook(new ByteArrayInputStream("pas un classeur".getBytes()), false, null))
                .isInstanceOf(IllegalArgumentException.class);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            wb.createSheet("Autre").createRow(0).createCell(0).setCellValue("Nom");
            wb.write(o);
        }
        assertThatThrownBy(() -> importService.importWorkbook(new ByteArrayInputStream(o.toByteArray()), false, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Archivé le");
    }

    @Test
    void decisionSearchCoversThePathAndEveryPage() {
        for (int i = 0; i < 4; i++) {
            decisionRepo.save(new CleaningDecisionEntity("a".repeat(63) + i, "/srv/docs/Note_" + i + ".txt",
                    CleaningModels.HumanDecision.KEEP, null, null, null, "motif", "moi",
                    Instant.parse("2026-01-0" + (i + 1) + "T00:00:00Z"), null));
        }
        // La plus ancienne n'est pas sur la première page sans recherche.
        Map<String, Object> found = decisionService.listDecisions("KEEP", "note_0", 0, 1);
        assertThat(found.get("totalElements")).isEqualTo(1L);
        assertThat(decisionService.listDecisions(null, "note%0", 0, 10).get("totalElements")).isEqualTo(0L);
        assertThat(decisionService.listDecisions(null, null, 0, 10).get("totalElements")).isEqualTo(4L);
        assertThat(decisionService.listDecisions("REMOVE_PLANNED", null, 0, 10).get("totalElements")).isEqualTo(0L);
    }
}
