package fr.spectra.cleaning;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Recette complète du Lot 3 (SharePoint Online — L3-2 à L3-8) via {@link MockWebServer} :
 * - L3-2 : 3 messages distincts (identifiants refusés 401, site non accordé 403, site introuvable 404) ; zéro secret en base/API
 * - L3-3 : parcours delta, Retry-After sur 429, comptage remoteItem & OneNote, accès retiré en cours de route -> PARTIAL, zéro écriture Graph
 * - L3-4 : copies exactes Local <-> SharePoint par quickXorHash + confirmation SHA-256 en flux (jamais sur quickXorHash seul)
 * - L3-5 : DOCX modifié par SharePoint (docProps/ + customXml/) reconnu SAME_OFFICE_CONTENT (REVIEW, jamais REMOVE_CANDIDATE)
 * - L3-6 : dossier OneDrive synchronisé + bibliothèque SharePoint bloque REMOVE_CANDIDATE ; étiquette de rétention bloque REMOVE_CANDIDATE
 * - L3-7 & L3-8 : SharePoint désactivé ne casse pas les scans locaux ; lien Ouvrir & étiquette dans archive.xlsx ; durée & volume téléchargé mesurés.
 */
@SpringBootTest
class CleaningLot3SharePointTest {

    @TempDir
    static Path rootDir;

    private static final String TEST_SECRET = "SUPER_SECRET_NEVER_LEAK_XYZ";
    private MockWebServer mockServer;
    private final List<String> createdScanIds = new ArrayList<>();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_lot3_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.concurrency", () -> "2");
        registry.add("spectra.cleaning.sharepoint.retry-base-delay-ms", () -> "10");
    }

    @Autowired private CleaningProperties properties;
    @Autowired private SharePointCleaningSource sharePointSource;
    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningVersionService versionService;
    @Autowired private CleaningArchiveExportService archiveExportService;
    @Autowired private CleaningController controller;
    @Autowired private CleaningCorrectionService correctionService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();
        String baseUrl = mockServer.url("").toString();
        if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        CleaningProperties.SharePointProperties sp = properties.getSharepoint();
        sp.setEnabled(true);
        sp.setGraphBaseUrl(baseUrl + "/graph/v1.0");
        sp.setTokenEndpointTemplate(baseUrl + "/oauth2/{tenantId}/token");
        sp.setRetryBaseDelayMs(10L);

        CleaningProperties.SharePointConnectionConfig conn = new CleaningProperties.SharePointConnectionConfig();
        conn.setId("m365");
        conn.setLabel("SharePoint Entreprise");
        conn.setTenantId("tenant-test");
        conn.setClientId("client-test");
        conn.setSecretEnv("TEST_SP_SECRET_ENV");
        conn.setSites(List.of(
                new CleaningProperties.SharePointSiteConfig("https://contoso.sharepoint.com/sites/qualite", "Site Qualité"),
                new CleaningProperties.SharePointSiteConfig("https://contoso.sharepoint.com/sites/interdit", "Site Interdit"),
                new CleaningProperties.SharePointSiteConfig("https://contoso.sharepoint.com/sites/inconnu", "Site Inconnu")
        ));
        sp.setConnections(List.of(conn));

        sharePointSource.setEnvResolverForTests(envName -> "TEST_SP_SECRET_ENV".equals(envName) ? TEST_SECRET : null);
    }

    @AfterEach
    void tearDown() throws IOException {
        for (String id : createdScanIds) {
            try { scanService.deleteScan(id); } catch (Exception ignored) {}
        }
        createdScanIds.clear();
        sharePointSource.setEnvResolverForTests(null);
        if (mockServer != null) mockServer.shutdown();
    }

    @Test
    void l3_2_connectionTestDistinguishesCredentialsNotGrantedNotFound_andZeroSecretLeaks() {
        mockServer.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest req) {
                String path = req.getPath();
                if (path != null && path.contains("/oauth2/")) {
                    String body = req.getBody().readUtf8();
                    if (body.contains("BAD_SECRET")) {
                        return new MockResponse().setResponseCode(401).setBody("{\"error\":\"invalid_client\"}");
                    }
                    return new MockResponse().setResponseCode(200)
                            .setBody("{\"access_token\":\"tok-123\",\"expires_in\":3600}");
                }
                if (path != null && path.contains("/sites/contoso.sharepoint.com:/sites/qualite")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"id\":\"site-q-1\"}");
                }
                if (path != null && path.contains("/sites/site-q-1/drives")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"value\":[{\"id\":\"drv-1\",\"name\":\"Documents\"}]}");
                }
                if (path != null && path.contains("/sites/contoso.sharepoint.com:/sites/interdit")) {
                    return new MockResponse().setResponseCode(403).setBody("{\"error\":{\"code\":\"accessDenied\"}}");
                }
                if (path != null && path.contains("/sites/contoso.sharepoint.com:/sites/inconnu")) {
                    return new MockResponse().setResponseCode(404).setBody("{\"error\":{\"code\":\"itemNotFound\"}}");
                }
                return new MockResponse().setResponseCode(404);
            }
        });

        // 1. OK
        var ok = sharePointSource.testConnection("m365", "https://contoso.sharepoint.com/sites/qualite");
        assertThat(ok.status()).isEqualTo("OK");
        assertThat(ok.driveCount()).isEqualTo(1);

        // 2. Site non accordé (403)
        var denied = sharePointSource.testConnection("m365", "https://contoso.sharepoint.com/sites/interdit");
        assertThat(denied.status()).isEqualTo("SITE_NOT_GRANTED");
        assertThat(denied.message()).contains("Sites.Selected");

        // 3. Site introuvable (404)
        var notFound = sharePointSource.testConnection("m365", "https://contoso.sharepoint.com/sites/inconnu");
        assertThat(notFound.status()).isEqualTo("SITE_NOT_FOUND");

        // 4. Identifiants refusés (401)
        sharePointSource.setEnvResolverForTests(env -> "BAD_SECRET");
        var badCreds = sharePointSource.testConnection("m365", "https://contoso.sharepoint.com/sites/qualite");
        assertThat(badCreds.status()).isEqualTo("INVALID_CREDENTIALS");

        // Distinct messages across all 3 failure modes
        assertThat(Set.of(badCreds.message(), denied.message(), notFound.message())).hasSize(3);

        // Zero secrets exposed in /capabilities
        String capsJson = controller.capabilities().toString();
        assertThat(capsJson).doesNotContain(TEST_SECRET);
        assertThat(capsJson).doesNotContain("BAD_SECRET");
    }

    @Test
    void l3_3_4_5_6_8_crossSourceExactCopy_officeContentHash_throttle429_retention_revokedPartial_zeroGraphWrites() throws Exception {
        Path localDir = rootDir.resolve("local-sp-mix-" + UUID.randomUUID());
        Files.createDirectories(localDir);

        // 1. Exact copy across Local <-> SharePoint (confirmed by QuickXorHash + streaming SHA-256)
        byte[] exactBytes = "Contenu binaire exact partage entre serveur local et SharePoint Online.".repeat(15).getBytes(StandardCharsets.UTF_8);
        String exactQuickXor = CleaningQuickXorHash.computeBase64(exactBytes);
        Files.write(localDir.resolve("Contrat_Exact.bin"), exactBytes);

        // 2. Retention-labeled exact copy on SharePoint (MUST NEVER get REMOVE_CANDIDATE!)
        byte[] retainedBytes = "Document soumis a conservation reglementaire de dix ans.".repeat(15).getBytes(StandardCharsets.UTF_8);
        String retainedQuickXor = CleaningQuickXorHash.computeBase64(retainedBytes);
        Files.write(localDir.resolve("Contrat_Retenu.bin"), retainedBytes);

        // 3. Office DOCX: local vs SharePoint-repackaged (mutated docProps/core.xml + added customXml/item1.xml -> DIFFERENT size & SHA-256, SAME office_content_hash!)
        byte[] localDocx = buildMinimalOfficeZip("Contenu interne identique du document Word.", "2026-01-01", false);
        byte[] spDocx = buildMinimalOfficeZip("Contenu interne identique du document Word.", "2026-02-15", true);
        assertThat(localDocx.length).isNotEqualTo(spDocx.length);
        Files.write(localDir.resolve("Procedure_Qualite.docx"), localDocx);

        List<String> recordedGraphMethods = new CopyOnWriteArrayList<>();
        AtomicInteger deltaAttempts = new AtomicInteger(0);
        AtomicInteger contentInFlight = new AtomicInteger(0);
        AtomicInteger maxContentInFlight = new AtomicInteger(0);

        mockServer.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest req) {
                String path = req.getPath() != null ? req.getPath() : "";
                if (path.contains("/oauth2/")) {
                    return new MockResponse().setResponseCode(200)
                            .setBody("{\"access_token\":\"tok-sp\",\"expires_in\":3600}");
                }
                // Record EVERY Graph HTTP method to prove ZERO write requests!
                recordedGraphMethods.add(req.getMethod() + " " + path);

                // Simulate 429 Retry-After on first delta call for drv-ok (L3-3)
                if (path.contains("/drives/drv-ok/root/delta")) {
                    if (deltaAttempts.incrementAndGet() == 1) {
                        return new MockResponse().setResponseCode(429).addHeader("Retry-After", "1");
                    }
                    String json = """
                            {
                              "value": [
                                {
                                  "id": "it-exact", "name": "Contrat_Exact_SP.bin", "size": %d,
                                  "lastModifiedDateTime": "2026-02-01T10:00:00Z", "eTag": "etag-1",
                                  "webUrl": "https://contoso.sharepoint.com/sites/qualite/Documents/Contrat_Exact_SP.bin",
                                  "file": { "hashes": { "quickXorHash": "%s" } }
                                },
                                {
                                  "id": "it-retained", "name": "Contrat_Retenu_SP.bin", "size": %d,
                                  "lastModifiedDateTime": "2026-02-01T10:00:00Z", "eTag": "etag-2",
                                  "webUrl": "https://contoso.sharepoint.com/sites/qualite/Documents/Contrat_Retenu_SP.bin",
                                  "file": { "hashes": { "quickXorHash": "%s" } }
                                },
                                {
                                  "id": "it-docx", "name": "Procedure_Qualite.docx", "size": %d,
                                  "lastModifiedDateTime": "2026-02-15T10:00:00Z", "eTag": "etag-3",
                                  "webUrl": "https://contoso.sharepoint.com/sites/qualite/Documents/Procedure_Qualite.docx",
                                  "file": { "hashes": { "quickXorHash": "DIFFERENT_QXH" } }
                                },
                                {
                                  "id": "it-shortcut", "name": "Lien_Externe", "remoteItem": { "id": "ext-99" }
                                },
                                {
                                  "id": "it-onenote", "name": "Carnet_Equipe", "package": { "type": "oneNote" }
                                }
                              ],
                              "@odata.deltaLink": "https://graph.microsoft.com/v1.0/drives/drv-ok/root/delta?token=tok2"
                            }
                            """.formatted(exactBytes.length, exactQuickXor, retainedBytes.length, retainedQuickXor, spDocx.length);
                    return new MockResponse().setResponseCode(200).setBody(json);
                }

                // Simulate revoked access (403) on second SharePoint drive -> PARTIAL scan!
                if (path.contains("/drives/drv-revoked/root/delta")) {
                    return new MockResponse().setResponseCode(403).setBody("{\"error\":{\"code\":\"accessDenied\"}}");
                }

                // Content streaming downloads (un délai rend visibles les téléchargements simultanés)
                if (path.endsWith("/content")) {
                    maxContentInFlight.accumulateAndGet(contentInFlight.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        contentInFlight.decrementAndGet();
                    }
                }
                if (path.endsWith("/items/it-exact/content")) {
                    return new MockResponse().setResponseCode(200).setBody(new Buffer().write(exactBytes));
                }
                if (path.endsWith("/items/it-retained/content")) {
                    return new MockResponse().setResponseCode(200).setBody(new Buffer().write(retainedBytes));
                }
                if (path.endsWith("/items/it-docx/content")) {
                    return new MockResponse().setResponseCode(200).setBody(new Buffer().write(spDocx));
                }

                // Retention labels
                if (path.endsWith("/items/it-exact/retentionLabel")) {
                    return new MockResponse().setResponseCode(404);
                }
                if (path.endsWith("/items/it-retained/retentionLabel")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"name\":\"Conservation 10 ans\"}");
                }
                return new MockResponse().setResponseCode(404);
            }
        });

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Mix Serveur + SharePoint",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", localDir.toString(), 1, "Serveur Local"),
                        new CleaningDtos.FolderRequest("SHAREPOINT", "Documents", null, "SP Qualité", "m365", "drv-ok", null, "https://contoso.sharepoint.com/sites/qualite"),
                        new CleaningDtos.FolderRequest("SHAREPOINT", "Confidentiel", null, "SP Révoqué", "m365", "drv-revoked", null, "https://contoso.sharepoint.com/sites/qualite")
                ),
                List.of(), true, 0.85, true));
        createdScanIds.add(scan.getId());

        // L3-3: Revoked SharePoint drive -> scan ends PARTIAL (local & drv-ok still succeed!), 429 retried cleanly
        assertThat(scan.getStatus()).isEqualTo(CleaningModels.ScanStatus.PARTIAL);
        assertThat(deltaAttempts.get()).isEqualTo(2);

        // L3-3: ZERO write requests emitted to Graph!
        assertThat(recordedGraphMethods).isNotEmpty();
        assertThat(recordedGraphMethods).allMatch(m -> m.startsWith("GET "));

        CleaningDtos.ScanSummary sum = queryService.parseSummary(scan);
        assertThat(sum).isNotNull();
        // Skipped shortcuts & OneNote counted
        assertThat(sum.sharePointSkippedShortcuts()).isEqualTo(1L);
        assertThat(sum.sharePointSkippedOneNote()).isEqualTo(1L);
        assertThat(sum.sharePointBytesDownloaded()).isGreaterThan(0L);
        // Les 3 téléchargements SharePoint sont parallélisés (concurrence SharePoint par défaut : 2).
        assertThat(maxContentInFlight.get()).isEqualTo(2);

        // L3-4 & L3-6: Contrat_Exact_SP.bin is REMOVE_CANDIDATE (confirmed SHA-256), while Contrat_Retenu_SP.bin is REVIEW (RETENTION_LABEL)!
        assertThat(sum.reclaimableBytesSharePoint()).isEqualTo(exactBytes.length);
        assertThat(sum.reclaimableBytesLocal()).isEqualTo(0L);

        Map<String, Object> retainedRow = jdbcTemplate.queryForMap(
                "SELECT suggestion, reason, retention_label FROM cleaning_files WHERE scan_id = ? AND external_id = 'drv-ok:it-retained'",
                scan.getId());
        assertThat(retainedRow.get("SUGGESTION")).isEqualTo("REVIEW");
        assertThat(retainedRow.get("REASON")).isEqualTo("RETENTION_LABEL");
        assertThat(retainedRow.get("RETENTION_LABEL")).isEqualTo("Conservation 10 ans");

        // L3-6 : aucune correction ne rouvre la suppression d'une copie sous étiquette de rétention.
        String retainedSha = jdbcTemplate.queryForObject(
                "SELECT sha256 FROM cleaning_files WHERE scan_id = ? AND external_id = 'drv-ok:it-retained'",
                String.class, scan.getId());
        correctionService.patchGroup(scan.getId(), retainedSha,
                new CleaningDtos.GroupPatchRequest("RESET_TO_RULE", null));
        assertThat(jdbcTemplate.queryForMap(
                "SELECT suggestion, reason FROM cleaning_files WHERE scan_id = ? AND external_id = 'drv-ok:it-retained'",
                scan.getId())).containsEntry("SUGGESTION", "REVIEW").containsEntry("REASON", "RETENTION_LABEL");
        CleaningDtos.CorrectionResult bulkReset = correctionService.executeBulk(scan.getId(),
                new CleaningDtos.BulkActionRequest("RESET_TO_RULE", null, null, null, null)).syncResult();
        assertThat(bulkReset).isNotNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT suggestion FROM cleaning_files WHERE scan_id = ? AND external_id = 'drv-ok:it-retained'",
                String.class, scan.getId())).isEqualTo("REVIEW");

        // L3-5: Local DOCX + SharePoint-modified DOCX recognized as SAME_OFFICE_CONTENT (REVIEW, never REMOVE_CANDIDATE)
        assertThat(sum.sameOfficeContentGroups()).isEqualTo(1L);
        var officeGroups = queryService.listRelationGroups(scan.getId(), "SAME_OFFICE_CONTENT", null, null, null, null, 20);
        assertThat(officeGroups.items()).hasSize(1);

        // L3-7: Add retained SharePoint file to Archive list and verify archive.xlsx has "Ouvrir" hyperlink & retention label
        Long spRetainedId = jdbcTemplate.queryForObject(
                "SELECT id FROM cleaning_files WHERE scan_id = ? AND external_id = 'drv-ok:it-retained'",
                Long.class, scan.getId());
        versionService.addManualArchive(scan.getId(), spRetainedId);
        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        archiveExportService.writeArchiveXlsx(scan.getId(), xlsxOut);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsxOut.toByteArray()))) {
            Sheet sheet = wb.getSheet("À archiver");
            Row r1 = sheet.getRow(1);
            assertThat(r1.getCell(4).getStringCellValue()).isEqualTo("SharePoint");
            assertThat(r1.getCell(5).getStringCellValue()).isEqualTo("Ouvrir");
            assertThat(r1.getCell(5).getHyperlink().getAddress()).contains("contoso.sharepoint.com");
            assertThat(r1.getCell(12).getStringCellValue()).contains("Conservation 10 ans");
        }

        // Zero secrets in DB
        assertThat(scan.getConfigJson()).doesNotContain(TEST_SECRET);
        assertThat(scan.getSummaryJson()).doesNotContain(TEST_SECRET);

        System.out.printf(Locale.ROOT,
                "L3-8 SharePoint MockWebServer metrics: duration=%dms, spBytesDownloaded=%d, shortcutsSkipped=%d, oneNoteSkipped=%d%n",
                sum.durationMs(), sum.sharePointBytesDownloaded(), sum.sharePointSkippedShortcuts(), sum.sharePointSkippedOneNote());
    }

    @Test
    void l3_6_and_l3_7_syncedOneDriveBlocksRemovals_andDisabledSharePointDoesNotBreakLocalScans() throws Exception {
        Path syncedDir = rootDir.resolve("onedrive-synced-" + UUID.randomUUID());
        Files.createDirectories(syncedDir);
        byte[] f1 = "Fichier synchronise OneDrive numero un.".repeat(10).getBytes(StandardCharsets.UTF_8);
        byte[] f2 = "Fichier synchronise OneDrive numero deux.".repeat(10).getBytes(StandardCharsets.UTF_8);
        Files.write(syncedDir.resolve("a.bin"), f1);
        Files.write(syncedDir.resolve("b.bin"), f2);
        String q1 = CleaningQuickXorHash.computeBase64(f1);
        String q2 = CleaningQuickXorHash.computeBase64(f2);

        mockServer.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest req) {
                String path = req.getPath() != null ? req.getPath() : "";
                if (path.contains("/oauth2/")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"access_token\":\"tok-sync\",\"expires_in\":3600}");
                }
                if (path.contains("/drives/drv-sync/root/delta")) {
                    return new MockResponse().setResponseCode(200).setBody("""
                            {
                              "value": [
                                {"id":"s1","name":"a.bin","size":%d,"lastModifiedDateTime":"2026-02-01T10:00:00Z","webUrl":"https://contoso.sharepoint.com/a.bin","file":{"hashes":{"quickXorHash":"%s"}}},
                                {"id":"s2","name":"b.bin","size":%d,"lastModifiedDateTime":"2026-02-01T10:00:00Z","webUrl":"https://contoso.sharepoint.com/b.bin","file":{"hashes":{"quickXorHash":"%s"}}}
                              ]
                            }
                            """.formatted(f1.length, q1, f2.length, q2));
                }
                if (path.endsWith("/items/s1/content")) return new MockResponse().setResponseCode(200).setBody(new Buffer().write(f1));
                if (path.endsWith("/items/s2/content")) return new MockResponse().setResponseCode(200).setBody(new Buffer().write(f2));
                return new MockResponse().setResponseCode(404);
            }
        });

        CleaningScanEntity syncScan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Synced OneDrive",
                List.of(
                        new CleaningDtos.FolderRequest("LOCAL", syncedDir.toString(), 1, "OneDrive Local"),
                        new CleaningDtos.FolderRequest("SHAREPOINT", "Documents", null, "SP Library", "m365", "drv-sync", null, "https://contoso.sharepoint.com/sites/qualite")
                ),
                List.of(), false, 0.85, true));
        createdScanIds.add(syncScan.getId());

        CleaningDtos.ScanSummary syncSum = queryService.parseSummary(syncScan);
        assertThat(syncSum.duplicateMountWarnings()).anyMatch(CleaningDtos.DuplicateMountWarning::syncedSharePoint);
        // Zero REMOVE_CANDIDATE allowed between synced OneDrive folder & SharePoint library!
        assertThat(syncSum.exactCopiesRemovable()).isZero();
        assertThat(syncSum.reclaimableBytes()).isZero();

        // L3-6 : revenir à la règle ou changer la référence ne rouvre pas la suppression entre dossiers synchronisés.
        List<String> syncShas = jdbcTemplate.queryForList(
                "SELECT DISTINCT sha256 FROM cleaning_files WHERE scan_id = ? AND group_size >= 2", String.class, syncScan.getId());
        assertThat(syncShas).isNotEmpty();
        for (String sha : syncShas) {
            correctionService.patchGroup(syncScan.getId(), sha, new CleaningDtos.GroupPatchRequest("RESET_TO_RULE", null));
            Long spMember = jdbcTemplate.queryForObject("""
                    SELECT MIN(f.id) FROM cleaning_files f JOIN cleaning_scan_folders sf ON sf.id = f.folder_id
                    WHERE f.scan_id = ? AND f.sha256 = ? AND sf.source_type = 'SHAREPOINT'
                    """, Long.class, syncScan.getId(), sha);
            correctionService.patchGroup(syncScan.getId(), sha, new CleaningDtos.GroupPatchRequest("SET_REFERENCE", spMember));
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND suggestion = 'REMOVE_CANDIDATE'",
                Long.class, syncScan.getId())).isZero();

        // L3-7: Disabling SharePoint MUST NOT prevent local scans from completing normally!
        properties.getSharepoint().setEnabled(false);
        CleaningScanEntity localOnly = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "Local Only",
                List.of(new CleaningDtos.FolderRequest("LOCAL", syncedDir.toString(), 1, "Local")),
                List.of(), false, 0.85, true));
        createdScanIds.add(localOnly.getId());
        assertThat(localOnly.getStatus()).isEqualTo(CleaningModels.ScanStatus.COMPLETED);
    }

    /** Builds a valid minimal Office Open XML ZIP where SharePoint modifies docProps/ and injects customXml/. */
    private static byte[] buildMinimalOfficeZip(String bodyXmlText, String modifiedIso, boolean withSharePointCustomXml) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            writeZipEntry(zos, "[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>");
            writeZipEntry(zos, "_rels/.rels", "<Relationships/>");
            writeZipEntry(zos, "docProps/core.xml", "<coreProperties><modified>" + modifiedIso + "</modified></coreProperties>");
            if (withSharePointCustomXml) {
                writeZipEntry(zos, "customXml/item1.xml", "<SharePointProperties site=\"qualite\"/>");
            }
            writeZipEntry(zos, "word/document.xml", "<w:document><w:body><w:p><w:r><w:t>" + bodyXmlText + "</w:t></w:r></w:p></w:body></w:document>");
        }
        return out.toByteArray();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
