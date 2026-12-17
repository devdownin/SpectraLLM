package fr.spectra.sources;

import fr.spectra.cleaning.CleaningProperties;
import fr.spectra.cleaning.SharePointCleaningSource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Connecteur SharePoint Online en lecture seule pour l'ingestion RAG.
 *
 * <p>Réutilise intégralement le socle Microsoft Graph / Entra ID ({@code Sites.Selected},
 * requêtes {@code GET} uniquement, gestion {@code 429/503 Retry-After}, parcours {@code delta}
 * ou sous-dossier) de {@link SharePointCleaningSource}, sans stocker aucun secret en base.</p>
 */
@Component
public class SharePointSourceConnector implements SourceConnector {

    private final SharePointCleaningSource sharePoint;

    public SharePointSourceConnector(SharePointCleaningSource sharePoint) {
        this.sharePoint = sharePoint;
    }

    @Override
    public SourceModels.Type type() {
        return SourceModels.Type.SHAREPOINT;
    }

    @Override
    public void validate(SourceModels.Config config) {
        if (!sharePoint.isEnabledAndConfigured()) {
            throw new IllegalArgumentException("SharePoint is not configured on this server");
        }
        String connectionId = trim(config.sharepointConnectionId());
        if (connectionId == null) {
            throw new IllegalArgumentException("A SharePoint connectionId is required");
        }
        CleaningProperties.SharePointConnectionConfig conn = sharePoint.findConnection(connectionId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown SharePoint connection: " + connectionId));
        if (trim(config.sharepointDriveId()) == null) {
            throw new IllegalArgumentException("A SharePoint driveId is required");
        }
        String siteUrl = trim(config.sharepointSiteUrl());
        if (siteUrl != null && !sharePoint.isSiteAllowed(conn, siteUrl)) {
            throw new IllegalArgumentException("SharePoint site is not granted in server configuration");
        }
        SourceSupport.validateFilters(config);
    }

    @Override
    public SourceModels.ConnectionTest test(SourceModels.Config config) throws Exception {
        validate(config);
        String connectionId = trim(config.sharepointConnectionId());
        String siteUrl = trim(config.sharepointSiteUrl());
        String driveId = trim(config.sharepointDriveId());

        SharePointCleaningSource.ConnectionTestResult res = sharePoint.testConnection(connectionId, siteUrl);
        if (!"OK".equals(res.status())) {
            return new SourceModels.ConnectionTest(false, res.message(), 0);
        }
        var nodes = sharePoint.listNodes(connectionId, "drive:" + driveId, null, 10);
        int sampleCount = Math.max(res.driveCount(), nodes.folders().size());
        return new SourceModels.ConnectionTest(true, res.message(), sampleCount);
    }

    @Override
    public boolean scan(SourceModels.Config config, Sink sink) throws Exception {
        validate(config);
        String connectionId = trim(config.sharepointConnectionId());
        String driveId = trim(config.sharepointDriveId());
        String folderItemId = trim(config.sharepointFolderItemId());

        int[] count = {0};
        boolean[] limitReached = {false};
        boolean[] cancelled = {false};
        Exception[] failure = {null};

        sharePoint.walkSharePointFolder(
                connectionId,
                driveId,
                folderItemId,
                null,
                config.excludePatterns(),
                () -> cancelled[0],
                null,
                walkedFile -> {
                    try {
                        sink.checkCancelled();
                    } catch (InterruptedException e) {
                        cancelled[0] = true;
                        failure[0] = e;
                        return false;
                    }
                    String relPath = walkedFile.relativePath() != null && !walkedFile.relativePath().isBlank()
                            ? walkedFile.relativePath()
                            : walkedFile.fileName();
                    if (!SourceSupport.selected(relPath, config)) {
                        return true;
                    }
                    if (count[0] >= config.maxDocuments()) {
                        limitReached[0] = true;
                        return false;
                    }
                    if (walkedFile.sizeBytes() > config.maxBytes()) {
                        failure[0] = new SourceSupport.SourceProblem(
                                "A SharePoint file exceeds the configured size limit");
                        return false;
                    }
                    try {
                        byte[] bytes;
                        try (InputStream in = sharePoint.openSharePointStream(
                                connectionId, walkedFile.driveId(), walkedFile.itemId())) {
                            bytes = in.readNBytes((int) config.maxBytes() + 1);
                        }
                        if (bytes.length > config.maxBytes()) {
                            failure[0] = new SourceSupport.SourceProblem(
                                    "A SharePoint file exceeds the configured size limit");
                            return false;
                        }
                        Map<String, String> metadata = new LinkedHashMap<>();
                        metadata.put("sharepointConnectionId", connectionId);
                        metadata.put("driveId", walkedFile.driveId());
                        metadata.put("itemId", walkedFile.itemId());
                        metadata.put("relativePath", relPath);
                        if (walkedFile.modifiedAt() != null) {
                            metadata.put("sourceModifiedAt", walkedFile.modifiedAt().toString());
                        }
                        if (walkedFile.etag() != null && !walkedFile.etag().isBlank()) {
                            metadata.put("etag", walkedFile.etag());
                        }
                        sink.accept(new Item(
                                walkedFile.externalId(),
                                walkedFile.fileName(),
                                walkedFile.webUrl(),
                                walkedFile.fileName(),
                                SourceSupport.hash(bytes),
                                bytes,
                                metadata));
                        count[0]++;
                        return true;
                    } catch (InterruptedException e) {
                        cancelled[0] = true;
                        failure[0] = e;
                        return false;
                    } catch (Exception e) {
                        failure[0] = e;
                        return false;
                    }
                });

        if (failure[0] != null) {
            throw failure[0];
        }
        return !limitReached[0];
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
