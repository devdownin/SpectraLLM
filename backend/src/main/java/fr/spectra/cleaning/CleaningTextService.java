package fr.spectra.cleaning;

import fr.spectra.model.ExtractedDocument;
import fr.spectra.service.extraction.DocumentExtractor;
import fr.spectra.service.extraction.DocumentExtractorFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Phase TEXT du module Désherber (Lot 5 — L5-1 à L5-4, §4.5) :
 * <ul>
 *   <li>Extraction bornée (taille, temps, concurrence) via {@link DocumentExtractorFactory}</li>
 *   <li>Normalisation versionnée — aucun texte stocké en base ni dans les journaux</li>
 *   <li>Relations {@code SAME_TEXT} avec empreinte des valeurs ({@code DIFFERENT_VALUES})</li>
 *   <li>Copies proches {@code NEAR_COPY} par MinHash 128 + LSH 16×8, regroupement direct sur la référence (sans chaînage A-B-C)</li>
 * </ul>
 */
@Service
public class CleaningTextService {

    private static final Logger log = LoggerFactory.getLogger(CleaningTextService.class);
    private static final int BATCH_SIZE = 500;
    private static final Pattern COPY_MARKER_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s_\\-.])(?:copie|copy)(?:$|[\\s_\\-.0-9])|\\(\\d+\\)(?=\\.[^.]+$|$)");

    private final DocumentExtractorFactory extractorFactory;
    private final CleaningProperties properties;
    private final LocalCleaningSource localSource;
    private final SharePointCleaningSource sharePointSource;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;

    public record TextPhaseStats(
            long textComparedFiles,
            long sameTextGroups,
            long nearCopyGroups,
            long differentValuesAlerts
    ) {}

    public CleaningTextService(DocumentExtractorFactory extractorFactory,
                               CleaningProperties properties,
                               LocalCleaningSource localSource,
                               SharePointCleaningSource sharePointSource,
                               JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager) {
        this.extractorFactory = extractorFactory;
        this.properties = properties;
        this.localSource = localSource;
        this.sharePointSource = sharePointSource;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    /**
     * Détermine si l'extension correspond à un format extractible en texte (hors archives ZIP).
     */
    public boolean isTextExtractible(String ext) {
        if (ext == null || ext.isBlank() || extractorFactory == null) return false;
        String clean = ext.startsWith(".") ? ext.substring(1) : ext;
        if ("zip".equalsIgnoreCase(clean)) return false;
        try {
            String contentType = extractorFactory.resolveContentType("file." + clean);
            if ("application/zip".equals(contentType)) return false;
            return extractorFactory.getExtractor(contentType) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private record CandidateRow(
            long id,
            long folderId,
            String relativePath,
            String realPath,
            String externalId,
            String fileNameLower,
            String extension,
            long sizeBytes,
            Instant modifiedAt,
            String sha256
    ) {}

    private record ExtractionOutcome(
            String textHash,
            String valuesHash,
            byte[] minhash,
            Integer shingleCount,
            String versionSignalsJson,
            String issue // null, NO_TEXT, TEXT_TOO_SHORT
    ) {}

    private record Representative(
            long id,
            long folderId,
            String relativePath,
            String fileNameLower,
            Instant modifiedAt,
            String sha256,
            String textHash,
            String valuesHash,
            int[] minhash
    ) {}

    /**
     * Exécute la phase TEXT complète : extraction bornée + détection {@code SAME_TEXT} et {@code NEAR_COPY}.
     */
    public TextPhaseStats runTextPhase(
            String scanId,
            List<CleaningScanFolderEntity> folders,
            boolean nearCopiesEnabled,
            double similarityThreshold,
            boolean fullRehash,
            AtomicBoolean cancelled,
            BiConsumer<Long, Long> onProgress) {

        Map<Long, CleaningScanFolderEntity> folderById = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folders) folderById.put(f.getId(), f);

        long maxBytes = (long) properties.getMaxExtractionSizeMb() * 1024L * 1024L;
        int minWords = properties.getMinWords();
        int timeoutSec = properties.getExtractionTimeoutSeconds();

        // 1. Load all readable, non-empty files in this scan; populate name_key & filename signals for ALL files
        List<CandidateRow> allCandidates = new ArrayList<>();
        List<Object[]> nameKeyUpdates = new ArrayList<>(BATCH_SIZE);
        jdbcTemplate.query("""
                SELECT id, folder_id, relative_path, real_path, external_id, file_name_lower, extension, size_bytes, modified_at, sha256
                FROM cleaning_files
                WHERE scan_id = ? AND issue IS NULL AND size_bytes > 0
                ORDER BY id ASC
                """, rs -> {
            long id = rs.getLong("id");
            String relPath = rs.getString("relative_path");
            String fileNameLower = rs.getString("file_name_lower");
            String ext = rs.getString("extension");
            long size = rs.getLong("size_bytes");

            CleaningVersionSignals.NameSignals ns = CleaningVersionSignals.parseFileName(relPath, fileNameLower);
            String baseSignalsJson = CleaningVersionSignals.toJson(
                    CleaningVersionSignals.extractSignals(ns, null, null));
            nameKeyUpdates.add(new Object[]{ns.nameKey(), baseSignalsJson, id});
            if (nameKeyUpdates.size() >= BATCH_SIZE) {
                flushNameKeyUpdates(nameKeyUpdates);
            }

            if (size <= maxBytes && isTextExtractible(ext)) {
                Timestamp ts = rs.getTimestamp("modified_at");
                allCandidates.add(new CandidateRow(
                        id,
                        rs.getLong("folder_id"),
                        relPath,
                        rs.getString("real_path"),
                        rs.getString("external_id"),
                        fileNameLower,
                        ext,
                        size,
                        ts != null ? ts.toInstant() : null,
                        rs.getString("sha256")));
            }
        }, scanId);
        flushNameKeyUpdates(nameKeyUpdates);

        if (allCandidates.isEmpty()) {
            onProgress.accept(0L, 0L);
            return new TextPhaseStats(0, 0, 0, 0);
        }

        // 2. Group by sha256 so exact copies are extracted ONLY ONCE per distinct binary
        Map<String, List<CandidateRow>> bySha = new LinkedHashMap<>();
        for (CandidateRow c : allCandidates) {
            String key = (c.sha256() != null && !c.sha256().isBlank()) ? c.sha256() : ("id:" + c.id());
            bySha.computeIfAbsent(key, k -> new ArrayList<>(2)).add(c);
        }

        // Choose deterministic canonical representative per distinct binary
        List<List<CandidateRow>> uniqueGroups = new ArrayList<>(bySha.values());
        for (List<CandidateRow> grp : uniqueGroups) {
            if (grp.size() > 1) {
                grp.sort((a, b) -> compareForReference(a.folderId(), a.relativePath(), a.fileNameLower(), a.modifiedAt(),
                        b.folderId(), b.relativePath(), b.fileNameLower(), b.modifiedAt(), folderById));
            }
        }

        long totalWork = uniqueGroups.size();
        onProgress.accept(0L, totalWork);

        // 3. Reuse previous scan text signatures when !fullRehash
        Map<Integer, ExtractionOutcome> outcomes = new ConcurrentHashMap<>();
        List<Integer> toExtractIdx = new ArrayList<>();
        AtomicLong doneCount = new AtomicLong();

        if (!fullRehash) {
            for (int i = 0; i < uniqueGroups.size(); i++) {
                if (cancelled.get()) return new TextPhaseStats(0, 0, 0, 0);
                CandidateRow rep = uniqueGroups.get(i).get(0);
                ExtractionOutcome reused = findReusableOutcome(scanId, rep);
                if (reused != null) {
                    outcomes.put(i, reused);
                    long d = doneCount.incrementAndGet();
                    if (d % 50 == 0) onProgress.accept(d, totalWork);
                } else {
                    toExtractIdx.add(i);
                }
            }
        } else {
            for (int i = 0; i < uniqueGroups.size(); i++) toExtractIdx.add(i);
        }

        // 4. Bounded concurrent extraction with per-file timeout (never stops scan on corrupt/slow files)
        if (!toExtractIdx.isEmpty() && !cancelled.get()) {
            int threads = Math.min(properties.getConcurrency(), Math.max(1, toExtractIdx.size()));
            ExecutorService workerPool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "cleaning-text-extract");
                t.setDaemon(true);
                return t;
            });
            // Une extraction expirée continue de tourner si l'analyseur ignore l'interruption : on borne le
            // nombre d'extractions vivantes (en cours + abandonnées) à 2 × threads pour ne pas accumuler
            // des threads qui consomment du CPU sans fin sur un lot de fichiers pathologiques.
            Semaphore liveExtractions = new Semaphore(threads * 2);
            ExecutorService timeoutRunner = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "cleaning-text-task");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(toExtractIdx.size());
                for (int idx : toExtractIdx) {
                    futures.add(workerPool.submit(() -> {
                        if (cancelled.get()) return;
                        CandidateRow rep = uniqueGroups.get(idx).get(0);
                        ExtractionOutcome res = extractWithTimeout(rep, folderById.get(rep.folderId()), minWords, timeoutSec, timeoutRunner, liveExtractions);
                        outcomes.put(idx, res);
                        long d = doneCount.incrementAndGet();
                        if (d % 25 == 0 || d == totalWork) {
                            onProgress.accept(d, totalWork);
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try { f.get(); }
                    catch (ExecutionException e) {
                        log.warn("Module Désherber : erreur worker extraction texte ({})",
                                e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName());
                    }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            } finally {
                workerPool.shutdownNow();
                timeoutRunner.shutdownNow();
            }
        }

        if (cancelled.get()) return new TextPhaseStats(0, 0, 0, 0);
        onProgress.accept(totalWork, totalWork);

        // 5. Persist text_hash, values_hash, minhash, issue (never storing raw text!) across all copies
        List<Object[]> fileUpdates = new ArrayList<>(BATCH_SIZE);
        long textComparedFiles = 0L;
        List<Representative> repsWithText = new ArrayList<>();

        for (int i = 0; i < uniqueGroups.size(); i++) {
            ExtractionOutcome out = outcomes.get(i);
            if (out == null) continue;
            List<CandidateRow> grp = uniqueGroups.get(i);
            if (out.textHash() != null) {
                textComparedFiles += grp.size();
            }
            for (CandidateRow row : grp) {
                // Re-merge row's own filename signals with extracted text/metadata signals when copies have different filenames!
                String rowSignalsJson = out.versionSignalsJson();
                if (grp.size() > 1 && row.id() != grp.get(0).id() && rowSignalsJson != null) {
                    CleaningVersionSignals.NameSignals rowNs = CleaningVersionSignals.parseFileName(row.relativePath(), row.fileNameLower());
                    CleaningVersionSignals.SignalPayload base = CleaningVersionSignals.fromJson(rowSignalsJson);
                    rowSignalsJson = CleaningVersionSignals.toJson(new CleaningVersionSignals.SignalPayload(
                            rowNs.nameVersion(), rowNs.statusWord(), rowNs.inArchiveFolder(), rowNs.hasVersionOrStatusMarker(),
                            base.textVersion(), base.supersedesMention(), base.supersedesTarget(),
                            base.effectiveDate(), base.docRef(), base.internalModifiedDate(), base.docxRevision()));
                }
                fileUpdates.add(new Object[]{
                        out.textHash(),
                        out.valuesHash(),
                        out.minhash(),
                        out.shingleCount(),
                        rowSignalsJson,
                        out.issue(),
                        row.id()
                });
                if (fileUpdates.size() >= BATCH_SIZE) {
                    flushTextUpdates(fileUpdates);
                }
            }
            if (out.textHash() != null) {
                CandidateRow canonical = grp.get(0);
                repsWithText.add(new Representative(
                        canonical.id(),
                        canonical.folderId(),
                        canonical.relativePath(),
                        canonical.fileNameLower(),
                        canonical.modifiedAt(),
                        canonical.sha256(),
                        out.textHash(),
                        out.valuesHash(),
                        out.minhash() != null ? CleaningMinHash.fromBytes(out.minhash()) : null));
            }
        }
        flushTextUpdates(fileUpdates);

        if (repsWithText.size() < 2 || cancelled.get()) {
            return new TextPhaseStats(textComparedFiles, 0, 0, 0);
        }

        // 6. Detect SAME_TEXT relations (different binaries, identical normalized text — L5-2)
        Map<String, List<Representative>> byTextHash = new LinkedHashMap<>();
        for (Representative r : repsWithText) {
            byTextHash.computeIfAbsent(r.textHash(), k -> new ArrayList<>(2)).add(r);
        }

        List<Object[]> relationInserts = new ArrayList<>(BATCH_SIZE);
        Map<Long, String> reviewCandidateReasons = new LinkedHashMap<>();
        long sameTextGroups = 0L;
        long differentValuesAlerts = 0L;

        for (List<Representative> grp : byTextHash.values()) {
            if (grp.size() < 2) continue;
            grp.sort((a, b) -> compareForReference(a.folderId(), a.relativePath(), a.fileNameLower(), a.modifiedAt(),
                    b.folderId(), b.relativePath(), b.fileNameLower(), b.modifiedAt(), folderById));
            Representative ref = grp.get(0);
            sameTextGroups++;
            reviewCandidateReasons.putIfAbsent(ref.id(), CleaningModels.RelationType.SAME_TEXT.name());
            for (int i = 1; i < grp.size(); i++) {
                Representative other = grp.get(i);
                boolean diffValues = !Objects.equals(ref.valuesHash(), other.valuesHash());
                if (diffValues) differentValuesAlerts++;
                relationInserts.add(new Object[]{
                        scanId, ref.id(), other.id(),
                        CleaningModels.RelationType.SAME_TEXT.name(), 1.0d, diffValues
                });
                reviewCandidateReasons.putIfAbsent(other.id(), CleaningModels.RelationType.SAME_TEXT.name());
                if (relationInserts.size() >= BATCH_SIZE) flushRelationInserts(relationInserts);
            }
        }

        // 7. Detect NEAR_COPY relations via MinHash 128 + LSH 16x8, direct-to-reference (L5-3, L5-4)
        long nearCopyGroups = 0L;
        if (nearCopiesEnabled && !cancelled.get()) {
            // One representative per distinct text_hash with non-null minhash
            List<Representative> minHashReps = new ArrayList<>();
            for (List<Representative> grp : byTextHash.values()) {
                Representative rep = grp.get(0);
                if (rep.minhash() != null) {
                    minHashReps.add(rep);
                }
            }

            if (minHashReps.size() >= 2) {
                List<int[]> signatures = new ArrayList<>(minHashReps.size());
                for (Representative r : minHashReps) signatures.add(r.minhash());

                List<CleaningMinHash.CandidatePair> pairs = CleaningMinHash.findCandidatePairsLsh(
                        signatures, CleaningMinHash.LSH_BANDS, CleaningMinHash.LSH_ROWS, similarityThreshold);

                if (!pairs.isEmpty()) {
                    // Build direct-neighbor adjacency graph (each edge has score >= threshold)
                    Map<Integer, List<CleaningMinHash.CandidatePair>> adj = new HashMap<>();
                    for (CleaningMinHash.CandidatePair p : pairs) {
                        adj.computeIfAbsent(p.idxA(), k -> new ArrayList<>()).add(p);
                        adj.computeIfAbsent(p.idxB(), k -> new ArrayList<>()).add(
                                new CleaningMinHash.CandidatePair(p.idxB(), p.idxA(), p.score()));
                    }

                    // Order candidate nodes deterministically: higher degree first, then §4.4 reference comparator
                    List<Integer> nodes = new ArrayList<>(adj.keySet());
                    nodes.sort((ia, ib) -> {
                        int degCmp = Integer.compare(adj.get(ib).size(), adj.get(ia).size());
                        if (degCmp != 0) return degCmp;
                        Representative a = minHashReps.get(ia);
                        Representative b = minHashReps.get(ib);
                        return compareForReference(a.folderId(), a.relativePath(), a.fileNameLower(), a.modifiedAt(),
                                b.folderId(), b.relativePath(), b.fileNameLower(), b.modifiedAt(), folderById);
                    });

                    // Greedy star grouping: EVERY member must be directly linked to the group reference
                    // with score >= threshold (prevents A~B, B~C transitive chaining!)
                    boolean[] assigned = new boolean[minHashReps.size()];
                    for (int refIdx : nodes) {
                        if (assigned[refIdx]) continue;
                        List<CleaningMinHash.CandidatePair> neighbors = adj.get(refIdx);
                        if (neighbors == null) continue;

                        List<CleaningMinHash.CandidatePair> unassignedNeighbors = new ArrayList<>();
                        for (CleaningMinHash.CandidatePair edge : neighbors) {
                            if (!assigned[edge.idxB()] && edge.score() >= similarityThreshold) {
                                unassignedNeighbors.add(edge);
                            }
                        }
                        if (unassignedNeighbors.isEmpty()) continue;

                        // Sort neighbors deterministically by score DESC, then §4.4 comparator
                        unassignedNeighbors.sort((ea, eb) -> {
                            int sc = Double.compare(eb.score(), ea.score());
                            if (sc != 0) return sc;
                            Representative a = minHashReps.get(ea.idxB());
                            Representative b = minHashReps.get(eb.idxB());
                            return compareForReference(a.folderId(), a.relativePath(), a.fileNameLower(), a.modifiedAt(),
                                    b.folderId(), b.relativePath(), b.fileNameLower(), b.modifiedAt(), folderById);
                        });

                        assigned[refIdx] = true;
                        Representative ref = minHashReps.get(refIdx);
                        nearCopyGroups++;
                        reviewCandidateReasons.putIfAbsent(ref.id(), CleaningModels.RelationType.NEAR_COPY.name());

                        for (CleaningMinHash.CandidatePair edge : unassignedNeighbors) {
                            int memberIdx = edge.idxB();
                            assigned[memberIdx] = true;
                            Representative member = minHashReps.get(memberIdx);
                            boolean diffValues = !Objects.equals(ref.valuesHash(), member.valuesHash());
                            if (diffValues) differentValuesAlerts++;
                            double roundedScore = Math.round(edge.score() * 10000.0) / 10000.0;
                            relationInserts.add(new Object[]{
                                    scanId, ref.id(), member.id(),
                                    CleaningModels.RelationType.NEAR_COPY.name(), roundedScore, diffValues
                            });
                            reviewCandidateReasons.putIfAbsent(member.id(), CleaningModels.RelationType.NEAR_COPY.name());
                            if (relationInserts.size() >= BATCH_SIZE) flushRelationInserts(relationInserts);
                        }
                    }
                }
            }
        }
        flushRelationInserts(relationInserts);

        // 8. Mark suggestion = REVIEW ONLY where current suggestion is NO_ACTION (never overwrite KEEP / REMOVE_CANDIDATE / NOT_ASSESSED / TO_ARCHIVE)
        if (!reviewCandidateReasons.isEmpty()) {
            List<Object[]> suggUpdates = new ArrayList<>(BATCH_SIZE);
            for (Map.Entry<Long, String> e : reviewCandidateReasons.entrySet()) {
                suggUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(),
                        e.getValue(),
                        e.getKey()
                });
                if (suggUpdates.size() >= BATCH_SIZE) {
                    flushReviewSuggestionUpdates(suggUpdates);
                }
            }
            flushReviewSuggestionUpdates(suggUpdates);
        }

        return new TextPhaseStats(textComparedFiles, sameTextGroups, nearCopyGroups, differentValuesAlerts);
    }

    private ExtractionOutcome extractWithTimeout(CandidateRow row, CleaningScanFolderEntity folder,
                                                 int minWords, int timeoutSec, ExecutorService runner,
                                                 Semaphore liveExtractions) {
        try {
            // Toutes les places sont prises par des extractions bloquées : le fichier est classé sans texte
            // plutôt que d'ouvrir un thread de plus.
            if (!liveExtractions.tryAcquire(timeoutSec, TimeUnit.SECONDS)) {
                log.debug("Extraction texte ignorée (extractions bloquées en cours) pour le fichier id={}", row.id());
                return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        }
        Future<ExtractionOutcome> future;
        try {
            future = runner.submit(() -> {
                try {
                    return extractSingle(row, folder, minWords);
                } finally {
                    liveExtractions.release();
                }
            });
        } catch (RejectedExecutionException e) {
            liveExtractions.release();
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        }
        try {
            return future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.debug("Extraction texte expirée après {} s pour le fichier id={}", timeoutSec, row.id());
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        } catch (Exception e) {
            log.debug("Extraction texte échouée pour le fichier id={} ({})", row.id(), e.getClass().getSimpleName());
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        }
    }

    private ExtractionOutcome extractSingle(CandidateRow row, CleaningScanFolderEntity folder, int minWords) {
        boolean isSharePoint = folder != null && folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT;
        if (!isSharePoint && row.realPath() == null) {
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        }
        CleaningVersionSignals.NameSignals ns = CleaningVersionSignals.parseFileName(row.relativePath(), row.fileNameLower());
        try {
            String contentType = extractorFactory.resolveContentType("file." + row.extension());
            DocumentExtractor extractor = extractorFactory.getExtractor(contentType);
            String fileName = row.relativePath().contains("/")
                    ? row.relativePath().substring(row.relativePath().lastIndexOf('/') + 1)
                    : row.relativePath();

            String rawText;
            Map<String, String> docMetadata;
            try (InputStream in = openContentStream(row, folder, isSharePoint)) {
                ExtractedDocument doc = extractor.extract(fileName, in);
                rawText = doc != null ? doc.text() : null;
                docMetadata = doc != null ? doc.metadata() : Map.of();
            }

            // Immediately normalize and discard rawText (zero text persisted or logged!)
            String normalized = CleaningMinHash.normalizeText(rawText);
            String signalsJson = CleaningVersionSignals.toJson(
                    CleaningVersionSignals.extractSignals(ns, normalized, docMetadata));

            if (normalized.isEmpty()) {
                return new ExtractionOutcome(null, null, null, 0, signalsJson, CleaningModels.FileIssue.NO_TEXT.name());
            }
            List<String> words = CleaningMinHash.tokenizeWords(normalized);
            if (words.isEmpty()) {
                return new ExtractionOutcome(null, null, null, 0, signalsJson, CleaningModels.FileIssue.NO_TEXT.name());
            }

            String textHash = CleaningMinHash.computeTextHash(normalized);
            String valuesHash = CleaningMinHash.computeValuesHash(normalized);
            int shingleCount = Math.max(0, words.size() - CleaningMinHash.SHINGLE_SIZE + 1);

            if (words.size() < minWords) {
                // Under minWords: mark TEXT_TOO_SHORT and do NOT search for near copies (§4.5)
                return new ExtractionOutcome(textHash, valuesHash, null, shingleCount, signalsJson, CleaningModels.FileIssue.TEXT_TOO_SHORT.name());
            }
            byte[] minhash = CleaningMinHash.computeMinHash(words, minWords);
            return new ExtractionOutcome(textHash, valuesHash, minhash, shingleCount, signalsJson, null);
        } catch (Exception e) {
            // Corrupt PDF/DOCX or unreadable content never stops the scan (L5-1)
            log.debug("Module Désherber : extraction texte impossible pour id={} ({})", row.id(), e.getClass().getSimpleName());
            return new ExtractionOutcome(null, null, null, null, null, CleaningModels.FileIssue.NO_TEXT.name());
        }
    }

    private InputStream openContentStream(CandidateRow row, CleaningScanFolderEntity folder, boolean isSharePoint) throws java.io.IOException {
        if (isSharePoint && row.externalId() != null && row.externalId().contains(":")) {
            int sep = row.externalId().indexOf(':');
            String driveId = row.externalId().substring(0, sep);
            String itemId = row.externalId().substring(sep + 1);
            return sharePointSource.openSharePointStream(folder.getConnectionId(), driveId, itemId);
        }
        return localSource.openStream(Path.of(row.realPath()));
    }

    private ExtractionOutcome findReusableOutcome(String currentScanId, CandidateRow row) {
        if (row.realPath() == null || row.modifiedAt() == null) return null;
        List<ExtractionOutcome> found = jdbcTemplate.query("""
                SELECT f.text_hash, f.values_hash, f.minhash, f.shingle_count, f.version_signals_json, f.issue
                FROM cleaning_files f
                JOIN cleaning_scans s ON s.id = f.scan_id
                WHERE f.real_path = ?
                  AND f.size_bytes = ?
                  AND f.modified_at = ?
                  AND f.scan_id <> ?
                  AND s.algorithm_version = ?
                  AND (f.text_hash IS NOT NULL OR f.issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                ORDER BY f.id DESC
                LIMIT 1
                """, (rs, i) -> {
                int sc = rs.getInt("shingle_count");
                Integer scBoxed = rs.wasNull() ? null : sc;
                return new ExtractionOutcome(
                        rs.getString("text_hash"),
                        rs.getString("values_hash"),
                        rs.getBytes("minhash"),
                        scBoxed,
                        rs.getString("version_signals_json"),
                        rs.getString("issue"));
                },
                row.realPath(), row.sizeBytes(), Timestamp.from(row.modifiedAt()),
                currentScanId, CleaningModels.ALGORITHM_VERSION);
        return found.isEmpty() ? null : found.get(0);
    }

    private void flushNameKeyUpdates(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                UPDATE cleaning_files
                SET name_key = ?, version_signals_json = COALESCE(version_signals_json, ?)
                WHERE id = ?
                """, batch));
    }

    private void flushTextUpdates(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                UPDATE cleaning_files
                SET text_hash = ?, values_hash = ?, minhash = ?, shingle_count = ?,
                    version_signals_json = COALESCE(?, version_signals_json),
                    issue = COALESCE(issue, ?)
                WHERE id = ?
                """, batch));
    }

    private void flushRelationInserts(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                INSERT INTO cleaning_relations (scan_id, reference_file_id, file_id, relation_type, score, different_values)
                VALUES (?, ?, ?, ?, ?, ?)
                """, batch));
    }

    private void flushReviewSuggestionUpdates(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                UPDATE cleaning_files
                SET suggestion = ?, reason = ?
                WHERE id = ? AND suggestion = 'NO_ACTION'
                """, batch));
    }

    private static int compareForReference(long folderIdA, String relPathA, String fileNameA, Instant modA,
                                           long folderIdB, String relPathB, String fileNameB, Instant modB,
                                           Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity fa = folderById.get(folderIdA);
        CleaningScanFolderEntity fb = folderById.get(folderIdB);
        int rankA = fa != null && fa.getPreferredRank() != null ? fa.getPreferredRank() : Integer.MAX_VALUE;
        int rankB = fb != null && fb.getPreferredRank() != null ? fb.getPreferredRank() : Integer.MAX_VALUE;
        if (rankA != rankB) return Integer.compare(rankA, rankB);

        boolean copyA = fileNameA != null && COPY_MARKER_PATTERN.matcher(fileNameA).find();
        boolean copyB = fileNameB != null && COPY_MARKER_PATTERN.matcher(fileNameB).find();
        if (copyA != copyB) return Boolean.compare(copyA, copyB);

        Instant ma = modA != null ? modA : Instant.MAX;
        Instant mb = modB != null ? modB : Instant.MAX;
        int modCmp = ma.compareTo(mb);
        if (modCmp != 0) return modCmp;

        int lenCmp = Integer.compare(relPathA.length(), relPathB.length());
        if (lenCmp != 0) return lenCmp;

        String la = fa != null && fa.getLabel() != null ? fa.getLabel() : "";
        String lb = fb != null && fb.getLabel() != null ? fb.getLabel() : "";
        int lc = la.compareToIgnoreCase(lb);
        return lc != 0 ? lc : relPathA.compareToIgnoreCase(relPathB);
    }
}
