package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Orchestrateur du module Désherber (L2-4 à L2-7) :
 * inventaire multi-dossiers, empreintes SHA-256 en flux, groupes exacts, plan déterministe,
 * cycle de vie mono-scan actif, reprise INTERRUPTED, annulation rapide et suppression par lots.
 */
@Service
public class CleaningScanService {

    private static final Logger log = LoggerFactory.getLogger(CleaningScanService.class);
    private static final int INSERT_BATCH_SIZE = 1000;
    private static final int DELETE_BATCH_SIZE = 2000;
    private static final int HASH_BUFFER_SIZE = 64 * 1024;

    private static final Pattern COPY_MARKER_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s_\\-.])(?:copie|copy)(?:$|[\\s_\\-.0-9])|\\(\\d+\\)(?=\\.[^.]+$|$)");

    private final CleaningProperties properties;
    private final LocalCleaningSource localSource;
    private final CleaningScanRepository scanRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final CleaningFileRepository fileRepo;
    private final CleaningTextService textService;
    private final CleaningVersionService versionService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper mapper;

    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cleaning-scan-main");
        t.setDaemon(true);
        return t;
    });

    private final AtomicReference<ActiveScan> activeScan = new AtomicReference<>();

    private record ActiveScan(String scanId, AtomicBoolean cancelled) {}

    public static class ScanConflictException extends RuntimeException {
        public ScanConflictException(String message) { super(message); }
    }

    public static class ModuleDisabledException extends RuntimeException {
        public ModuleDisabledException(String message) { super(message); }
    }

    public CleaningScanService(CleaningProperties properties,
                               LocalCleaningSource localSource,
                               CleaningScanRepository scanRepo,
                               CleaningScanFolderRepository folderRepo,
                               CleaningFileRepository fileRepo,
                               CleaningTextService textService,
                               CleaningVersionService versionService,
                               JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager) {
        this.properties = properties;
        this.localSource = localSource;
        this.scanRepo = scanRepo;
        this.folderRepo = folderRepo;
        this.fileRepo = fileRepo;
        this.textService = textService;
        this.versionService = versionService;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileInterruptedScansOnStartup() {
        List<CleaningScanEntity> stuck = scanRepo.findByStatusIn(
                List.of(CleaningModels.ScanStatus.PENDING, CleaningModels.ScanStatus.RUNNING));
        if (stuck.isEmpty()) return;
        Instant now = Instant.now();
        for (CleaningScanEntity scan : stuck) {
            scan.setStatus(CleaningModels.ScanStatus.INTERRUPTED);
            scan.setCompletedAt(now);
            scan.setError("Analyse interrompue par le redémarrage du serveur");
        }
        scanRepo.saveAll(stuck);
        log.info("Module Désherber : {} analyse(s) interrompue(s) réconciliée(s) au démarrage", stuck.size());
    }

    @Scheduled(cron = "0 15 4 * * *")
    public void purgeOldScans() {
        int days = properties.getScanRetentionDays();
        if (days <= 0) return;
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        List<CleaningScanEntity> expired = scanRepo.findByCreatedAtBeforeAndStatusNotIn(
                cutoff, List.of(CleaningModels.ScanStatus.PENDING, CleaningModels.ScanStatus.RUNNING));
        for (CleaningScanEntity scan : expired) {
            try {
                deleteScan(scan.getId());
            } catch (Exception e) {
                log.warn("Purge ancien scan {} échouée : {}", scan.getId(), e.getMessage());
            }
        }
    }

    public record LaunchResult(CleaningScanEntity scan, List<String> absorbedFolders) {}

    public LaunchResult startScan(CleaningDtos.ScanRequest request) {
        if (!properties.isEnabled()) {
            throw new ModuleDisabledException("Le module Désherber est désactivé sur ce serveur.");
        }
        if (request == null || request.folders() == null || request.folders().isEmpty()) {
            throw new IllegalArgumentException("Choisissez au moins un dossier à analyser.");
        }
        if (request.folders().size() > properties.getMaxFolders()) {
            throw new IllegalArgumentException("Nombre maximal de dossiers dépassé (" + properties.getMaxFolders() + ").");
        }

        // Validate ALL folders before accepting the scan (reject whole request if any is out of roots)
        record ValidatedFolder(Path realPath, String label, Integer preferredRank, String requestedPath) {}
        List<ValidatedFolder> validated = new ArrayList<>();
        for (CleaningDtos.FolderRequest fr : request.folders()) {
            if (fr == null || fr.path() == null || fr.path().isBlank()) {
                throw new IllegalArgumentException("Chaque dossier doit indiquer un chemin valide.");
            }
            if (fr.source() != null && !fr.source().isBlank() && !"LOCAL".equalsIgnoreCase(fr.source())) {
                throw new IllegalArgumentException("Source non prise en charge dans cette version : " + fr.source());
            }
            Path real = localSource.resolveAndValidateFolder(fr.path());
            String label = fr.label() != null && !fr.label().isBlank()
                    ? fr.label().trim() : localSource.labelForFolder(real);
            validated.add(new ValidatedFolder(real, label, fr.preferredRank(), fr.path()));
        }

        // Absorb nested folders using real paths (parent absorbs child)
        List<ValidatedFolder> kept = new ArrayList<>();
        List<String> absorbed = new ArrayList<>();
        List<ValidatedFolder> sortedByDepth = validated.stream()
                .sorted(Comparator.comparingInt(v -> v.realPath().getNameCount()))
                .toList();
        for (ValidatedFolder cand : sortedByDepth) {
            ValidatedFolder parent = kept.stream()
                    .filter(k -> cand.realPath().startsWith(k.realPath()))
                    .findFirst().orElse(null);
            if (parent != null) {
                absorbed.add(cand.label());
            } else {
                kept.add(cand);
            }
        }

        // Disambiguate identical folder labels using parent name
        Map<String, Long> labelCounts = new HashMap<>();
        for (ValidatedFolder vf : kept) {
            labelCounts.merge(vf.label(), 1L, Long::sum);
        }
        List<ValidatedFolder> disambiguated = new ArrayList<>(kept.size());
        for (ValidatedFolder vf : kept) {
            String lbl = vf.label();
            if (labelCounts.getOrDefault(lbl, 0L) > 1L && vf.realPath().getParent() != null) {
                Path pName = vf.realPath().getParent().getFileName();
                if (pName != null) lbl = pName + " / " + lbl;
            }
            disambiguated.add(new ValidatedFolder(vf.realPath(), lbl, vf.preferredRank(), vf.requestedPath()));
        }

        String scanId = UUID.randomUUID().toString();
        ActiveScan candidateActive = new ActiveScan(scanId, new AtomicBoolean(false));
        if (!activeScan.compareAndSet(null, candidateActive)) {
            throw new ScanConflictException("Une analyse est déjà en cours.");
        }

        try {
            if (!scanRepo.findByStatusIn(List.of(CleaningModels.ScanStatus.PENDING, CleaningModels.ScanStatus.RUNNING)).isEmpty()) {
                activeScan.compareAndSet(candidateActive, null);
                throw new ScanConflictException("Une analyse est déjà en cours.");
            }
            String effectiveLabel = request.label() != null && !request.label().isBlank()
                    ? request.label().trim()
                    : buildDefaultLabel(disambiguated.stream().map(ValidatedFolder::label).toList());
            String configJson = writeJsonSafe(request);
            CleaningScanEntity scan = new CleaningScanEntity(
                    scanId, effectiveLabel, configJson, CleaningModels.ALGORITHM_VERSION, Instant.now());
            scanRepo.save(scan);

            List<CleaningScanFolderEntity> folderEntities = new ArrayList<>();
            for (int i = 0; i < disambiguated.size(); i++) {
                ValidatedFolder vf = disambiguated.get(i);
                folderEntities.add(new CleaningScanFolderEntity(
                        scanId, CleaningModels.SourceType.LOCAL,
                        vf.realPath().toString(), vf.label(), i, vf.preferredRank()));
            }
            folderRepo.saveAll(folderEntities);

            boolean fullRehash = Boolean.TRUE.equals(request.fullRehash());
            boolean nearCopies = request.nearCopies() == null || Boolean.TRUE.equals(request.nearCopies());
            double rawThreshold = request.similarityThreshold() != null
                    ? request.similarityThreshold() : properties.getSimilarityThreshold();
            double similarityThreshold = Math.max(0.50, Math.min(0.99, rawThreshold));
            List<String> excludePatterns = request.excludePatterns() != null ? request.excludePatterns() : List.of();
            scanExecutor.submit(() -> runScan(
                    scanId, folderEntities, excludePatterns, fullRehash, nearCopies, similarityThreshold, absorbed, candidateActive));

            log.info("Module Désherber : analyse {} lancée ({} dossier(s))", scanId, folderEntities.size());
            return new LaunchResult(scan, absorbed);
        } catch (RuntimeException e) {
            activeScan.compareAndSet(candidateActive, null);
            throw e;
        }
    }

    /** Synchronous execution helper for deterministic unit/integration tests. */
    public CleaningScanEntity runScanSync(CleaningDtos.ScanRequest request) {
        LaunchResult launched = startScan(request);
        String id = launched.scan().getId();
        long deadline = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < deadline) {
            CleaningScanEntity current = scanRepo.findById(id).orElseThrow();
            if (isTerminal(current.getStatus())) return current;
            try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return scanRepo.findById(id).orElseThrow();
    }

    public Page<CleaningScanEntity> listScans(int page, int size) {
        return scanRepo.findAllByOrderByCreatedAtDesc(PageRequest.of(Math.max(0, page), Math.max(1, Math.min(100, size))));
    }

    public List<CleaningScanEntity> listRecentForSse() {
        return scanRepo.findTop20ByOrderByCreatedAtDesc();
    }

    public Optional<CleaningScanEntity> getScan(String scanId) {
        return scanRepo.findById(scanId);
    }

    public List<CleaningScanFolderEntity> getScanFolders(String scanId) {
        return folderRepo.findByScanIdOrderByPositionAsc(scanId);
    }

    public boolean cancelScan(String scanId) {
        ActiveScan active = activeScan.get();
        if (active != null && active.scanId().equals(scanId)) {
            active.cancelled().set(true);
            return true;
        }
        return false;
    }

    /** Suppression par lots sans sous-requête sur la table effacée (leçon L1-2 / H2 200k). */
    public void deleteScan(String scanId) {
        ActiveScan active = activeScan.get();
        if (active != null && active.scanId().equals(scanId)) {
            throw new ScanConflictException("Impossible de supprimer une analyse en cours.");
        }
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        if (!isTerminal(scan.getStatus())) {
            throw new ScanConflictException("Impossible de supprimer une analyse en cours.");
        }
        long t0 = System.nanoTime();
        // Delete cleaning_version_members, cleaning_version_families, and cleaning_relations first (FK references cleaning_files)
        deleteByScanInBatches("cleaning_version_members", scanId);
        deleteByScanInBatches("cleaning_version_families", scanId);
        deleteByScanInBatches("cleaning_relations", scanId);
        long totalFilesDeleted = 0L;
        while (true) {
            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT id FROM cleaning_files WHERE scan_id = ? ORDER BY id ASC LIMIT ?",
                    Long.class, scanId, DELETE_BATCH_SIZE);
            if (ids.isEmpty()) break;
            Long maxId = ids.get(ids.size() - 1);
            Integer deleted = txTemplate.execute(status -> jdbcTemplate.update(
                    "DELETE FROM cleaning_files WHERE scan_id = ? AND id <= ?", scanId, maxId));
            if (deleted != null) totalFilesDeleted += deleted;
            if (ids.size() < DELETE_BATCH_SIZE) break;
        }
        txTemplate.executeWithoutResult(status -> {
            folderRepo.deleteByScanId(scanId);
            scanRepo.deleteById(scanId);
        });
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        log.info("Module Désherber : analyse {} supprimée ({} fichiers en {} ms)", scanId, totalFilesDeleted, elapsedMs);
    }

    public boolean hasActiveScan() {
        return activeScan.get() != null;
    }

    public String getActiveScanId() {
        ActiveScan active = activeScan.get();
        return active != null ? active.scanId() : null;
    }

    // ── Core pipeline ────────────────────────────────────────────────────────

    private void runScan(String scanId,
                         List<CleaningScanFolderEntity> folders,
                         List<String> excludePatterns,
                         boolean fullRehash,
                         boolean nearCopies,
                         double similarityThreshold,
                         List<String> absorbedFolders,
                         ActiveScan handle) {
        long startNanos = System.nanoTime();
        AtomicBoolean cancelled = handle.cancelled();
        try {
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.INVENTORY, 0, null, null);

            // Phase 1: INVENTORY
            List<PathMatcher> tempMatchers = buildTemporaryMatchers(properties.getTemporaryPatterns());
            int maxFiles = properties.getMaxFiles();
            AtomicLong totalSeen = new AtomicLong();
            AtomicLong totalBytes = new AtomicLong();
            AtomicLong totalFailed = new AtomicLong();
            AtomicBoolean maxFilesReached = new AtomicBoolean(false);
            List<String> incompleteFolders = new ArrayList<>();
            int accessibleFolders = 0;

            List<Object[]> insertBuffer = new ArrayList<>(INSERT_BATCH_SIZE);

            for (CleaningScanFolderEntity folder : folders) {
                if (cancelled.get()) {
                    finishCancelled(scanId);
                    return;
                }
                if (maxFilesReached.get()) {
                    incompleteFolders.add(folder.getLabel());
                    folder.setStatus(CleaningModels.FolderStatus.PARTIAL);
                    folder.setError("Limite maximale de fichiers atteinte avant le parcours");
                    folderRepo.save(folder);
                    continue;
                }
                Path rootPath = Path.of(folder.getFolderPath());
                if (!Files.isDirectory(rootPath) || !Files.isReadable(rootPath)) {
                    folder.setStatus(CleaningModels.FolderStatus.FAILED);
                    folder.setError("Dossier inaccessible en lecture");
                    folderRepo.save(folder);
                    incompleteFolders.add(folder.getLabel());
                    continue;
                }
                accessibleFolders++;
                AtomicLong folderFiles = new AtomicLong();
                AtomicLong folderBytes = new AtomicLong();
                AtomicBoolean folderTruncated = new AtomicBoolean(false);
                try {
                    localSource.walk(rootPath, excludePatterns, cancelled::get, wf -> {
                        if (cancelled.get()) return false;
                        if (totalSeen.get() >= maxFiles) {
                            maxFilesReached.set(true);
                            folderTruncated.set(true);
                            return false;
                        }
                        CleaningModels.FileIssue issue = classifyWithoutReading(wf, tempMatchers);
                        if (issue == CleaningModels.FileIssue.UNREADABLE) {
                            totalFailed.incrementAndGet();
                        }
                        CleaningModels.Suggestion initialSuggestion = switch (issue) {
                            case EMPTY, TEMPORARY -> CleaningModels.Suggestion.REVIEW;
                            case UNREADABLE -> CleaningModels.Suggestion.NOT_ASSESSED;
                            case null -> CleaningModels.Suggestion.NO_ACTION;
                            default -> CleaningModels.Suggestion.NO_ACTION;
                        };
                        String reason = issue != null ? issue.name() : null;
                        insertBuffer.add(new Object[]{
                                scanId,
                                folder.getId(),
                                wf.relativePath(),
                                wf.realPath(),
                                wf.fileName().toLowerCase(Locale.ROOT),
                                wf.relativePath().toLowerCase(Locale.ROOT),
                                wf.extension(),
                                wf.sizeBytes(),
                                wf.modifiedAt() != null ? Timestamp.from(wf.modifiedAt()) : null,
                                wf.fileKey(),
                                issue != null ? issue.name() : null,
                                initialSuggestion.name(),
                                reason,
                                CleaningModels.ChoiceSource.RULE.name()
                        });
                        if (insertBuffer.size() >= INSERT_BATCH_SIZE) {
                            flushFileInserts(insertBuffer);
                        }
                        long seenNow = totalSeen.incrementAndGet();
                        folderFiles.incrementAndGet();
                        folderBytes.addAndGet(wf.sizeBytes());
                        totalBytes.addAndGet(wf.sizeBytes());
                        if (seenNow % 500 == 0) {
                            updateInventoryProgress(scanId, seenNow, totalFailed.get(), totalBytes.get());
                        }
                        return true;
                    });
                    flushFileInserts(insertBuffer);
                    folder.setFilesSeen(folderFiles.get());
                    folder.setBytesSeen(folderBytes.get());
                    if (folderTruncated.get()) {
                        folder.setStatus(CleaningModels.FolderStatus.PARTIAL);
                        folder.setError("Parcours interrompu à la limite de " + maxFiles + " fichiers");
                        incompleteFolders.add(folder.getLabel());
                    } else {
                        folder.setStatus(CleaningModels.FolderStatus.COMPLETED);
                    }
                    folderRepo.save(folder);
                } catch (Exception e) {
                    flushFileInserts(insertBuffer);
                    folder.setStatus(CleaningModels.FolderStatus.FAILED);
                    folder.setError("Erreur de parcours : " + e.getClass().getSimpleName());
                    folderRepo.save(folder);
                    incompleteFolders.add(folder.getLabel());
                }
            }
            flushFileInserts(insertBuffer);
            updateInventoryProgress(scanId, totalSeen.get(), totalFailed.get(), totalBytes.get());

            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }
            if (accessibleFolders == 0) {
                finishFailed(scanId, "Aucun des dossiers sélectionnés n'est accessible en lecture.");
                return;
            }

            // Detect duplicate mounts across folders
            List<CleaningDtos.DuplicateMountWarning> duplicateMountWarnings = detectDuplicateMounts(scanId, folders);

            // Phase 2: HASHING (L2-5)
            long hashedCount = runHashingPhase(scanId, fullRehash, cancelled, totalFailed);
            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }

            // Phase 3: TEXT (L5-1 to L5-4: extraction, normalization, SAME_TEXT, MinHash LSH NEAR_COPY)
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.TEXT, 0, null, null);
            CleaningTextService.TextPhaseStats textStats = textService.runTextPhase(
                    scanId, folders, nearCopies, similarityThreshold, fullRehash, cancelled,
                    (done, total) -> updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.TEXT, done, total, null));
            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }

            // Read-only GED link marking before VERSIONS so RAG usage alerts on old versions are accurate (§4.15.4)
            markGedLinksReadOnly(scanId);

            // Phase 4: VERSIONS (L6-2 & L6-3: family formation & order classification)
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.VERSIONS, 0, null, null);
            CleaningVersionService.VersionsPhaseStats versionStats = versionService.runVersionsPhase(scanId, cancelled);
            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }

            // Phase 5: PLANNING (L2-6 + summary)
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.PLANNING, 0, null, null);
            CleaningDtos.ScanSummary summary = runPlanningPhase(
                    scanId, folders, hashedCount, textStats, versionStats, duplicateMountWarnings,
                    absorbedFolders, incompleteFolders, maxFilesReached.get(),
                    (System.nanoTime() - startNanos) / 1_000_000L);

            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }

            CleaningModels.ScanStatus finalStatus = (!incompleteFolders.isEmpty() || maxFilesReached.get())
                    ? CleaningModels.ScanStatus.PARTIAL
                    : CleaningModels.ScanStatus.COMPLETED;

            CleaningScanEntity scan = scanRepo.findById(scanId).orElseThrow();
            scan.setStatus(finalStatus);
            scan.setPhase(null);
            scan.setFilesSeen(totalSeen.get());
            scan.setFilesFailed(totalFailed.get());
            scan.setBytesSeen(totalBytes.get());
            scan.setSummaryJson(writeJsonSafe(summary));
            scan.setCompletedAt(Instant.now());
            scanRepo.save(scan);

            log.info("Module Désherber : analyse {} terminée ({}, {} fichiers, {} groupes exacts, {} octets récupérables, {} ms)",
                    scanId, finalStatus, summary.totalFiles(), summary.exactGroups(),
                    summary.reclaimableBytes(), summary.durationMs());
        } catch (Exception e) {
            log.warn("Module Désherber : analyse {} en échec ({})", scanId, e.getClass().getSimpleName());
            finishFailed(scanId, e.getMessage() != null ? truncate(e.getMessage(), 950) : e.getClass().getSimpleName());
        } finally {
            activeScan.compareAndSet(handle, null);
        }
    }

    private long runHashingPhase(String scanId, boolean fullRehash, AtomicBoolean cancelled, AtomicLong totalFailed) {
        // Find files whose size is shared by >= 2 files OR whose extension is extractible
        record HashCandidate(long id, String realPath, long sizeBytes, Instant modifiedAt, String extension) {}
        Set<Long> sharedSizes = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT size_bytes
                FROM cleaning_files
                WHERE scan_id = ? AND issue IS NULL AND size_bytes > 0
                GROUP BY size_bytes
                HAVING COUNT(*) > 1
                """, Long.class, scanId));

        List<HashCandidate> candidates = new ArrayList<>();
        AtomicLong totalBytesToHash = new AtomicLong();
        jdbcTemplate.query("""
                SELECT id, real_path, size_bytes, modified_at, extension
                FROM cleaning_files
                WHERE scan_id = ? AND issue IS NULL AND size_bytes > 0
                ORDER BY id ASC
                """, rs -> {
            long size = rs.getLong(3);
            String ext = rs.getString(5);
            if (sharedSizes.contains(size) || isExtractible(ext)) {
                Timestamp ts = rs.getTimestamp(4);
                candidates.add(new HashCandidate(rs.getLong(1), rs.getString(2), size,
                        ts != null ? ts.toInstant() : null, ext));
                totalBytesToHash.addAndGet(size);
            }
        }, scanId);

        updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.HASHING,
                0L, totalBytesToHash.get(), null);
        if (candidates.isEmpty()) return 0L;

        // Reuse previous scan hashes unless fullRehash=true
        Map<Long, String> reusedHashes = new HashMap<>();
        List<HashCandidate> toStream = new ArrayList<>();
        if (!fullRehash) {
            for (HashCandidate c : candidates) {
                if (cancelled.get()) return 0L;
                if (c.realPath() != null && c.modifiedAt() != null) {
                    List<String> prev = jdbcTemplate.queryForList("""
                            SELECT f.sha256
                            FROM cleaning_files f
                            JOIN cleaning_scans s ON s.id = f.scan_id
                            WHERE f.real_path = ?
                              AND f.size_bytes = ?
                              AND f.modified_at = ?
                              AND f.sha256 IS NOT NULL
                              AND f.scan_id <> ?
                              AND s.algorithm_version = ?
                            ORDER BY f.id DESC
                            LIMIT 1
                            """, String.class, c.realPath(), c.sizeBytes(), Timestamp.from(c.modifiedAt()),
                            scanId, CleaningModels.ALGORITHM_VERSION);
                    if (!prev.isEmpty()) {
                        reusedHashes.put(c.id(), prev.get(0));
                        continue;
                    }
                }
                toStream.add(c);
            }
        } else {
            toStream.addAll(candidates);
        }

        AtomicLong bytesDone = new AtomicLong();
        if (!reusedHashes.isEmpty()) {
            List<Object[]> reuseUpdates = new ArrayList<>(reusedHashes.size());
            Map<Long, Long> sizeById = new HashMap<>();
            for (HashCandidate c : candidates) sizeById.put(c.id(), c.sizeBytes());
            for (Map.Entry<Long, String> e : reusedHashes.entrySet()) {
                reuseUpdates.add(new Object[]{e.getValue(), e.getKey()});
                bytesDone.addAndGet(sizeById.getOrDefault(e.getKey(), 0L));
            }
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                    "UPDATE cleaning_files SET sha256 = ? WHERE id = ?", reuseUpdates));
            updatePhaseDone(scanId, bytesDone.get());
        }

        if (toStream.isEmpty()) return reusedHashes.size();

        int threads = Math.min(properties.getConcurrency(), Math.max(1, toStream.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "cleaning-hash");
            t.setDaemon(true);
            return t;
        });
        AtomicLong streamedOk = new AtomicLong();
        ConcurrentLinkedQueue<Object[]> hashUpdates = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Object[]> issueUpdates = new ConcurrentLinkedQueue<>();
        try {
            List<Future<?>> futures = new ArrayList<>(toStream.size());
            for (HashCandidate c : toStream) {
                futures.add(pool.submit(() -> {
                    if (cancelled.get()) return;
                    Path p = Path.of(c.realPath());
                    try {
                        BasicFileAttributes before = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        String sha = computeSha256Streaming(p, cancelled, bytesRead -> {
                            long done = bytesDone.addAndGet(bytesRead);
                            if (done % (4L * 1024 * 1024) < HASH_BUFFER_SIZE) {
                                updatePhaseDone(scanId, done);
                            }
                        });
                        if (sha == null || cancelled.get()) return;
                        BasicFileAttributes after = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (before.size() != after.size()
                                || !Objects.equals(before.lastModifiedTime(), after.lastModifiedTime())) {
                            issueUpdates.add(new Object[]{
                                    CleaningModels.FileIssue.CHANGED_DURING_SCAN.name(),
                                    CleaningModels.Suggestion.NOT_ASSESSED.name(),
                                    CleaningModels.FileIssue.CHANGED_DURING_SCAN.name(),
                                    c.id()
                            });
                            totalFailed.incrementAndGet();
                            return;
                        }
                        hashUpdates.add(new Object[]{sha, c.id()});
                        streamedOk.incrementAndGet();
                    } catch (IOException e) {
                        issueUpdates.add(new Object[]{
                                CleaningModels.FileIssue.UNREADABLE.name(),
                                CleaningModels.Suggestion.NOT_ASSESSED.name(),
                                CleaningModels.FileIssue.UNREADABLE.name(),
                                c.id()
                        });
                        totalFailed.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                try { f.get(); } catch (ExecutionException ignored) {}
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        } finally {
            pool.shutdownNow();
        }

        if (!hashUpdates.isEmpty()) {
            List<Object[]> batch = new ArrayList<>(hashUpdates);
            for (int i = 0; i < batch.size(); i += INSERT_BATCH_SIZE) {
                List<Object[]> sub = batch.subList(i, Math.min(batch.size(), i + INSERT_BATCH_SIZE));
                txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                        "UPDATE cleaning_files SET sha256 = ? WHERE id = ?", sub));
            }
        }
        if (!issueUpdates.isEmpty()) {
            List<Object[]> batch = new ArrayList<>(issueUpdates);
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                    "UPDATE cleaning_files SET sha256 = NULL, issue = ?, suggestion = ?, reason = ? WHERE id = ?", batch));
        }
        updatePhaseDone(scanId, bytesDone.get());
        return reusedHashes.size() + streamedOk.get();
    }

    private CleaningDtos.ScanSummary runPlanningPhase(
            String scanId,
            List<CleaningScanFolderEntity> folders,
            long hashedFiles,
            CleaningTextService.TextPhaseStats textStats,
            CleaningVersionService.VersionsPhaseStats versionStats,
            List<CleaningDtos.DuplicateMountWarning> duplicateMountWarnings,
            List<String> absorbedFolders,
            List<String> incompleteFolders,
            boolean maxFilesReached,
            long durationMs) {

        Map<Long, CleaningScanFolderEntity> folderById = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folders) folderById.put(f.getId(), f);

        // Find all SHA-256 hashes appearing >= 2 times (including NO_TEXT / TEXT_TOO_SHORT: exact copy takes precedence per §4.7 & §4.12.7)
        List<String> dupShas = jdbcTemplate.queryForList("""
                SELECT sha256
                FROM cleaning_files
                WHERE scan_id = ? AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT')) AND sha256 IS NOT NULL
                GROUP BY sha256
                HAVING COUNT(*) > 1
                """, String.class, scanId);

        long exactGroups = 0L;
        long exactCopiesRemovable = 0L;
        long totalReclaimableBytes = 0L;
        long acrossFolderGroups = 0L;
        long hardLinkFiles = 0L;

        Map<Long, Long> removableByFolder = new HashMap<>();
        Map<Long, Long> reclaimableByFolder = new HashMap<>();
        Map<String, long[]> overlapAcc = new HashMap<>(); // "minId:maxId" -> [groups, copies, reclaimableBytes]

        List<Object[]> planUpdates = new ArrayList<>(INSERT_BATCH_SIZE);

        for (String sha : dupShas) {
            List<PlanMember> members = jdbcTemplate.query("""
                    SELECT id, folder_id, relative_path, file_name_lower, size_bytes, modified_at, file_key
                    FROM cleaning_files
                    WHERE scan_id = ? AND sha256 = ? AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                    ORDER BY id ASC
                    """, (rs, i) -> {
                Timestamp ts = rs.getTimestamp(6);
                return new PlanMember(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        rs.getString(4), rs.getLong(5), ts != null ? ts.toInstant() : null, rs.getString(7));
            }, scanId, sha);
            if (members.size() < 2) continue;

            // Sort members deterministically according to §4.4 reference selection order
            List<PlanMember> ordered = new ArrayList<>(members);
            ordered.sort((a, b) -> compareForReference(a, b, folderById));
            PlanMember ref = ordered.get(0);
            String refReason = determineWinningRule(ref, ordered.get(1), folderById);

            // Count distinct physical contents (hard links sharing fileKey count once)
            Set<String> seenFileKeys = new HashSet<>();
            if (ref.fileKey() != null) seenFileKeys.add(ref.fileKey());
            int distinctPhysical = 1;
            List<PlanMember> physicalCopies = new ArrayList<>();
            List<PlanMember> hardLinks = new ArrayList<>();

            for (int i = 1; i < ordered.size(); i++) {
                PlanMember m = ordered.get(i);
                if (m.fileKey() != null && !seenFileKeys.add(m.fileKey())) {
                    hardLinks.add(m);
                } else {
                    distinctPhysical++;
                    physicalCopies.add(m);
                }
            }

            long groupReclaimable = ref.sizeBytes() * Math.max(0, distinctPhysical - 1);
            int groupSize = ordered.size();
            exactGroups++;
            exactCopiesRemovable += physicalCopies.size();
            totalReclaimableBytes += groupReclaimable;
            hardLinkFiles += hardLinks.size();

            // Reference row holds group_size and reclaimable_bytes for fast group listing!
            planUpdates.add(new Object[]{
                    CleaningModels.Suggestion.KEEP.name(),
                    refReason,
                    ref.id(),
                    CleaningModels.ChoiceSource.RULE.name(),
                    groupSize,
                    groupReclaimable,
                    ref.id()
            });
            for (PlanMember copy : physicalCopies) {
                planUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REMOVE_CANDIDATE.name(),
                        "EXACT_COPY",
                        ref.id(),
                        CleaningModels.ChoiceSource.RULE.name(),
                        groupSize,
                        0L,
                        copy.id()
                });
                removableByFolder.merge(copy.folderId(), 1L, Long::sum);
                reclaimableByFolder.merge(copy.folderId(), copy.sizeBytes(), Long::sum);
            }
            for (PlanMember hl : hardLinks) {
                planUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(),
                        "HARD_LINK",
                        ref.id(),
                        CleaningModels.ChoiceSource.RULE.name(),
                        groupSize,
                        0L,
                        hl.id()
                });
            }

            if (planUpdates.size() >= INSERT_BATCH_SIZE) {
                flushPlanUpdates(planUpdates);
            }

            // Across-folders stats & pairwise folder overlaps
            Set<Long> distinctFolderIds = new LinkedHashSet<>();
            for (PlanMember m : ordered) distinctFolderIds.add(m.folderId());
            if (distinctFolderIds.size() > 1) {
                acrossFolderGroups++;
                List<Long> fIds = new ArrayList<>(distinctFolderIds);
                Collections.sort(fIds);
                for (int i = 0; i < fIds.size(); i++) {
                    for (int j = i + 1; j < fIds.size(); j++) {
                        String key = fIds.get(i) + ":" + fIds.get(j);
                        long[] acc = overlapAcc.computeIfAbsent(key, k -> new long[3]);
                        acc[0] += 1;
                        acc[1] += physicalCopies.size();
                        acc[2] += groupReclaimable;
                    }
                }
            }
        }
        flushPlanUpdates(planUpdates);

        // Read-only GED link marking (ingested_files + source_documents)
        markGedLinksReadOnly(scanId);

        // Build issue counts & totals
        Map<String, Long> issueCounts = new LinkedHashMap<>();
        jdbcTemplate.query("""
                SELECT issue, COUNT(*) FROM cleaning_files
                WHERE scan_id = ? AND issue IS NOT NULL
                GROUP BY issue
                """, rs -> {
            issueCounts.put(rs.getString(1), rs.getLong(2));
        }, scanId);

        long totalFiles = 0L;
        long totalBytes = 0L;
        List<CleaningDtos.FolderSummary> folderSummaries = new ArrayList<>();
        for (CleaningScanFolderEntity f : folders) {
            totalFiles += f.getFilesSeen();
            totalBytes += f.getBytesSeen();
            folderSummaries.add(new CleaningDtos.FolderSummary(
                    f.getId(), f.getSourceType().name(), f.getLabel(), f.getPosition(),
                    f.getPreferredRank(), f.getStatus().name(), f.getError(),
                    f.getFilesSeen(), f.getBytesSeen(),
                    removableByFolder.getOrDefault(f.getId(), 0L),
                    reclaimableByFolder.getOrDefault(f.getId(), 0L)));
        }

        List<CleaningDtos.FolderOverlap> overlaps = overlapAcc.entrySet().stream()
                .map(e -> {
                    String[] parts = e.getKey().split(":");
                    long aId = Long.parseLong(parts[0]);
                    long bId = Long.parseLong(parts[1]);
                    long[] acc = e.getValue();
                    return new CleaningDtos.FolderOverlap(
                            aId, folderById.get(aId).getLabel(),
                            bId, folderById.get(bId).getLabel(),
                            acc[0], acc[1], acc[2]);
                })
                .sorted(Comparator.comparingLong(CleaningDtos.FolderOverlap::reclaimableBytes).reversed())
                .limit(20)
                .toList();

        long emptyCount = issueCounts.getOrDefault(CleaningModels.FileIssue.EMPTY.name(), 0L);
        long tempCount = issueCounts.getOrDefault(CleaningModels.FileIssue.TEMPORARY.name(), 0L);
        long reviewCount = textStats.sameTextGroups() + textStats.nearCopyGroups() + hardLinkFiles + emptyCount + tempCount;

        return new CleaningDtos.ScanSummary(
                totalFiles, totalBytes, hashedFiles,
                exactGroups, exactCopiesRemovable, totalReclaimableBytes,
                acrossFolderGroups, hardLinkFiles,
                textStats.textComparedFiles(), textStats.sameTextGroups(), textStats.nearCopyGroups(),
                textStats.differentValuesAlerts(), reviewCount,
                versionStats.totalFamilies(), versionStats.established(), versionStats.probable(),
                versionStats.unknown(), versionStats.pending(), 0L, 0L, versionStats.oldVersionsInGed(),
                issueCounts, folderSummaries, overlaps,
                duplicateMountWarnings, absorbedFolders, incompleteFolders,
                maxFilesReached, durationMs, CleaningModels.ALGORITHM_VERSION);
    }

    private void markGedLinksReadOnly(String scanId) {
        // Check ingested_files by sha256
        Map<String, String> gedLifecycleBySha = new HashMap<>();
        jdbcTemplate.query("""
                SELECT i.sha256, i.lifecycle
                FROM ingested_files i
                WHERE i.sha256 IN (SELECT DISTINCT f.sha256 FROM cleaning_files f WHERE f.scan_id = ? AND f.sha256 IS NOT NULL)
                """, rs -> {
            gedLifecycleBySha.put(rs.getString(1), rs.getString(2));
        }, scanId);

        // Check source_documents by revision = sha256
        Set<String> connectorShas = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT DISTINCT d.revision
                FROM source_documents d
                WHERE d.revision IN (SELECT DISTINCT f.sha256 FROM cleaning_files f WHERE f.scan_id = ? AND f.sha256 IS NOT NULL)
                """, String.class, scanId));

        List<Object[]> updates = new ArrayList<>();
        for (Map.Entry<String, String> e : gedLifecycleBySha.entrySet()) {
            updates.add(new Object[]{true, e.getValue(), scanId, e.getKey()});
        }
        for (String sha : connectorShas) {
            if (!gedLifecycleBySha.containsKey(sha)) {
                updates.add(new Object[]{true, "CONNECTOR", scanId, sha});
            }
        }
        if (!updates.isEmpty()) {
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                    "UPDATE cleaning_files SET ged_known = ?, ged_lifecycle = ? WHERE scan_id = ? AND sha256 = ?",
                    updates));
        }
    }

    private List<CleaningDtos.DuplicateMountWarning> detectDuplicateMounts(
            String scanId, List<CleaningScanFolderEntity> folders) {
        if (folders.size() < 2) return List.of();
        List<CleaningDtos.DuplicateMountWarning> warnings = new ArrayList<>();
        Map<Long, Set<String>> sampleFingerprints = new HashMap<>();
        for (CleaningScanFolderEntity f : folders) {
            if (f.getFilesSeen() == 0) continue;
            Set<String> fps = new HashSet<>();
            jdbcTemplate.query("""
                    SELECT relative_path_lower, size_bytes, modified_at
                    FROM cleaning_files
                    WHERE scan_id = ? AND folder_id = ?
                    ORDER BY id ASC
                    LIMIT 2000
                    """, rs -> {
                Timestamp ts = rs.getTimestamp(3);
                fps.add(rs.getString(1) + "|" + rs.getLong(2) + "|" + (ts != null ? ts.getTime() : 0L));
            }, scanId, f.getId());
            if (!fps.isEmpty()) sampleFingerprints.put(f.getId(), fps);
        }
        for (int i = 0; i < folders.size(); i++) {
            for (int j = i + 1; j < folders.size(); j++) {
                CleaningScanFolderEntity a = folders.get(i);
                CleaningScanFolderEntity b = folders.get(j);
                Set<String> fa = sampleFingerprints.get(a.getId());
                Set<String> fb = sampleFingerprints.get(b.getId());
                if (fa == null || fb == null || fa.isEmpty() || fb.isEmpty()) continue;
                long inter = fa.stream().filter(fb::contains).count();
                double ratio = (double) inter / Math.min(fa.size(), fb.size());
                if (ratio >= 0.90) {
                    warnings.add(new CleaningDtos.DuplicateMountWarning(
                            a.getId(), a.getLabel(), b.getId(), b.getLabel(),
                            Math.round(ratio * 100.0) / 100.0));
                }
            }
        }
        return warnings;
    }

    private record PlanMember(long id, long folderId, String relativePath, String fileName,
                              long sizeBytes, Instant modifiedAt, String fileKey) {}

    private int compareForReference(PlanMember a, PlanMember b, Map<Long, CleaningScanFolderEntity> folderById) {
        return compareForReference(a.folderId(), a.relativePath(), a.fileName(), a.modifiedAt(),
                b.folderId(), b.relativePath(), b.fileName(), b.modifiedAt(), folderById);
    }

    private String determineWinningRule(PlanMember ref, PlanMember runnerUp, Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity fa = folderById.get(ref.folderId());
        CleaningScanFolderEntity fb = folderById.get(runnerUp.folderId());
        int rankA = fa != null && fa.getPreferredRank() != null ? fa.getPreferredRank() : Integer.MAX_VALUE;
        int rankB = fb != null && fb.getPreferredRank() != null ? fb.getPreferredRank() : Integer.MAX_VALUE;
        if (rankA != rankB) return "PREFERRED_FOLDER";

        if (hasCopyMarker(ref.fileName()) != hasCopyMarker(runnerUp.fileName())) return "NO_COPY_MARKER";

        Instant ma = ref.modifiedAt() != null ? ref.modifiedAt() : Instant.MAX;
        Instant mb = runnerUp.modifiedAt() != null ? runnerUp.modifiedAt() : Instant.MAX;
        if (!ma.equals(mb)) return "OLDEST_MODIFIED";

        if (ref.relativePath().length() != runnerUp.relativePath().length()) return "SHORTEST_PATH";
        return "ALPHABETICAL";
    }

    private int compareForReference(long folderIdA, String relPathA, String fileNameA, Instant modA,
                                    long folderIdB, String relPathB, String fileNameB, Instant modB,
                                    Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity fa = folderById.get(folderIdA);
        CleaningScanFolderEntity fb = folderById.get(folderIdB);
        int rankA = fa != null && fa.getPreferredRank() != null ? fa.getPreferredRank() : Integer.MAX_VALUE;
        int rankB = fb != null && fb.getPreferredRank() != null ? fb.getPreferredRank() : Integer.MAX_VALUE;
        if (rankA != rankB) return Integer.compare(rankA, rankB);

        boolean copyA = hasCopyMarker(fileNameA);
        boolean copyB = hasCopyMarker(fileNameB);
        if (copyA != copyB) return Boolean.compare(copyA, copyB);

        Instant ma = modA != null ? modA : Instant.MAX;
        Instant mb = modB != null ? modB : Instant.MAX;
        int modCmp = ma.compareTo(mb);
        if (modCmp != 0) return modCmp;

        int lenCmp = Integer.compare(relPathA.length(), relPathB.length());
        if (lenCmp != 0) return lenCmp;

        String labelA = fa != null && fa.getLabel() != null ? fa.getLabel() : "";
        String labelB = fb != null && fb.getLabel() != null ? fb.getLabel() : "";
        int lblCmp = labelA.compareToIgnoreCase(labelB);
        if (lblCmp != 0) return lblCmp;
        return relPathA.compareToIgnoreCase(relPathB);
    }

    // Typed overloads for Member record in runPlanningPhase:
    private static boolean hasCopyMarker(String fileName) {
        return fileName != null && COPY_MARKER_PATTERN.matcher(fileName).find();
    }

    private String computeSha256Streaming(Path file, AtomicBoolean cancelled, java.util.function.LongConsumer onChunk) throws IOException {
        try (InputStream in = localSource.openStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[HASH_BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (cancelled.get()) return null;
                md.update(buf, 0, n);
                onChunk.accept(n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean isExtractible(String ext) {
        return textService != null && textService.isTextExtractible(ext);
    }

    private CleaningModels.FileIssue classifyWithoutReading(CleaningSource.WalkedFile wf, List<PathMatcher> tempMatchers) {
        if (wf.unreadable()) return CleaningModels.FileIssue.UNREADABLE;
        if (wf.sizeBytes() == 0L) return CleaningModels.FileIssue.EMPTY;
        Path namePath = Path.of(wf.fileName());
        for (PathMatcher m : tempMatchers) {
            if (m.matches(namePath)) return CleaningModels.FileIssue.TEMPORARY;
        }
        return null;
    }

    private static List<PathMatcher> buildTemporaryMatchers(List<String> patterns) {
        FileSystem fs = FileSystems.getDefault();
        List<PathMatcher> out = new ArrayList<>();
        for (String p : patterns) {
            if (p == null || p.isBlank()) continue;
            try { out.add(fs.getPathMatcher("glob:" + p.trim())); } catch (Exception ignored) {}
        }
        return out;
    }

    private void deleteByScanInBatches(String tableName, String scanId) {
        while (true) {
            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT id FROM " + tableName + " WHERE scan_id = ? ORDER BY id ASC LIMIT ?",
                    Long.class, scanId, DELETE_BATCH_SIZE);
            if (ids.isEmpty()) break;
            Long maxId = ids.get(ids.size() - 1);
            txTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                    "DELETE FROM " + tableName + " WHERE scan_id = ? AND id <= ?", scanId, maxId));
            if (ids.size() < DELETE_BATCH_SIZE) break;
        }
    }

    private void flushFileInserts(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                INSERT INTO cleaning_files (
                    scan_id, folder_id, relative_path, real_path, file_name_lower, relative_path_lower,
                    extension, size_bytes, modified_at, file_key, issue, suggestion, reason, choice_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, batch));
    }

    private void flushPlanUpdates(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                UPDATE cleaning_files
                SET suggestion = ?, reason = ?, reference_file_id = ?, choice_source = ?,
                    group_size = ?, reclaimable_bytes = ?
                WHERE id = ?
                """, batch));
    }

    private void updateScanState(String scanId, CleaningModels.ScanStatus status, CleaningModels.ScanPhase phase,
                                 long phaseDone, Long phaseTotal, String error) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                UPDATE cleaning_scans SET status = ?, phase = ?, phase_done = ?, phase_total = ?, error = ?
                WHERE id = ?
                """, status.name(), phase != null ? phase.name() : null, phaseDone, phaseTotal, error, scanId));
    }

    private void updateInventoryProgress(String scanId, long filesSeen, long filesFailed, long bytesSeen) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                UPDATE cleaning_scans SET files_seen = ?, files_failed = ?, bytes_seen = ?, phase_done = ?
                WHERE id = ?
                """, filesSeen, filesFailed, bytesSeen, filesSeen, scanId));
    }

    private void updatePhaseDone(String scanId, long phaseDone) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.update(
                "UPDATE cleaning_scans SET phase_done = ? WHERE id = ?", phaseDone, scanId));
    }

    private void finishCancelled(String scanId) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                UPDATE cleaning_scans SET status = ?, phase = NULL, completed_at = ?
                WHERE id = ?
                """, CleaningModels.ScanStatus.CANCELLED.name(), Timestamp.from(Instant.now()), scanId));
        log.info("Module Désherber : analyse {} annulée", scanId);
    }

    private void finishFailed(String scanId, String error) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                UPDATE cleaning_scans SET status = ?, phase = NULL, error = ?, completed_at = ?
                WHERE id = ?
                """, CleaningModels.ScanStatus.FAILED.name(), error, Timestamp.from(Instant.now()), scanId));
    }

    private static boolean isTerminal(CleaningModels.ScanStatus status) {
        return status == CleaningModels.ScanStatus.COMPLETED
                || status == CleaningModels.ScanStatus.PARTIAL
                || status == CleaningModels.ScanStatus.FAILED
                || status == CleaningModels.ScanStatus.CANCELLED
                || status == CleaningModels.ScanStatus.INTERRUPTED;
    }

    private static String buildDefaultLabel(List<String> labels) {
        if (labels.isEmpty()) return "Analyse";
        if (labels.size() <= 2) return String.join(", ", labels);
        return labels.get(0) + ", " + labels.get(1) + " et " + (labels.size() - 2) + " autres";
    }

    private String writeJsonSafe(Object obj) {
        try { return mapper.writeValueAsString(obj); }
        catch (Exception e) { return "{}"; }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
