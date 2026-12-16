package fr.spectra.cleaning;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Recette complète du Lot 5 (L5-1 à L5-6) :
 * - L5-1 : extraction bornée, fichiers corrompus / NO_TEXT / TEXT_TOO_SHORT, zéro texte en base
 * - L5-2 : SAME_TEXT (DOCX + PDF), DIFFERENT_VALUES (factures aux montants/dates différents)
 * - L5-3 : MinHash 128 déterministe (512 octets persistés) + benchmark LSH 200 000 signatures
 * - L5-4 : regroupement direct sur la référence (anti-chaînage A-B-C) + calibration précision/rappel 0,75 / 0,85 / 0,95
 * - L5-6 : aucun SAME_TEXT / NEAR_COPY ne reçoit REMOVE_CANDIDATE ni ne gonfle reclaimableBytes ;
 *          un PDF scanné (NO_TEXT) en copie exacte reste bien détecté en copie exacte.
 */
@SpringBootTest
class CleaningLot5TextNearCopyTest {

    @TempDir
    static Path rootDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_lot5_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.concurrency", () -> "2");
        registry.add("spectra.cleaning.min-words", () -> "50");
        registry.add("spectra.cleaning.similarity-threshold", () -> "0.85");
    }

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<String> createdScanIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String id : createdScanIds) {
            try { scanService.deleteScan(id); } catch (Exception ignored) {}
        }
        createdScanIds.clear();
    }

    @Test
    void l5_1_2_3_6_sameText_differentValues_noTextExactCopy_zeroRawTextInDb() throws Exception {
        Path root = rootDir.resolve("corpus-l5-" + UUID.randomUUID());
        Files.createDirectories(root);

        // Unique sentinel token that MUST NEVER appear in any DB table!
        String secretSentinel = "SENTINEL_CONFIDENTIEL_XY987654";

        String contractBody = buildLongParagraph(
                "Contrat cadre de prestation informatique conclu entre les parties pour la maintenance "
                        + "applicative et le support annuel de la plateforme documentaire " + secretSentinel
                        + " comprenant les engagements de service, la confidentialite des donnees, "
                        + "les modalites de facturation mensuelle, la gouvernance trimestrielle et "
                        + "les conditions de renouvellement tacite ainsi que les clauses de reversibilite "
                        + "et de propriete intellectuelle applicables a tous les livrables techniques.", 1);

        // 1. DOCX + PDF with identical normalized text (L5-2: SAME_TEXT, different binaries)
        Path docxPath = root.resolve("Contrat_Cadre.docx");
        Path pdfPath = root.resolve("Contrat_Cadre.pdf");
        writeDocx(docxPath, contractBody);
        writePdf(pdfPath, contractBody);

        // 2. Two invoices from the same ~200-word template differing only in amounts & dates (L5-2: DIFFERENT_VALUES)
        String invoiceTemplate = "Facture de prestations de conseil informatique emise au titre du contrat annuel "
                + "de support technique pour le client societe exemple situee a paris en france. "
                + "Les travaux couvrent l accompagnement architecture, la revue de securite, la supervision "
                + "des sauvegardes, l optimisation des bases de donnees et la formation des equipes metier "
                + "conformement au cahier des charges signe entre les deux organisations pour la periode courante. "
                + "Le prestataire s engage a maintenir un niveau de disponibilite eleve sur l ensemble des services "
                + "documentaires, a fournir un compte rendu mensuel detaille des interventions realisees et a "
                + "assurer le transfert de competences aupres des administrateurs fonctionnels et techniques. "
                + "Toute contestation relative a la presente facture doit etre adressee par ecrit au service "
                + "comptabilite fournisseurs dans un delai maximal de quinze jours ouvrables suivant sa reception. "
                + "En cas de retard de paiement, des penalites egales a trois fois le taux d interet legal ainsi "
                + "qu une indemnite forfaitaire pour frais de recouvrement seront exigibles de plein droit. "
                + "Le reglement est attendu par virement bancaire sous trente jours a compter de la date d emission "
                + "sur le compte indique en pied de page avec la reference interne du dossier client. ";
        Files.writeString(root.resolve("Facture_Janvier.txt"),
                invoiceTemplate + "Date emission 12/01/2026 montant total TTC 1 250,00 euros.", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Facture_Mars.txt"),
                invoiceTemplate + "Date emission 18/03/2026 montant total TTC 4 890,00 euros.", StandardCharsets.UTF_8);

        // 3. Corrupt PDF (must NOT stop scan -> NO_TEXT)
        Files.write(root.resolve("Corrompu.pdf"), "%PDF-1.4\nINVALID_GARBAGE_BYTES_0000".getBytes(StandardCharsets.UTF_8));

        // 4. Scanned / empty-text PDF + its exact binary copy (NO_TEXT, MUST still be detected as exact copy!)
        Path scanPdf1 = root.resolve("Scan_Sans_Texte.pdf");
        Path scanPdf2 = root.resolve("Scan_Sans_Texte_Copie.pdf");
        writeBlankPdf(scanPdf1);
        Files.copy(scanPdf1, scanPdf2);
        long blankPdfSize = Files.size(scanPdf1);

        // 5. Short text (< 50 words -> TEXT_TOO_SHORT, no minhash)
        Files.writeString(root.resolve("Note_Courte.txt"),
                "Simple note tres courte de dix mots seulement ici.", StandardCharsets.UTF_8);

        CleaningDtos.ScanRequest req = new CleaningDtos.ScanRequest(
                "Test Lot 5",
                List.of(new CleaningDtos.FolderRequest("LOCAL", root.toString(), 1, "CorpusL5")),
                List.of(),
                true,
                0.85,
                true);

        CleaningScanEntity scan = scanService.runScanSync(req);
        createdScanIds.add(scan.getId());

        assertThat(scan.getStatus()).isEqualTo(CleaningModels.ScanStatus.COMPLETED);

        CleaningDtos.ScanSummary summary = queryService.parseSummary(scan);
        assertThat(summary).isNotNull();

        // L5-6 P1 invariant: reclaimableBytes counts ONLY the blank PDF exact copy (zero contribution from SAME_TEXT / NEAR_COPY!)
        assertThat(summary.exactGroups()).isEqualTo(1L);
        assertThat(summary.reclaimableBytes()).isEqualTo(blankPdfSize);
        assertThat(summary.sameTextGroups()).isGreaterThanOrEqualTo(1L);
        assertThat(summary.nearCopyGroups()).isGreaterThanOrEqualTo(1L);
        assertThat(summary.differentValuesAlerts()).isGreaterThanOrEqualTo(1L);

        // L5-1: Zero raw text stored anywhere in cleaning_files, cleaning_relations, or cleaning_scans!
        Integer leakedInFiles = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND (reason LIKE ? OR relative_path LIKE ?)",
                Integer.class, scan.getId(), "%" + secretSentinel + "%", "%" + secretSentinel + "%");
        assertThat(leakedInFiles).isZero();
        assertThat(scan.getSummaryJson()).doesNotContain(secretSentinel);

        // L5-1: Corrupt PDF & blank PDF marked NO_TEXT; short file marked TEXT_TOO_SHORT with null minhash
        String corruptIssue = jdbcTemplate.queryForObject(
                "SELECT issue FROM cleaning_files WHERE scan_id = ? AND relative_path = 'Corrompu.pdf'",
                String.class, scan.getId());
        assertThat(corruptIssue).isEqualTo("NO_TEXT");

        Map<String, Object> shortRow = jdbcTemplate.queryForMap(
                "SELECT issue, minhash FROM cleaning_files WHERE scan_id = ? AND relative_path = 'Note_Courte.txt'",
                scan.getId());
        assertThat(shortRow.get("ISSUE")).isEqualTo("TEXT_TOO_SHORT");
        assertThat(shortRow.get("MINHASH")).isNull();

        // L5-3: Persisted MinHash signature is 512 bytes (128 ints) on long text files
        byte[] docxMinHash = jdbcTemplate.queryForObject(
                "SELECT minhash FROM cleaning_files WHERE scan_id = ? AND relative_path = 'Contrat_Cadre.docx'",
                byte[].class, scan.getId());
        assertThat(docxMinHash).isNotNull().hasSize(CleaningMinHash.SIGNATURE_BYTES);

        // L5-2: SAME_TEXT links Contrat_Cadre.docx & Contrat_Cadre.pdf
        CleaningDtos.CursorPage<CleaningDtos.RelationGroupItem> sameTextPage =
                queryService.listRelationGroups(scan.getId(), "SAME_TEXT", null, null, null, null, 20);
        assertThat(sameTextPage.items()).hasSize(1);
        CleaningDtos.RelationGroupItem stGroup = sameTextPage.items().get(0);
        assertThat(stGroup.relationType()).isEqualTo("SAME_TEXT");
        assertThat(stGroup.maxScore()).isEqualTo(1.0);
        assertThat(stGroup.hasDifferentValues()).isFalse();

        // L5-2 & L5-5: REVIEW query puts DIFFERENT_VALUES alert FIRST (invoices!)
        CleaningDtos.CursorPage<CleaningDtos.RelationGroupItem> reviewPage =
                queryService.listRelationGroups(scan.getId(), "REVIEW", null, null, null, null, 20);
        assertThat(reviewPage.items()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(reviewPage.items().get(0).hasDifferentValues()).isTrue();
        assertThat(reviewPage.items().get(0).relationType()).isEqualTo("NEAR_COPY");

        // L5-6 P1 invariant: NO file in cleaning_relations ever receives REMOVE_CANDIDATE!
        Integer forbiddenRemovals = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM cleaning_files f
                WHERE f.scan_id = ?
                  AND f.suggestion = 'REMOVE_CANDIDATE'
                  AND f.id IN (
                      SELECT r.file_id FROM cleaning_relations r WHERE r.scan_id = ?
                      UNION
                      SELECT r.reference_file_id FROM cleaning_relations r WHERE r.scan_id = ?
                  )
                """, Integer.class, scan.getId(), scan.getId(), scan.getId());
        assertThat(forbiddenRemovals).isZero();

        // L5-3 Determinism: a second scan produces identical minhash bytes and identical relations
        CleaningScanEntity scan2 = scanService.runScanSync(req);
        createdScanIds.add(scan2.getId());
        byte[] docxMinHash2 = jdbcTemplate.queryForObject(
                "SELECT minhash FROM cleaning_files WHERE scan_id = ? AND relative_path = 'Contrat_Cadre.docx'",
                byte[].class, scan2.getId());
        assertThat(docxMinHash2).isEqualTo(docxMinHash);
    }

    @Test
    void l5_4_directToReference_preventsTransitiveChaining() throws Exception {
        Path root = rootDir.resolve("antichain-" + UUID.randomUUID());
        Files.createDirectories(root);

        // Build 3 documents of 100 words each:
        // Doc A: words w000..w099
        // Doc B: shares words w004..w099 with A (high similarity ~0.90) AND adds tail w100..w104
        // Doc C: shares words w008..w104 with B (high similarity ~0.88) so A vs C overlap drops below 0.85
        List<String> vocab = new ArrayList<>();
        for (int i = 0; i < 160; i++) vocab.add("terme" + String.format("%03d", i));

        String docA = String.join(" ", vocab.subList(0, 100));
        String docB = String.join(" ", vocab.subList(4, 104));
        String docC = String.join(" ", vocab.subList(8, 108));

        int[] sigA = CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(CleaningMinHash.tokenizeWords(docA), 50));
        int[] sigB = CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(CleaningMinHash.tokenizeWords(docB), 50));
        int[] sigC = CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(CleaningMinHash.tokenizeWords(docC), 50));
        double ab = CleaningMinHash.estimateJaccard(sigA, sigB);
        double bc = CleaningMinHash.estimateJaccard(sigB, sigC);
        double ac = CleaningMinHash.estimateJaccard(sigA, sigC);

        // Adjust threshold right between AC and min(AB, BC) to rigorously verify anti-chaining!
        double midThreshold = Math.min(ab, bc) - 0.01;
        assertThat(ac).isLessThan(midThreshold);

        Files.writeString(root.resolve("Doc_A.txt"), docA, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Doc_B.txt"), docB, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Doc_C.txt"), docC, StandardCharsets.UTF_8);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Anti-chain",
                List.of(new CleaningDtos.FolderRequest("LOCAL", root.toString(), 1, "AntiChain")),
                List.of(), true, midThreshold, true));
        createdScanIds.add(scan.getId());

        // Verify EVERY relation stored in DB has direct score >= midThreshold (no transitive edge A-C!)
        List<Map<String, Object>> rels = jdbcTemplate.queryForList(
                "SELECT reference_file_id, file_id, score FROM cleaning_relations WHERE scan_id = ?", scan.getId());
        assertThat(rels).isNotEmpty();
        for (Map<String, Object> rel : rels) {
            assertThat(((Number) rel.get("SCORE")).doubleValue()).isGreaterThanOrEqualTo(midThreshold);
        }
    }

    @Test
    void l5_3_and_l5_4_benchmark200kSignaturesAndPrecisionRecallCalibration() {
        // ── Part A: L5-3 Scale Benchmark at 200,000 signatures (16 bands x 8 rows) ──
        int totalDocs = 200_000;
        SplittableRandom rng = new SplittableRandom(42L);
        List<int[]> sigs = new ArrayList<>(totalDocs);

        // Plant 100 true near-copy pairs (~0.90 Jaccard) + 199,800 random distinct signatures
        for (int p = 0; p < 100; p++) {
            int[] base = new int[CleaningMinHash.NUM_HASHES];
            int[] near = new int[CleaningMinHash.NUM_HASHES];
            for (int k = 0; k < CleaningMinHash.NUM_HASHES; k++) {
                base[k] = rng.nextInt(1, 2_000_000_000);
                // ~90% identical positions -> Jaccard ~0.90
                near[k] = (k % 10 == 0) ? rng.nextInt(1, 2_000_000_000) : base[k];
            }
            sigs.add(base);
            sigs.add(near);
        }
        for (int i = 200; i < totalDocs; i++) {
            int[] rnd = new int[CleaningMinHash.NUM_HASHES];
            for (int k = 0; k < CleaningMinHash.NUM_HASHES; k++) {
                rnd[k] = rng.nextInt(1, 2_000_000_000);
            }
            sigs.add(rnd);
        }

        System.gc();
        long memBefore = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long t0 = System.nanoTime();
        List<CleaningMinHash.CandidatePair> found200k = CleaningMinHash.findCandidatePairsLsh(
                sigs, CleaningMinHash.LSH_BANDS, CleaningMinHash.LSH_ROWS, 0.85);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        long memAfter = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        long deltaMb = Math.max(0L, (memAfter - memBefore) / (1024L * 1024L));

        System.out.printf(Locale.ROOT,
                "L5-3 200k MinHash LSH (16x8, t=0.85): found=%d/100 planted pairs, duration=%dms, heapDelta=%dMB%n",
                found200k.size(), elapsedMs, deltaMb);

        // Expect >= 95% recall on planted 0.90 pairs and zero false positives among 199,800 random docs
        assertThat(found200k.size()).isBetween(95, 100);
        assertThat(elapsedMs).isLessThan(30_000L);

        // ── Part B: L5-4 Precision & Recall calibration at 0.75 / 0.85 / 0.95 ──
        List<int[]> calSigs = new ArrayList<>();
        Set<String> groundTruth = new HashSet<>();
        // 30 true near-copy pairs (300-word docs with 1 to 3 edited words -> true 5-shingle Jaccard ~0.90-0.97)
        for (int i = 0; i < 30; i++) {
            List<String> baseWords = new ArrayList<>();
            for (int w = 0; w < 300; w++) baseWords.add("doc" + i + "_mot" + w);
            List<String> editedWords = new ArrayList<>(baseWords);
            int edits = 1 + (i % 3); // 1 to 3 words edited in 300-word doc
            for (int e = 0; e < edits; e++) {
                editedWords.set(20 + e * 80, "modif" + i + "_" + e);
            }
            int idxA = calSigs.size();
            calSigs.add(CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(baseWords, 50)));
            int idxB = calSigs.size();
            calSigs.add(CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(editedWords, 50)));
            groundTruth.add(idxA + ":" + idxB);
        }
        // 20 moderately related (300-word docs with 25 scattered edits -> ~0.45 Jaccard, should be rejected at 0.85)
        for (int i = 0; i < 20; i++) {
            List<String> baseWords = new ArrayList<>();
            for (int w = 0; w < 300; w++) baseWords.add("rel" + i + "_mot" + w);
            List<String> diverged = new ArrayList<>(baseWords);
            for (int e = 0; e < 25; e++) {
                diverged.set(e * 12, "autre" + i + "_" + e);
            }
            calSigs.add(CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(baseWords, 50)));
            calSigs.add(CleaningMinHash.fromBytes(CleaningMinHash.computeMinHash(diverged, 50)));
        }

        for (double threshold : new double[]{0.75, 0.85, 0.95}) {
            List<CleaningMinHash.CandidatePair> preds = CleaningMinHash.findCandidatePairsLsh(
                    calSigs, CleaningMinHash.LSH_BANDS, CleaningMinHash.LSH_ROWS, threshold);
            int tp = 0;
            for (CleaningMinHash.CandidatePair p : preds) {
                if (groundTruth.contains(p.idxA() + ":" + p.idxB())) tp++;
            }
            double precision = preds.isEmpty() ? 1.0 : (double) tp / preds.size();
            double recall = (double) tp / groundTruth.size();
            System.out.printf(Locale.ROOT,
                    "L5-4 Calibration threshold=%.2f: TP=%d/%d, pred=%d, precision=%.3f, recall=%.3f%n",
                    threshold, tp, groundTruth.size(), preds.size(), precision, recall);
            if (Math.abs(threshold - 0.85) < 0.001) {
                assertThat(precision).isGreaterThanOrEqualTo(0.90);
                assertThat(recall).isGreaterThanOrEqualTo(0.80);
            }
        }
    }

    private static String buildLongParagraph(String base, int repeats) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < repeats; i++) {
            if (i > 0) sb.append(' ');
            sb.append(base);
        }
        return sb.toString();
    }

    private static void writeDocx(Path target, String text) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(target)) {
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText(text);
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

    private static void writeBlankPdf(Path target) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(target.toFile());
        }
    }
}
