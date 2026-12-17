package fr.spectra.cleaning;

import fr.spectra.dto.ServiceStatus;
import fr.spectra.service.LlmChatClient;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Tests d'intégration P2 (§6 — revue humaine) :
 * 1. Table cleaning_decisions, reprise d'un scan à l'autre (y compris sur un autre groupe de dossiers),
 *    invalidation si le fichier a changé (NEEDS_REVIEW), et proposition en tête d'une nouvelle version
 *    dans une famille confirmée sans remplacer CURRENT sans confirmation.
 * 2. Comparaison de texte à la demande (non stockée en base) et export du plan validé distinct du plan proposé.
 * 3. Aide facultative du modèle (LLM) sur cas ambigus uniquement : rejet sur famille ESTABLISHED,
 *    validation stricte du schéma + citations vérifiées dans le texte source, rejet si citation absente,
 *    cache par (empreintes, modèle, promptVersion), aucun changement de statut en base.
 */
@SpringBootTest
class CleaningP2HumanReviewTest {

    @TempDir
    static Path rootDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.llm-assist.enabled", () -> "true");
        registry.add("spectra.cleaning.min-words", () -> "20");
        registry.add("spectra.cleaning.similarity-threshold", () -> "0.70");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.roots[0].path", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.roots[0].label", () -> "Racine P2");
        registry.add("spectra.cleaning.roots[0].display-path", () -> "\\\\serveur\\p2");
    }

    @MockitoBean
    private LlmChatClient llmChatClient;

    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningCorrectionService correctionService;
    @Autowired private CleaningVersionService versionService;
    @Autowired private CleaningDecisionService decisionService;
    @Autowired private CleaningDecisionRepository decisionRepo;
    @Autowired private CleaningDiffService diffService;
    @Autowired private CleaningExportService exportService;
    @Autowired private CleaningLlmAssistService llmAssistService;
    @Autowired private CleaningController controller;
    @Autowired private CleaningQueryService queryService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private final List<String> scansToClean = new ArrayList<>();

    @BeforeEach
    void setupLlmMock() {
        decisionRepo.deleteAll();
        reset(llmChatClient);
        when(llmChatClient.checkHealth()).thenReturn(new ServiceStatus("llama-cpp", "http://localhost:8081", true, "test", 1L, Map.of()));
        when(llmChatClient.getActiveModel()).thenReturn("qwen2.5-7b-test");
    }

    @AfterEach
    void cleanup() {
        for (String id : scansToClean) {
            try { scanService.deleteScan(id); } catch (Exception ignored) {}
        }
        scansToClean.clear();
        decisionRepo.deleteAll();
    }

    private static String procedureText(String versionTag, String extraParagraph) {
        return """
                Procedure interne exploitation autoroutiere SpectraLLM
                Objet : gestion des interventions terrain et consignes de securite reseau.
                Version documentaire : %s
                Article premier : toute intervention sur chaussee requiert un balisage conforme
                au manuel de signalisation temporaire et une validation du poste de commande central.
                Article deux : les equipes verifient la disponibilite des vehicules d intervention
                ainsi que les moyens radio avant chaque prise de poste matinale ou nocturne.
                Article trois : chaque incident significatif est consigne dans la main courante
                numerique avec horodatage precis, localisation kilometrique et mesures appliquees.
                %s
                """.formatted(versionTag, extraParagraph);
    }

    @Test
    void decisionsCarryOverAcrossDifferentFolderGroupsModifiedNeedsReviewAndNewVersionProposed() throws Exception {
        Path dirA = Files.createDirectories(rootDir.resolve("p2-carry-a-" + UUID.randomUUID()));
        Path dirB = Files.createDirectories(rootDir.resolve("p2-carry-b-" + UUID.randomUUID()));
        Path dirC = Files.createDirectories(rootDir.resolve("p2-carry-c-" + UUID.randomUUID()));

        // Exact duplicates in A and B
        byte[] dupBytes = "Contenu identique du contrat de maintenance annuelle SpectraLLM 2026.".getBytes(StandardCharsets.UTF_8);
        Path dupA = Files.write(dirA.resolve("contrat.txt"), dupBytes);
        Path dupB = Files.write(dirB.resolve("contrat_copie.txt"), dupBytes);

        // Version family v1 & v2 in dirA
        Files.writeString(dirA.resolve("procedure_securite_v1.txt"),
                procedureText("v1.0", "Annexe initiale v1 sans revision complementaire."), StandardCharsets.UTF_8);
        Files.writeString(dirA.resolve("procedure_securite_v2.txt"),
                procedureText("v2.0", "Annexe revisee v2 ajoutant le controle des bornes d appel d urgence."), StandardCharsets.UTF_8);

        // Scan 1 on A + B
        CleaningScanEntity scan1 = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "P2 Scan 1",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), null, "Dossier A"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "Dossier B")),
                null, true, 0.70, false));
        scansToClean.add(scan1.getId());
        assertThat(scan1.getStatus()).isEqualTo(CleaningModels.ScanStatus.COMPLETED);

        // User chooses KEEP_ALL on the exact duplicate group -> persists IGNORE_GROUP in cleaning_decisions
        CleaningDtos.CursorPage<CleaningDtos.ExactGroupItem> exactGroups1 =
                queryService.listExactGroups(scan1.getId(), null, null, "reclaimable", null, null, 20);
        assertThat(exactGroups1.items()).hasSize(1);
        String dupSha = exactGroups1.items().get(0).sha256();
        // La recherche porte sur tous les membres : le nom de la copie retrouve le groupe.
        assertThat(exactGroups1.items().get(0).referenceFile().relativePath()).doesNotContain("copie");
        assertThat(queryService.listExactGroups(scan1.getId(), null, null, "reclaimable", "contrat_copie", null, 20).items())
                .extracting(CleaningDtos.ExactGroupItem::sha256).containsExactly(dupSha);
        correctionService.patchGroup(scan1.getId(), dupSha, new CleaningDtos.GroupPatchRequest("KEEP_ALL", null), "alice");

        // User confirms the v1/v2 version family -> persists VERSION_OF + KEEP
        CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> families1 =
                versionService.listFamilies(scan1.getId(), null, null, null, null, null, 20);
        assertThat(families1.items()).hasSize(1);
        CleaningDtos.VersionFamilyDto fam1 = families1.items().get(0);
        versionService.patchFamily(scan1.getId(), fam1.id(),
                new CleaningDtos.FamilyPatchRequest("CONFIRM", null, null, null), "alice");

        assertThat(decisionRepo.count()).isGreaterThanOrEqualTo(4);

        // Scan 2 on a DIFFERENT folder group (A + B + C) with unchanged files -> decisions MUST carry over!
        Files.writeString(dirC.resolve("note_autre.txt"), "Note indépendante dans le dossier C.", StandardCharsets.UTF_8);
        CleaningScanEntity scan2 = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "P2 Scan 2 (autre groupe)",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), null, "Dossier A"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "Dossier B"),
                        new CleaningDtos.FolderRequest("LOCAL", dirC.toString(), null, "Dossier C")),
                null, true, 0.70, false));
        scansToClean.add(scan2.getId());

        CleaningDtos.ScanSummary sum2 = queryService.parseSummary(scan2);
        assertThat(sum2.decisionsCarriedOver()).isGreaterThanOrEqualTo(4L);
        assertThat(sum2.decisionsNeedingReview()).isZero();
        // IGNORE_GROUP carried over => 0 reclaimable bytes!
        assertThat(sum2.reclaimableBytes()).isZero();
        // Confirmed family carried over => still CONFIRMED and v1 in archive!
        CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> families2 =
                versionService.listFamilies(scan2.getId(), null, null, null, null, null, 20);
        assertThat(families2.items()).hasSize(1);
        assertThat(families2.items().get(0).userStatus()).isEqualTo("CONFIRMED");
        assertThat(sum2.archiveCount()).isEqualTo(1L);

        // Modify dupA (same real_path, different sha256) AND add a NEW version v3 to the confirmed family!
        Files.writeString(dupA, "Contenu modifie apres la decision precedente — doit passer en NEEDS_REVIEW.", StandardCharsets.UTF_8);
        Files.writeString(dirA.resolve("procedure_securite_v3.txt"),
                procedureText("v3.0", "Annexe v3 ajoutant le suivi satellite et la verification automatisee."), StandardCharsets.UTF_8);

        CleaningScanEntity scan3 = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "P2 Scan 3 (modifie + v3)",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), null, "Dossier A"),
                        new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "Dossier B")),
                null, true, 0.70, true));
        scansToClean.add(scan3.getId());

        CleaningDtos.ScanSummary sum3 = queryService.parseSummary(scan3);
        // Modified dupA + new proposed v3 trigger NEEDS_REVIEW
        assertThat(sum3.decisionsNeedingReview()).isGreaterThanOrEqualTo(1L);
        String dupAStatus = jdbcTemplate.queryForObject(
                "SELECT decision_status FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'contrat.txt'",
                String.class, scan3.getId());
        assertThat(dupAStatus).isEqualTo("NEEDS_REVIEW");

        // Confirmed family with new v3: v3 MUST be proposed at head without replacing v2 as CURRENT until confirmed!
        CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> families3 =
                versionService.listFamilies(scan3.getId(), null, null, null, null, null, 20);
        assertThat(families3.items()).hasSize(1);
        CleaningDtos.VersionFamilyDto fam3 = families3.items().get(0);
        assertThat(fam3.userStatus()).isEqualTo("PENDING");
        assertThat(fam3.proposedNewCurrentFileId()).isNotNull();
        CleaningDtos.VersionMemberDto currentMember = fam3.members().stream()
                .filter(m -> "CURRENT".equals(m.role())).findFirst().orElseThrow();
        assertThat(currentMember.file().relativePath()).contains("v2");
        CleaningDtos.VersionMemberDto proposedMember = fam3.members().stream()
                .filter(m -> Objects.equals(m.file().id(), fam3.proposedNewCurrentFileId())).findFirst().orElseThrow();
        assertThat(proposedMember.file().relativePath()).contains("v3");
    }

    private long decisionsFor(String sha) {
        return decisionRepo.findAll().stream().filter(d -> sha.equals(d.getSha256())).count();
    }

    @Test
    void correctionsPersistDecisionsInBulk_undoRestoresThem_andCarriedOverGroupsStayVisible() throws Exception {
        Path dirA = Files.createDirectories(rootDir.resolve("p2-undo-a-" + UUID.randomUUID()));
        Path dirB = Files.createDirectories(rootDir.resolve("p2-undo-b-" + UUID.randomUUID()));
        byte[] contrat = "Contrat cadre de maintenance des equipements de peage, edition 2026.".getBytes(StandardCharsets.UTF_8);
        byte[] facture = "Facture recapitulative des interventions de viabilite hivernale, lot nord.".getBytes(StandardCharsets.UTF_8);
        Files.write(dirA.resolve("contrat.txt"), contrat);
        Files.write(dirB.resolve("contrat.txt"), contrat);
        Files.write(dirA.resolve("facture.txt"), facture);
        Files.write(dirB.resolve("facture.txt"), facture);
        List<CleaningDtos.FolderRequest> folders = List.of(
                new CleaningDtos.FolderRequest("LOCAL", dirA.toString(), null, "Dossier A"),
                new CleaningDtos.FolderRequest("LOCAL", dirB.toString(), null, "Dossier B"));

        CleaningScanEntity scan1 = scanService.runScanSync(new CleaningDtos.ScanRequest("Undo 1", folders, null, true, 0.70, false));
        scansToClean.add(scan1.getId());
        String contratSha = jdbcTemplate.queryForObject(
                "SELECT MIN(sha256) FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'contrat.txt'", String.class, scan1.getId());
        String factureSha = jdbcTemplate.queryForObject(
                "SELECT MIN(sha256) FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'facture.txt'", String.class, scan1.getId());
        correctionService.patchGroup(scan1.getId(), contratSha, new CleaningDtos.GroupPatchRequest("KEEP_ALL", null), "alice");
        assertThat(decisionsFor(contratSha)).isEqualTo(2L);

        // Un groupe ignoré repris à l'analyse suivante reste listé (et donc modifiable).
        CleaningScanEntity scan2 = scanService.runScanSync(new CleaningDtos.ScanRequest("Undo 2", folders, null, true, 0.70, false));
        scansToClean.add(scan2.getId());
        assertThat(queryService.listExactGroups(scan2.getId(), null, null, "reclaimable", null, null, 20).items())
                .extracting(CleaningDtos.ExactGroupItem::sha256)
                .contains(contratSha, factureSha);
        long carried = queryService.parseSummary(scan2).decisionsCarriedOver();
        assertThat(carried).isGreaterThanOrEqualTo(2L);

        // Annuler une correction annule aussi la décision enregistrée.
        CleaningDtos.CorrectionResult single = correctionService.patchGroup(
                scan2.getId(), factureSha, new CleaningDtos.GroupPatchRequest("KEEP_ALL", null), "alice");
        assertThat(decisionsFor(factureSha)).isEqualTo(2L);
        correctionService.undo(scan2.getId(), single.undoToken());
        assertThat(decisionsFor(factureSha)).isZero();

        // Une action en masse enregistre ses décisions comme une action sur un seul groupe, et s'annule de même.
        CleaningDtos.CorrectionResult bulk = correctionService.executeBulk(scan2.getId(), new CleaningDtos.BulkActionRequest(
                "KEEP_ALL", null, new CleaningDtos.BulkCriteria(null, null, null, List.of(factureSha)), null, null)).syncResult();
        assertThat(decisionsFor(factureSha)).isEqualTo(2L);
        assertThat(decisionRepo.findAll()).filteredOn(d -> factureSha.equals(d.getSha256()))
                .allMatch(d -> d.getDecision() == CleaningModels.HumanDecision.IGNORE_GROUP);
        correctionService.undo(scan2.getId(), bulk.undoToken());
        assertThat(decisionsFor(factureSha)).isZero();
        assertThat(decisionsFor(contratSha)).isEqualTo(2L);

        // Les corrections conservent les compteurs de reprise du résumé.
        CleaningScanEntity reloaded = scanService.getScan(scan2.getId()).orElseThrow();
        assertThat(queryService.parseSummary(reloaded).decisionsCarriedOver()).isEqualTo(carried);
    }

    @Test
    void onDemandTextDiffAndValidatedPlanExport() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("p2-diff-export-" + UUID.randomUUID()));
        String uniqueToken = "PHRASE_UNIQUE_NON_STOCKEE_EN_BASE_987654";
        Files.writeString(dir.resolve("doc_a.txt"),
                procedureText("v1", "Ligne specifique gauche " + uniqueToken + " montant 1200 EUR."), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("doc_b.txt"),
                procedureText("v1", "Ligne specifique droite modifiee montant 1850 EUR."), StandardCharsets.UTF_8);
        // Also an exact pair so we can validate one group and export scope=validated
        byte[] shared = "Document identique a valider pour export du plan valide.".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("identique_1.txt"), shared);
        Files.write(dir.resolve("identique_2.txt"), shared);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "P2 Diff & Export",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), null, "Dossier Diff")),
                null, true, 0.70, false));
        scansToClean.add(scan.getId());

        Long idA = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'doc_a.txt'", Long.class, scan.getId());
        Long idB = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'doc_b.txt'", Long.class, scan.getId());

        // 1. On-demand text comparison
        CleaningDtos.TextCompareResponse diff = diffService.compareFiles(scan.getId(), idA, idB);
        assertThat(diff.equalLines()).isGreaterThanOrEqualTo(4);
        assertThat(diff.changedBlocks() + diff.addedBlocks() + diff.removedBlocks()).isGreaterThanOrEqualTo(1);
        assertThat(diff.ephemeralNotice()).contains("non stocké");
        assertThat(diff.hunks().stream().flatMap(h -> h.leftLines().stream()).anyMatch(l -> l.contains(uniqueToken))).isTrue();

        // Verify ZERO raw document text persisted in cleaning_files or cleaning_decisions
        Integer leakedInFiles = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND (reason LIKE ? OR version_signals_json LIKE ?)",
                Integer.class, scan.getId(), "%" + uniqueToken + "%", "%" + uniqueToken + "%");
        assertThat(leakedInFiles).isZero();

        // 2. Validate exact group -> export validated plan vs proposed plan
        CleaningDtos.CursorPage<CleaningDtos.ExactGroupItem> groups =
                queryService.listExactGroups(scan.getId(), null, null, "reclaimable", null, null, 10);
        String sha = groups.items().get(0).sha256();
        Long refId = groups.items().get(0).referenceFile().id();
        correctionService.patchGroup(scan.getId(), sha, new CleaningDtos.GroupPatchRequest("SET_REFERENCE", refId), "bob");

        assertThat(exportService.buildFileName(scan, "xlsx", "validated")).startsWith("plan-valide-");
        assertThat(exportService.buildFileName(scan, "xlsx", "all")).startsWith("plan-nettoyage-all-");

        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        exportService.streamExport(scan.getId(), "xlsx", "validated", ";", xlsxOut);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsxOut.toByteArray()))) {
            // Only the 2 validated files from the exact group (not doc_a/doc_b which were not validated)
            assertThat(wb.getSheet("Plan de nettoyage").getLastRowNum()).isEqualTo(2);
            assertThat(wb.getSheet("Plan de nettoyage").getRow(1).getCell(19).getStringCellValue()).isEqualTo("VALIDATED");
            assertThat(wb.getSheet("Plan de nettoyage").getRow(1).getCell(20).getStringCellValue()).isEqualTo("bob");
            // Summary sheet distinguishes validated plan and includes indicative actor notice
            assertThat(wb.getSheet("Résumé").getRow(0).getCell(1).getStringCellValue()).contains("Plan validé");
        }

        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        exportService.streamExport(scan.getId(), "json", "validated", ";", jsonOut);
        String json = jsonOut.toString(StandardCharsets.UTF_8);
        assertThat(json).contains("\"planType\":\"VALIDATED\"");
        assertThat(json).contains("indicatif");
    }

    @Test
    void llmAssistStrictValidationCitationRejectionAndCache() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("p2-llm-" + UUID.randomUUID()));

        // Pair 1: ESTABLISHED version family -> LLM assist MUST be rejected with 400!
        Files.writeString(dir.resolve("manuel_v1.txt"),
                procedureText("v1.0", "Chapitre initial du manuel technique."), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("manuel_v2.txt"),
                procedureText("v2.0", "Chapitre revise du manuel technique avec nouvelles procedures."), StandardCharsets.UTF_8);

        // Pair 2: Ambiguous NEAR_COPY (same base text, different annex/values, unrelated filenames)
        Files.writeString(dir.resolve("alpha_note.txt"),
                procedureText("mars", "Clause tarifaire alpha : forfait annuel 4500 EUR TTC."), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("beta_memo.txt"),
                procedureText("avril", "Clause tarifaire beta : forfait annuel 6200 EUR TTC."), StandardCharsets.UTF_8);

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "P2 LLM Assist",
                List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), null, "Dossier LLM")),
                null, true, 0.70, false));
        scansToClean.add(scan.getId());

        // 1. Reject ESTABLISHED family with 400
        CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> families =
                versionService.listFamilies(scan.getId(), "ESTABLISHED", null, null, null, null, 10);
        assertThat(families.items()).isNotEmpty();
        CleaningDtos.VersionFamilyDto established = families.items().get(0);
        ResponseEntity<?> rejectedEstablished = controller.llmAssistPair(scan.getId(),
                new CleaningDtos.LlmAssistRequest(
                        established.members().get(0).file().id(),
                        established.members().get(1).file().id(),
                        established.id()));
        assertThat(rejectedEstablished.getStatusCode().value()).isEqualTo(400);
        verify(llmChatClient, never()).decideJson(anyString(), anyString());

        // 2. Locate ambiguous NEAR_COPY pair (alpha_note / beta_memo)
        Long alphaId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'alpha_note.txt'", Long.class, scan.getId());
        Long betaId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND file_name_lower = 'beta_memo.txt'", Long.class, scan.getId());

        // 2a. Hallucinated citation (quote NOT present in source text) -> MUST be rejected & not cached!
        when(llmChatClient.decideJson(anyString(), anyString())).thenReturn("""
                {
                  "verdict": "DOCUMENTS_DISTINCTS",
                  "suggestedOrder": "UNKNOWN",
                  "explanation": "Les montants different entre les deux documents.",
                  "citations": [{"side": "LEFT", "quote": "citation completement inventee absente du fichier"}]
                }
                """);
        CleaningDtos.LlmAssistResponse badCitation = llmAssistService.assistPair(
                scan.getId(), new CleaningDtos.LlmAssistRequest(alphaId, betaId, null));
        assertThat(badCitation.rejected()).isTrue();
        assertThat(badCitation.rejectionReason()).isEqualTo("CITATION_NOT_FOUND");
        assertThat(badCitation.verdict()).isEqualTo("INDETERMINE");

        // 2b. Invalid schema (unknown verdict) -> MUST be rejected!
        when(llmChatClient.decideJson(anyString(), anyString())).thenReturn("""
                {"verdict": "DELETE_NOW", "suggestedOrder": "UNKNOWN", "explanation": "oops", "citations": []}
                """);
        CleaningDtos.LlmAssistResponse badSchema = llmAssistService.assistPair(
                scan.getId(), new CleaningDtos.LlmAssistRequest(alphaId, betaId, null));
        assertThat(badSchema.rejected()).isTrue();
        assertThat(badSchema.rejectionReason()).isEqualTo("INVALID_SCHEMA");

        // 2c. Valid grounded response -> accepted as "Suggestion du modèle", cached on 2nd call, zero DB mutation!
        reset(llmChatClient);
        when(llmChatClient.checkHealth()).thenReturn(new ServiceStatus("llama-cpp", "http://localhost:8081", true, "test", 1L, Map.of()));
        when(llmChatClient.getActiveModel()).thenReturn("qwen2.5-7b-test");
        when(llmChatClient.decideJson(anyString(), anyString())).thenReturn("""
                {
                  "verdict": "DOCUMENTS_DISTINCTS",
                  "suggestedOrder": "UNKNOWN",
                  "explanation": "Les deux notes portent sur des forfaits tarifaires distincts.",
                  "citations": [
                    {"side": "LEFT", "quote": "forfait annuel 4500 EUR TTC"},
                    {"side": "RIGHT", "quote": "forfait annuel 6200 EUR TTC"}
                  ]
                }
                """);

        CleaningDtos.LlmAssistResponse first = llmAssistService.assistPair(
                scan.getId(), new CleaningDtos.LlmAssistRequest(alphaId, betaId, null));
        assertThat(first.rejected()).isFalse();
        assertThat(first.advisoryOnly()).isTrue();
        assertThat(first.label()).isEqualTo("Suggestion du modèle");
        assertThat(first.verdict()).isEqualTo("DOCUMENTS_DISTINCTS");
        assertThat(first.fromCache()).isFalse();
        assertThat(first.citations()).hasSize(2);

        // Second call MUST hit cache (LLM mock invoked only ONCE!)
        CleaningDtos.LlmAssistResponse second = llmAssistService.assistPair(
                scan.getId(), new CleaningDtos.LlmAssistRequest(alphaId, betaId, null));
        assertThat(second.fromCache()).isTrue();
        assertThat(second.verdict()).isEqualTo("DOCUMENTS_DISTINCTS");
        verify(llmChatClient, times(1)).decideJson(anyString(), anyString());

        // Verify zero mutation of decisions or file suggestions
        assertThat(decisionRepo.count()).isZero();
    }
}
