package fr.spectra.cleaning;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Versions natives SharePoint (§4.16.5) : pagination {@code @odata.nextLink}, volume des versions antérieures,
 * refus des liens hors hôte Graph, compteurs de synthèse, seuil d'alerte et colonnes d'export.
 */
@SpringBootTest
class CleaningSharePointNativeVersionsTest {

    @TempDir
    static Path rootDir;

    private MockWebServer mockServer;
    private final List<String> requestedPaths = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:cleaning_sp_versions_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.sources.local-roots", () -> rootDir.toAbsolutePath().toString());
        registry.add("spectra.cleaning.enabled", () -> "true");
        registry.add("spectra.cleaning.sharepoint.retry-base-delay-ms", () -> "10");
    }

    @Autowired private CleaningProperties properties;
    @Autowired private SharePointCleaningSource sharePointSource;
    @Autowired private CleaningScanService scanService;
    @Autowired private CleaningQueryService queryService;
    @Autowired private CleaningScanRepository scanRepo;
    @Autowired private CleaningExportService exportService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() throws IOException {
        mockServer = new MockWebServer();
        mockServer.start();
        String baseUrl = mockServer.url("").toString().replaceAll("/$", "");

        CleaningProperties.SharePointProperties sp = properties.getSharepoint();
        sp.setEnabled(true);
        sp.setGraphBaseUrl(baseUrl + "/graph/v1.0");
        sp.setTokenEndpointTemplate(baseUrl + "/oauth2/{tenantId}/token");
        sp.setVersionAlertThreshold(3);

        CleaningProperties.SharePointConnectionConfig conn = new CleaningProperties.SharePointConnectionConfig();
        conn.setId("m365");
        conn.setTenantId("tenant-test");
        conn.setClientId("client-test");
        conn.setSecretEnv("TEST_SP_SECRET_ENV");
        conn.setSites(List.of(new CleaningProperties.SharePointSiteConfig("https://contoso.sharepoint.com/sites/q", "Q")));
        sp.setConnections(List.of(conn));
        sharePointSource.setEnvResolverForTests(n -> "TEST_SP_SECRET_ENV".equals(n) ? "secret" : null);

        String page2 = baseUrl + "/graph/v1.0/drives/drv/items/it1/versions?page=2";
        mockServer.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest req) {
                String path = req.getPath() != null ? req.getPath() : "";
                requestedPaths.add(path);
                if (path.contains("/oauth2/")) {
                    return json("{\"access_token\":\"tok\",\"expires_in\":3600}");
                }
                if (path.contains("/items/it1/versions") && path.contains("page=2")) {
                    return json("""
                            {"value":[
                              {"id":"2.0","size":300,"lastModifiedDateTime":"2026-02-01T00:00:00Z"},
                              {"id":"1.0","size":200,"lastModifiedDateTime":"2026-01-01T00:00:00Z"}]}""");
                }
                if (path.contains("/items/it1/versions")) {
                    // Page 1 : version courante (la plus récente) = 1000 octets, puis lien vers la page 2.
                    return json("""
                            {"value":[
                              {"id":"4.0","size":1000,"lastModifiedDateTime":"2026-04-01T00:00:00Z"},
                              {"id":"3.0","size":500,"lastModifiedDateTime":"2026-03-01T00:00:00Z"}],
                             "@odata.nextLink":"%s"}""".formatted(page2));
                }
                if (path.contains("/items/it2/versions")) {
                    // Lien suivant hors hôte Graph : ne doit jamais être suivi (jeton non transmis).
                    return json("""
                            {"value":[{"id":"1.0","size":42,"lastModifiedDateTime":"2026-01-01T00:00:00Z"}],
                             "@odata.nextLink":"https://evil.example.com/steal"}""");
                }
                if (path.contains("/items/it3/versions")) {
                    return new MockResponse().setResponseCode(403);
                }
                return new MockResponse().setResponseCode(404);
            }
        });
    }

    @AfterEach
    void tearDown() throws IOException {
        sharePointSource.setEnvResolverForTests(null);
        properties.getSharepoint().setEnabled(false);
        properties.getSharepoint().setConnections(List.of());
        properties.getSharepoint().setVersionAlertThreshold(100);
        mockServer.shutdown();
    }

    private static MockResponse json(String body) {
        return new MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body);
    }

    @Test
    void fetchNativeVersions_followsPagination_andSumsOlderVersionsOnly() {
        SharePointCleaningSource.NativeVersions nv = sharePointSource.fetchNativeVersions("m365", "drv", "it1");

        assertThat(nv).isNotNull();
        assertThat(nv.count()).isEqualTo(4);
        assertThat(nv.olderVersionsBytes()).isEqualTo(500 + 300 + 200);
        assertThat(requestedPaths).anyMatch(p -> p.contains("page=2"));
        assertThat(sharePointSource.fetchNativeVersionCount("m365", "drv", "it1")).isEqualTo(4);
    }

    @Test
    void fetchNativeVersions_neverFollowsForeignNextLink_andReturnsNullOnError() {
        SharePointCleaningSource.NativeVersions nv = sharePointSource.fetchNativeVersions("m365", "drv", "it2");
        assertThat(nv).isNotNull();
        assertThat(nv.count()).isEqualTo(1);
        assertThat(nv.olderVersionsBytes()).isZero();
        assertThat(requestedPaths).noneMatch(p -> p.contains("steal"));

        assertThat(sharePointSource.fetchNativeVersions("m365", "drv", "it3")).isNull();
    }

    @Test
    void summaryCounters_alertFlag_exportColumns_andCountersPreservedOnRecompute() throws Exception {
        Path dir = Files.createDirectories(rootDir.resolve("versions"));
        Files.writeString(dir.resolve("a.txt"), "alpha ".repeat(40));
        Files.writeString(dir.resolve("b.txt"), "bravo ".repeat(40));
        Files.writeString(dir.resolve("c.txt"), "charlie ".repeat(40));

        CleaningScanEntity scan = scanService.runScanSync(new CleaningDtos.ScanRequest(
                "SP versions", List.of(new CleaningDtos.FolderRequest("LOCAL", dir.toString(), null, "V")),
                List.of(), false, null, false));
        String scanId = scan.getId();
        try {
            // Simule les valeurs lues par la phase versions sur des membres de familles SharePoint.
            jdbcTemplate.update("UPDATE cleaning_files SET native_version_count = 5, native_versions_bytes = 4000, suggestion = 'REMOVE_CANDIDATE' WHERE scan_id = ? AND relative_path = 'a.txt'", scanId);
            jdbcTemplate.update("UPDATE cleaning_files SET native_version_count = 2, native_versions_bytes = 1000 WHERE scan_id = ? AND relative_path = 'b.txt'", scanId);
            jdbcTemplate.update("UPDATE cleaning_files SET native_version_count = 1, native_versions_bytes = 0 WHERE scan_id = ? AND relative_path = 'c.txt'", scanId);

            assertThat(scanService.computeNativeVersionStats(scanId)).containsExactly(2L, 5000L, 1L);

            var files = queryService.listFiles(scanId, null, null, null, null, null, null, 50).items();
            var a = files.stream().filter(f -> f.relativePath().equals("a.txt")).findFirst().orElseThrow();
            var b = files.stream().filter(f -> f.relativePath().equals("b.txt")).findFirst().orElseThrow();
            assertThat(a.nativeVersionsBytes()).isEqualTo(4000L);
            assertThat(a.nativeVersionAlert()).isTrue();
            assertThat(b.nativeVersionAlert()).isFalse();

            ByteArrayOutputStream csv = new ByteArrayOutputStream();
            exportService.streamExport(scanId, "csv", "removable", ";", csv);
            String text = csv.toString(StandardCharsets.UTF_8);
            assertThat(text).contains("Versions SharePoint;Volume anciennes versions SharePoint (octets);Alerte versions");
            assertThat(text).contains(";5;4000;TROP_DE_VERSIONS");

            // Les recalculs partiels conservent les compteurs P2 et SharePoint (pas de remise à zéro).
            CleaningDtos.ScanSummary base = new CleaningDtos.ScanSummary(
                    1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    Map.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false, 1, "v",
                    7, 8, 9, 2, 5000, 1);
            CleaningDtos.ScanSummary r = base.withRemovable(3, 30).withArchive(4, 5, 50);
            assertThat(r.exactCopiesRemovable()).isEqualTo(3);
            assertThat(r.archiveBytes()).isEqualTo(50);
            assertThat(new long[]{r.decisionsCarriedOver(), r.decisionsNeedingReview(), r.validatedFiles()})
                    .containsExactly(7, 8, 9);
            assertThat(new long[]{r.sharePointVersionedFiles(), r.sharePointOldVersionsBytes(), r.sharePointVersionAlerts()})
                    .containsExactly(2, 5000, 1);
        } finally {
            scanService.deleteScan(scanId);
        }
    }
}
