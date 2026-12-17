package fr.spectra.cleaning;

import fr.spectra.model.ExtractedDocument;
import fr.spectra.service.extraction.DocumentExtractor;
import fr.spectra.service.extraction.DocumentExtractorFactory;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * P2 (§6) — Comparaison du texte de deux fichiers, extrait à la demande et jamais stocké.
 *
 * <p>Garantie stricte : aucun texte extrait n'est écrit en base de données, sur disque ni dans les journaux.</p>
 */
@Service
public class CleaningDiffService {

    private static final Logger log = LoggerFactory.getLogger(CleaningDiffService.class);

    public static final String EPHEMERAL_NOTICE =
            "Texte extrait à la demande pour comparaison et non stocké par SpectraLLM.";
    private static final int MAX_LINES_PER_SIDE = 1_500;
    private static final int MAX_HUNKS = 200;
    private static final int CONTEXT_LINES = 2;

    record ExtractedPair(
            CleaningFileEntity leftEntity,
            CleaningFileEntity rightEntity,
            CleaningScanFolderEntity leftFolder,
            CleaningScanFolderEntity rightFolder,
            List<String> leftLines,
            List<String> rightLines,
            String leftFullText,
            String rightFullText,
            boolean leftChangedSinceScan,
            boolean rightChangedSinceScan,
            boolean truncated
    ) {}

    private final CleaningProperties properties;
    private final CleaningFileRepository fileRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final CleaningQueryService queryService;
    private final LocalCleaningSource localSource;
    private final SharePointCleaningSource sharePointSource;
    private final DocumentExtractorFactory extractorFactory;
    private final ExecutorService extractExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "cleaning-diff");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        extractExecutor.shutdownNow();
    }

    public CleaningDiffService(CleaningProperties properties,
                               CleaningFileRepository fileRepo,
                               CleaningScanFolderRepository folderRepo,
                               CleaningQueryService queryService,
                               LocalCleaningSource localSource,
                               SharePointCleaningSource sharePointSource,
                               DocumentExtractorFactory extractorFactory) {
        this.properties = properties;
        this.fileRepo = fileRepo;
        this.folderRepo = folderRepo;
        this.queryService = queryService;
        this.localSource = localSource;
        this.sharePointSource = sharePointSource;
        this.extractorFactory = extractorFactory;
    }

    public CleaningDtos.TextCompareResponse compareFiles(String scanId, long leftFileId, long rightFileId) {
        ExtractedPair pair = extractPairOnDemand(scanId, leftFileId, rightFileId);
        List<CleaningDtos.DiffHunk> rawHunks = computeLineDiff(pair.leftLines(), pair.rightLines());

        int addedBlocks = 0;
        int removedBlocks = 0;
        int changedBlocks = 0;
        int equalLines = 0;
        List<CleaningDtos.DiffHunk> compactHunks = new ArrayList<>();
        boolean hunksTruncated = pair.truncated();

        for (CleaningDtos.DiffHunk h : rawHunks) {
            switch (h.type()) {
                case "EQUAL" -> equalLines += h.leftLines().size();
                case "INSERT" -> addedBlocks++;
                case "DELETE" -> removedBlocks++;
                case "REPLACE" -> changedBlocks++;
                default -> {}
            }
            if (compactHunks.size() >= MAX_HUNKS) {
                hunksTruncated = true;
                continue;
            }
            if ("EQUAL".equals(h.type()) && h.leftLines().size() > CONTEXT_LINES * 2 + 1) {
                List<String> head = h.leftLines().subList(0, CONTEXT_LINES);
                List<String> tail = h.leftLines().subList(h.leftLines().size() - CONTEXT_LINES, h.leftLines().size());
                int omitted = h.leftLines().size() - CONTEXT_LINES * 2;
                List<String> summary = new ArrayList<>(head);
                summary.add("… (" + omitted + " lignes identiques masquées) …");
                summary.addAll(tail);
                compactHunks.add(new CleaningDtos.DiffHunk("EQUAL", h.leftStartLine(), h.rightStartLine(), summary, summary));
            } else {
                compactHunks.add(h);
            }
        }

        int totalLines = Math.max(1, pair.leftLines().size() + pair.rightLines().size());
        double similarity = Math.min(1.0, (2.0 * equalLines) / totalLines);

        Map<Long, CleaningScanFolderEntity> folderById = new HashMap<>();
        if (pair.leftFolder() != null) folderById.put(pair.leftFolder().getId(), pair.leftFolder());
        if (pair.rightFolder() != null) folderById.put(pair.rightFolder().getId(), pair.rightFolder());

        return new CleaningDtos.TextCompareResponse(
                toFileItem(pair.leftEntity(), folderById),
                toFileItem(pair.rightEntity(), folderById),
                pair.leftChangedSinceScan(),
                pair.rightChangedSinceScan(),
                compactHunks,
                addedBlocks,
                removedBlocks,
                changedBlocks,
                equalLines,
                Math.round(similarity * 1000.0) / 1000.0,
                hunksTruncated,
                EPHEMERAL_NOTICE
        );
    }

    /** Package-private on-demand extraction reused by CleaningLlmAssistService (zero persistence). */
    ExtractedPair extractPairOnDemand(String scanId, long leftFileId, long rightFileId) {
        if (leftFileId == rightFileId) {
            throw new IllegalArgumentException("Sélectionnez deux fichiers distincts à comparer.");
        }
        CleaningFileEntity left = fileRepo.findById(leftFileId)
                .filter(f -> scanId.equals(f.getScanId()))
                .orElseThrow(() -> new NoSuchElementException("Fichier gauche introuvable : " + leftFileId));
        CleaningFileEntity right = fileRepo.findById(rightFileId)
                .filter(f -> scanId.equals(f.getScanId()))
                .orElseThrow(() -> new NoSuchElementException("Fichier droit introuvable : " + rightFileId));

        CleaningScanFolderEntity leftFolder = folderRepo.findById(left.getFolderId()).orElse(null);
        CleaningScanFolderEntity rightFolder = folderRepo.findById(right.getFolderId()).orElse(null);

        SingleExtraction leftExt = extractSingleOnDemand(left, leftFolder);
        SingleExtraction rightExt = extractSingleOnDemand(right, rightFolder);

        return new ExtractedPair(
                left, right, leftFolder, rightFolder,
                leftExt.lines(), rightExt.lines(),
                leftExt.rawText(), rightExt.rawText(),
                leftExt.changedSinceScan(), rightExt.changedSinceScan(),
                leftExt.truncated() || rightExt.truncated()
        );
    }

    private record SingleExtraction(List<String> lines, String rawText, boolean changedSinceScan, boolean truncated) {}

    private SingleExtraction extractSingleOnDemand(CleaningFileEntity file, CleaningScanFolderEntity folder) {
        long maxBytes = properties.getMaxExtractionSizeMb() * 1024L * 1024L;
        if (file.getSizeBytes() > maxBytes) {
            throw new IllegalArgumentException("Fichier trop volumineux pour la comparaison de texte (limite : "
                    + properties.getMaxExtractionSizeMb() + " Mo).");
        }
        boolean isSharePoint = folder != null && folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT;
        boolean changedSinceScan = false;
        if (!isSharePoint) {
            if (file.getRealPath() == null || file.getRealPath().isBlank()) {
                throw new IllegalArgumentException("Chemin réel indisponible pour ce fichier.");
            }
            Path p = Path.of(file.getRealPath());
            // Re-verify path is still inside authorized local roots
            localSource.resolveDisplayPath(file.getRealPath());
            if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
                throw new IllegalStateException("Le fichier n'est plus accessible en lecture à son emplacement d'analyse.");
            }
            try {
                long curSize = Files.size(p);
                Instant curMod = Files.getLastModifiedTime(p).toInstant();
                if (curSize != file.getSizeBytes()
                        || (file.getModifiedAt() != null && Math.abs(curMod.getEpochSecond() - file.getModifiedAt().getEpochSecond()) > 2)) {
                    changedSinceScan = true;
                }
            } catch (IOException ignored) {
                changedSinceScan = true;
            }
        }

        String ext = file.getExtension() != null ? file.getExtension() : "txt";
        String fileName = file.getRelativePath().contains("/")
                ? file.getRelativePath().substring(file.getRelativePath().lastIndexOf('/') + 1)
                : file.getRelativePath();

        Future<String> fut = extractExecutor.submit(() -> {
            String contentType = extractorFactory.resolveContentType("file." + ext);
            DocumentExtractor extractor = extractorFactory.getExtractor(contentType);
            try (InputStream in = openContentStream(file, folder, isSharePoint)) {
                ExtractedDocument doc = extractor.extract(fileName, in);
                return doc != null && doc.text() != null ? doc.text() : "";
            }
        });

        String rawText;
        try {
            rawText = fut.get(properties.getExtractionTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            fut.cancel(true);
            throw new IllegalStateException("Extraction du texte expirée après " + properties.getExtractionTimeoutSeconds() + " s.");
        } catch (Exception e) {
            log.debug("Comparaison texte impossible pour fileId={} ({})", file.getId(), e.getClass().getSimpleName());
            throw new IllegalStateException("Impossible d'extraire le texte de ce fichier (" + ext + ").");
        }

        List<String> lines = new ArrayList<>();
        boolean truncated = false;
        for (String line : rawText.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (lines.size() >= MAX_LINES_PER_SIDE) {
                truncated = true;
                break;
            }
            lines.add(trimmed);
        }
        return new SingleExtraction(lines, rawText, changedSinceScan, truncated);
    }

    private InputStream openContentStream(CleaningFileEntity file, CleaningScanFolderEntity folder, boolean isSharePoint) throws IOException {
        if (isSharePoint && file.getExternalId() != null) {
            String extId = file.getExternalId();
            if (extId.contains(":")) {
                int sep = extId.indexOf(':');
                return sharePointSource.openSharePointStream(folder.getConnectionId(), extId.substring(0, sep), extId.substring(sep + 1));
            }
            return sharePointSource.openSharePointStream(folder.getConnectionId(), folder.getDriveId(), extId);
        }
        return Files.newInputStream(Path.of(file.getRealPath()));
    }

    /** Clean bounded LCS line diff returning ordered EQUAL/DELETE/INSERT/REPLACE hunks. */
    static List<CleaningDtos.DiffHunk> computeLineDiff(List<String> left, List<String> right) {
        int n = left.size();
        int m = right.size();
        // Fast prefix/suffix trimming to keep DP table small
        int prefix = 0;
        while (prefix < n && prefix < m && left.get(prefix).equals(right.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (n - prefix) && suffix < (m - prefix)
                && left.get(n - 1 - suffix).equals(right.get(m - 1 - suffix))) {
            suffix++;
        }

        List<CleaningDtos.DiffHunk> result = new ArrayList<>();
        if (prefix > 0) {
            result.add(new CleaningDtos.DiffHunk("EQUAL", 1, 1,
                    new ArrayList<>(left.subList(0, prefix)),
                    new ArrayList<>(right.subList(0, prefix))));
        }

        int midN = n - prefix - suffix;
        int midM = m - prefix - suffix;
        if (midN > 0 || midM > 0) {
            if ((long) midN * midM <= 600_000L) {
                // Exact LCS DP on the differing middle window
                int[][] dp = new int[midN + 1][midM + 1];
                for (int i = midN - 1; i >= 0; i--) {
                    String li = left.get(prefix + i);
                    for (int j = midM - 1; j >= 0; j--) {
                        if (li.equals(right.get(prefix + j))) {
                            dp[i][j] = dp[i + 1][j + 1] + 1;
                        } else {
                            dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                        }
                    }
                }
                int i = 0, j = 0;
                while (i < midN || j < midM) {
                    if (i < midN && j < midM && left.get(prefix + i).equals(right.get(prefix + j))) {
                        int startI = i, startJ = j;
                        List<String> eq = new ArrayList<>();
                        while (i < midN && j < midM && left.get(prefix + i).equals(right.get(prefix + j))) {
                            eq.add(left.get(prefix + i));
                            i++;
                            j++;
                        }
                        result.add(new CleaningDtos.DiffHunk("EQUAL", prefix + startI + 1, prefix + startJ + 1, eq, eq));
                    } else {
                        int startI = i, startJ = j;
                        List<String> del = new ArrayList<>();
                        List<String> ins = new ArrayList<>();
                        while (i < midN || j < midM) {
                            if (i < midN && j < midM && left.get(prefix + i).equals(right.get(prefix + j))) {
                                break;
                            }
                            if (i < midN && (j == midM || dp[i + 1][j] >= dp[i][j + 1])) {
                                del.add(left.get(prefix + i));
                                i++;
                            } else {
                                ins.add(right.get(prefix + j));
                                j++;
                            }
                        }
                        String type = del.isEmpty() ? "INSERT" : ins.isEmpty() ? "DELETE" : "REPLACE";
                        result.add(new CleaningDtos.DiffHunk(type, prefix + startI + 1, prefix + startJ + 1, del, ins));
                    }
                }
            } else {
                // Bounded fallback for very large diverging middle sections
                String type = midN == 0 ? "INSERT" : midM == 0 ? "DELETE" : "REPLACE";
                result.add(new CleaningDtos.DiffHunk(type, prefix + 1, prefix + 1,
                        new ArrayList<>(left.subList(prefix, n - suffix)),
                        new ArrayList<>(right.subList(prefix, m - suffix))));
            }
        }

        if (suffix > 0) {
            result.add(new CleaningDtos.DiffHunk("EQUAL", n - suffix + 1, m - suffix + 1,
                    new ArrayList<>(left.subList(n - suffix, n)),
                    new ArrayList<>(right.subList(m - suffix, m))));
        }
        return result;
    }

    private CleaningDtos.FileItem toFileItem(CleaningFileEntity f, Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity folder = folderById.get(f.getFolderId());
        String folderLabel = folder != null && folder.getLabel() != null ? folder.getLabel() : "";
        String sourceType = folder != null ? folder.getSourceType().name() : "LOCAL";
        String displayPath = "SHAREPOINT".equalsIgnoreCase(sourceType) && f.getWebUrl() != null && !f.getWebUrl().isBlank()
                ? f.getWebUrl()
                : localSource.resolveDisplayPath(f.getRealPath())
                        .orElse(folderLabel.isEmpty() ? f.getRelativePath() : folderLabel + "/" + f.getRelativePath());
        return new CleaningDtos.FileItem(
                f.getId(), f.getFolderId(), folderLabel, sourceType, f.getRelativePath(), displayPath,
                f.getSizeBytes(), f.getModifiedAt(), f.getExtension(), f.getSha256(),
                f.getIssue() != null ? f.getIssue().name() : null,
                f.getSuggestion() != null ? f.getSuggestion().name() : null,
                f.getReason(), f.getReferenceFileId(),
                f.getChoiceSource() != null ? f.getChoiceSource().name() : null,
                f.isGedKnown(), f.getGedLifecycle(), f.getGroupSize(), f.getReclaimableBytes(),
                f.getExternalId(), f.getWebUrl(), f.getRetentionLabel(), f.getNativeVersionCount(),
                f.getDecisionStatus(), f.getDecisionActor());
    }
}
