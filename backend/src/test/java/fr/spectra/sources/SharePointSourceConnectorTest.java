package fr.spectra.sources;

import java.io.IOException;
import fr.spectra.cleaning.CleaningProperties;
import fr.spectra.cleaning.CleaningSource;
import fr.spectra.cleaning.SharePointCleaningSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

class SharePointSourceConnectorTest {

    private SharePointCleaningSource sharePoint;
    private SharePointSourceConnector connector;
    private CleaningProperties.SharePointConnectionConfig conn;

    @BeforeEach
    void setUp() {
        sharePoint = mock(SharePointCleaningSource.class);
        connector = new SharePointSourceConnector(sharePoint);
        conn = new CleaningProperties.SharePointConnectionConfig();
        conn.setId("corp");
        when(sharePoint.isEnabledAndConfigured()).thenReturn(true);
        when(sharePoint.findConnection("corp")).thenReturn(Optional.of(conn));
        when(sharePoint.isSiteAllowed(conn, "https://contoso.sharepoint.com/sites/docs")).thenReturn(true);
    }

    private static SourceModels.Config spConfig(String connId, String siteUrl, String driveId,
                                                int maxDocs, int maxMb) {
        return new SourceModels.Config(
                null, null, null, null, null, null, null, null, null, null,
                List.of("md", "pdf"), List.of("**/archive/**"), maxDocs, 2, maxMb,
                connId, siteUrl, driveId, null);
    }

    @Test
    void validateRejectsMissingOrUnauthorizedConfiguration() {
        when(sharePoint.isEnabledAndConfigured()).thenReturn(false);
        assertThatThrownBy(() -> connector.validate(spConfig("corp", null, "drv-1", 10, 5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not configured");

        when(sharePoint.isEnabledAndConfigured()).thenReturn(true);
        assertThatThrownBy(() -> connector.validate(spConfig("unknown", null, "drv-1", 10, 5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown SharePoint connection");

        assertThatThrownBy(() -> connector.validate(spConfig("corp", null, " ", 10, 5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("driveId");

        assertThatThrownBy(() -> connector.validate(spConfig("corp", "https://evil.sharepoint.com/sites/x", "drv-1", 10, 5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not granted");
    }

    @Test
    void testConnectionPropagatesGraphStatusAndDriveSample() throws Exception {
        var cfg = spConfig("corp", "https://contoso.sharepoint.com/sites/docs", "drv-1", 10, 5);

        when(sharePoint.testConnection("corp", "https://contoso.sharepoint.com/sites/docs"))
                .thenReturn(new SharePointCleaningSource.ConnectionTestResult("SITE_NOT_GRANTED", "Denied", null, 0));
        var denied = connector.test(cfg);
        assertThat(denied.success()).isFalse();
        assertThat(denied.message()).isEqualTo("Denied");

        when(sharePoint.testConnection("corp", "https://contoso.sharepoint.com/sites/docs"))
                .thenReturn(new SharePointCleaningSource.ConnectionTestResult("OK", "Verified", "site-1", 2));
        when(sharePoint.listNodes("corp", "drive:drv-1", null, 10))
                .thenReturn(new CleaningSource.FolderListResult(
                        List.of(new CleaningSource.FolderEntry("item:drv-1:f1", "Ops", "Ops", true)),
                        false, 1));

        var ok = connector.test(cfg);
        assertThat(ok.success()).isTrue();
        assertThat(ok.sampleCount()).isEqualTo(2);
    }

    @Test
    void scanStreamsSelectedFilesAndRespectsMaxDocuments() throws Exception {
        var cfg = spConfig("corp", "https://contoso.sharepoint.com/sites/docs", "drv-1", 1, 5);
        byte[] mdBytes = "# Procedure\nCheck valve pressure.".getBytes(StandardCharsets.UTF_8);

        var skippedExt = new SharePointCleaningSource.SharePointWalkedFile(
                "notes.exe", "notes.exe", "exe", 100, Instant.now(),
                "drv-1:i0", "drv-1", "i0", null, "https://contoso.sharepoint.com/notes.exe", "e0");
        var excluded = new SharePointCleaningSource.SharePointWalkedFile(
                "docs/archive/old.md", "old.md", "md", 50, Instant.now(),
                "drv-1:i1", "drv-1", "i1", null, "https://contoso.sharepoint.com/old.md", "e1");
        var kept1 = new SharePointCleaningSource.SharePointWalkedFile(
                "ops/procedure.md", "procedure.md", "md", mdBytes.length, Instant.parse("2026-06-01T10:00:00Z"),
                "drv-1:i2", "drv-1", "i2", null, "https://contoso.sharepoint.com/procedure.md", "e2");
        var kept2 = new SharePointCleaningSource.SharePointWalkedFile(
                "ops/procedure2.md", "procedure2.md", "md", mdBytes.length, Instant.parse("2026-06-02T10:00:00Z"),
                "drv-1:i3", "drv-1", "i3", null, "https://contoso.sharepoint.com/procedure2.md", "e3");

        when(sharePoint.walkSharePointFolder(
                eq("corp"), eq("drv-1"), isNull(), isNull(), any(), any(), isNull(), any()))
                .thenAnswer(inv -> {
                    SharePointCleaningSource.SharePointWalkVisitor visitor = inv.getArgument(7);
                    for (var f : List.of(skippedExt, excluded, kept1, kept2)) {
                        if (!visitor.onFile(f)) break;
                    }
                    return new SharePointCleaningSource.SharePointWalkSummary("delta", 0, 0, false);
                });
        when(sharePoint.openSharePointStream("corp", "drv-1", "i2"))
                .thenReturn(new ByteArrayInputStream(mdBytes));

        List<SourceConnector.Item> collected = new ArrayList<>();
        boolean complete = connector.scan(cfg, new SourceConnector.Sink() {
            @Override public void accept(SourceConnector.Item item) { collected.add(item); }
            @Override public void checkCancelled() {}
        });

        // Stopped at maxDocuments=1 because kept2 exceeded the cap -> complete must be false.
        assertThat(complete).isFalse();
        assertThat(collected).hasSize(1);
        SourceConnector.Item item = collected.getFirst();
        assertThat(item.externalId()).isEqualTo("drv-1:i2");
        assertThat(item.filename()).isEqualTo("procedure.md");
        assertThat(item.revision()).isEqualTo(SourceSupport.hash(mdBytes));
        assertThat(item.metadata())
                .containsEntry("sharepointConnectionId", "corp")
                .containsEntry("driveId", "drv-1")
                .containsEntry("itemId", "i2");
    }

    @Test
    void scanRejectsOversizedSharePointFile() throws Exception {
        var cfg = spConfig("corp", null, "drv-1", 10, 1);
        var huge = new SharePointCleaningSource.SharePointWalkedFile(
                "big.pdf", "big.pdf", "pdf", 2L * 1024 * 1024, Instant.now(),
                "drv-1:big", "drv-1", "big", null, null, "e-big");

        when(sharePoint.walkSharePointFolder(
                eq("corp"), eq("drv-1"), isNull(), isNull(), any(), any(), isNull(), any()))
                .thenAnswer(inv -> {
                    SharePointCleaningSource.SharePointWalkVisitor visitor = inv.getArgument(7);
                    visitor.onFile(huge);
                    return new SharePointCleaningSource.SharePointWalkSummary("delta", 0, 0, false);
                });

        assertThatThrownBy(() -> connector.scan(cfg, new SourceConnector.Sink() {
            @Override public void accept(SourceConnector.Item item) {}
            @Override public void checkCancelled() {}
        })).isInstanceOf(SourceSupport.SourceProblem.class)
                .hasMessageContaining("size limit");
    }

    private static SharePointCleaningSource.SharePointWalkedFile file(String path, String etag) {
        return new SharePointCleaningSource.SharePointWalkedFile(path, "a.md", "md", 4, null,
                "drv-1:a", "drv-1", "a", null, null, etag);
    }

    private void walk(SharePointCleaningSource.SharePointWalkedFile... files) throws Exception {
        when(sharePoint.walkSharePointFolder(
                eq("corp"), eq("drv-1"), isNull(), isNull(), any(), any(), isNull(), any()))
                .thenAnswer(inv -> {
                    SharePointCleaningSource.SharePointWalkVisitor visitor = inv.getArgument(7);
                    for (var f : files) if (!visitor.onFile(f)) break;
                    return new SharePointCleaningSource.SharePointWalkSummary("delta", 0, 0, false);
                });
    }

    private interface Accept { void item(SourceConnector.Item item) throws Exception; }

    private static SourceConnector.Sink sink(Accept accept) {
        return new SourceConnector.Sink() {
            @Override public void accept(SourceConnector.Item item) throws Exception { accept.item(item); }
            @Override public void checkCancelled() {}
        };
    }

    @Test
    void declaresItsTypeAndRequiresAConnection() {
        assertThat(connector.type()).isEqualTo(SourceModels.Type.SHAREPOINT);
        assertThatThrownBy(() -> connector.validate(spConfig(null, null, "drv-1", 10, 5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connectionId");
    }

    @Test
    void completeScanOmitsAbsentMetadataAndFallsBackToTheFileName() throws Exception {
        walk(file(" ", " "));
        when(sharePoint.openSharePointStream("corp", "drv-1", "a"))
                .thenReturn(new ByteArrayInputStream("text".getBytes(StandardCharsets.UTF_8)));

        List<SourceConnector.Item> collected = new ArrayList<>();
        assertThat(connector.scan(spConfig("corp", null, "drv-1", 10, 5), sink(collected::add))).isTrue();

        assertThat(collected).hasSize(1);
        assertThat(collected.getFirst().metadata())
                .containsEntry("relativePath", "a.md")
                .doesNotContainKeys("etag", "sourceModifiedAt");
    }

    /** Graph annonce parfois une taille fausse : la limite vaut aussi pour les octets lus. */
    @Test
    void scanRejectsAFileLargerThanItsAnnouncedSize() throws Exception {
        walk(file("a.md", "e"));
        when(sharePoint.openSharePointStream("corp", "drv-1", "a"))
                .thenReturn(new ByteArrayInputStream(new byte[1024 * 1024 + 1]));

        assertThatThrownBy(() -> connector.scan(spConfig("corp", null, "drv-1", 10, 1), sink(i -> {})))
                .isInstanceOf(SourceSupport.SourceProblem.class)
                .hasMessageContaining("size limit");
    }

    @Test
    void scanPropagatesDownloadFailureAndCancellation() throws Exception {
        var cfg = spConfig("corp", null, "drv-1", 10, 5);
        walk(file("a.md", "e"), file("b.md", "e"));
        when(sharePoint.openSharePointStream("corp", "drv-1", "a")).thenThrow(new IOException("Graph 503"));
        assertThatThrownBy(() -> connector.scan(cfg, sink(i -> {})))
                .isInstanceOf(IOException.class).hasMessage("Graph 503");

        reset(sharePoint);
        setUp();
        walk(file("a.md", "e"), file("b.md", "e"));
        when(sharePoint.openSharePointStream("corp", "drv-1", "a"))
                .thenAnswer(inv -> new ByteArrayInputStream(new byte[] {1}));
        int[] accepted = {0};
        assertThatThrownBy(() -> connector.scan(cfg, sink(i -> {
            accepted[0]++;
            throw new InterruptedException("annulé");
        }))).isInstanceOf(InterruptedException.class);
        assertThat(accepted[0]).isEqualTo(1);

        assertThatThrownBy(() -> connector.scan(cfg, new SourceConnector.Sink() {
            @Override public void accept(SourceConnector.Item item) { accepted[0]++; }
            @Override public void checkCancelled() throws InterruptedException { throw new InterruptedException(); }
        })).isInstanceOf(InterruptedException.class);
        assertThat(accepted[0]).isEqualTo(1);
    }
}
