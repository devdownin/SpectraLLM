package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PreDestroy;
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
    private final SharePointCleaningSource sharePointSource;
    private final CleaningScanRepository scanRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final CleaningFileRepository fileRepo;
    private final CleaningTextService textService;
    private final CleaningVersionService versionService;
    private final CleaningDecisionService decisionService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper mapper;

    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cleaning-scan-main");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        scanExecutor.shutdownNow();
    }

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
                               SharePointCleaningSource sharePointSource,
                               CleaningScanRepository scanRepo,
                               CleaningScanFolderRepository folderRepo,
                               CleaningFileRepository fileRepo,
                               CleaningTextService textService,
                               CleaningVersionService versionService,
                               CleaningDecisionService decisionService,
                               JdbcTemplate jdbcTemplate,
                               PlatformTransactionManager txManager) {
        this.properties = properties;
        this.localSource = localSource;
        this.sharePointSource = sharePointSource;
        this.scanRepo = scanRepo;
        this.folderRepo = folderRepo;
        this.fileRepo = fileRepo;
        this.textService = textService;
        this.versionService = versionService;
        this.decisionService = decisionService;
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

        // Validate ALL folders before accepting the scan (reject whole request if any is out of roots / unallowed site)
        record ValidatedFolder(
                CleaningModels.SourceType sourceType,
                Path realPath,
                String folderPath,
                String label,
                Integer preferredRank,
                String connectionId,
                String driveId,
                String itemId
        ) {}
        List<ValidatedFolder> localValidated = new ArrayList<>();
        List<ValidatedFolder> spValidated = new ArrayList<>();
        for (CleaningDtos.FolderRequest fr : request.folders()) {
            if (fr == null) {
                throw new IllegalArgumentException("Chaque dossier doit être renseigné.");
            }
            boolean isSp = fr.source() != null && "SHAREPOINT".equalsIgnoreCase(fr.source().trim());
            if (isSp) {
                if (!sharePointSource.isEnabledAndConfigured()) {
                    throw new IllegalArgumentException("La source SharePoint n'est pas activée sur ce serveur.");
                }
                if (fr.connectionId() == null || fr.connectionId().isBlank() || fr.driveId() == null || fr.driveId().isBlank()) {
                    throw new IllegalArgumentException("Un dossier SharePoint requiert connectionId et driveId.");
                }
                CleaningProperties.SharePointConnectionConfig conn = sharePointSource.findConnection(fr.connectionId())
                        .orElseThrow(() -> new IllegalArgumentException("Connexion SharePoint inconnue : " + fr.connectionId()));
                if (fr.siteUrl() != null && !fr.siteUrl().isBlank() && !sharePointSource.isSiteAllowed(conn, fr.siteUrl())) {
                    throw new IllegalArgumentException("Site SharePoint non autorisé : " + fr.siteUrl());
                }
                String spPath = fr.path() != null && !fr.path().isBlank()
                        ? fr.path().trim()
                        : (fr.driveId() + (fr.itemId() != null ? ":" + fr.itemId() : ""));
                String label = fr.label() != null && !fr.label().isBlank() ? fr.label().trim() : spPath;
                spValidated.add(new ValidatedFolder(
                        CleaningModels.SourceType.SHAREPOINT, null, spPath, label,
                        fr.preferredRank(), fr.connectionId(), fr.driveId(), fr.itemId()));
            } else {
                if (fr.source() != null && !fr.source().isBlank() && !"LOCAL".equalsIgnoreCase(fr.source().trim())) {
                    throw new IllegalArgumentException("Source non prise en charge : " + fr.source());
                }
                if (fr.path() == null || fr.path().isBlank()) {
                    throw new IllegalArgumentException("Chaque dossier doit indiquer un chemin valide.");
                }
                Path real = localSource.resolveAndValidateFolder(fr.path());
                String label = fr.label() != null && !fr.label().isBlank()
                        ? fr.label().trim() : localSource.labelForFolder(real);
                localValidated.add(new ValidatedFolder(
                        CleaningModels.SourceType.LOCAL, real, real.toString(), label,
                        fr.preferredRank(), null, null, null));
            }
        }

        // Absorb nested LOCAL folders using real paths (parent absorbs child)
        List<ValidatedFolder> kept = new ArrayList<>();
        List<String> absorbed = new ArrayList<>();
        List<ValidatedFolder> sortedLocalByDepth = localValidated.stream()
                .sorted(Comparator.comparingInt(v -> v.realPath().getNameCount()))
                .toList();
        for (ValidatedFolder cand : sortedLocalByDepth) {
            ValidatedFolder parent = kept.stream()
                    .filter(k -> cand.realPath().startsWith(k.realPath()))
                    .findFirst().orElse(null);
            if (parent != null) {
                absorbed.add(cand.label());
            } else {
                kept.add(cand);
            }
        }
        kept.addAll(spValidated);

        // Disambiguate identical folder labels using parent name / source tag
        Map<String, Long> labelCounts = new HashMap<>();
        for (ValidatedFolder vf : kept) {
            labelCounts.merge(vf.label(), 1L, Long::sum);
        }
        List<ValidatedFolder> disambiguated = new ArrayList<>(kept.size());
        for (ValidatedFolder vf : kept) {
            String lbl = vf.label();
            if (labelCounts.getOrDefault(lbl, 0L) > 1L) {
                if (vf.sourceType() == CleaningModels.SourceType.LOCAL && vf.realPath() != null && vf.realPath().getParent() != null) {
                    Path pName = vf.realPath().getParent().getFileName();
                    if (pName != null) lbl = pName + " / " + lbl;
                } else if (vf.sourceType() == CleaningModels.SourceType.SHAREPOINT) {
                    lbl = lbl + " (SharePoint)";
                }
            }
            disambiguated.add(new ValidatedFolder(vf.sourceType(), vf.realPath(), vf.folderPath(), lbl,
                    vf.preferredRank(), vf.connectionId(), vf.driveId(), vf.itemId()));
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
                CleaningScanFolderEntity fe = new CleaningScanFolderEntity(
                        scanId, vf.sourceType(), vf.folderPath(), vf.label(), i, vf.preferredRank());
                fe.setConnectionId(vf.connectionId());
                fe.setDriveId(vf.driveId());
                fe.setItemId(vf.itemId());
                folderEntities.add(fe);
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
            jdbcTemplate.update("DELETE FROM cleaning_undo WHERE scan_id = ?", scanId);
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
        try (var ignored = fr.spectra.util.TaskMdc.bind("cleaning", scanId)) {
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.INVENTORY, 0, null, null);

            // Phase 1: INVENTORY
            List<PathMatcher> tempMatchers = buildTemporaryMatchers(properties.getTemporaryPatterns());
            int maxFiles = properties.getMaxFiles();
            AtomicLong totalSeen = new AtomicLong();
            AtomicLong totalBytes = new AtomicLong();
            AtomicLong totalFailed = new AtomicLong();
            AtomicLong spSkippedShortcuts = new AtomicLong();
            AtomicLong spSkippedOneNote = new AtomicLong();
            AtomicBoolean maxFilesReached = new AtomicBoolean(false);
            List<String> incompleteFolders = new ArrayList<>();
            int accessibleFolders = 0;

            List<Object[]> insertBuffer = new ArrayList<>(INSERT_BATCH_SIZE);
            List<Object[]> spInsertBuffer = new ArrayList<>(INSERT_BATCH_SIZE);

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

                if (folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT) {
                    AtomicLong folderFiles = new AtomicLong();
                    AtomicLong folderBytes = new AtomicLong();
                    AtomicBoolean folderTruncated = new AtomicBoolean(false);
                    try {
                        SharePointCleaningSource.SharePointWalkSummary ws = sharePointSource.walkSharePointFolder(
                                folder.getConnectionId(), folder.getDriveId(), folder.getItemId(),
                                null, excludePatterns, cancelled::get, null,
                                spf -> {
                                    if (cancelled.get()) return false;
                                    if (totalSeen.get() >= maxFiles) {
                                        maxFilesReached.set(true);
                                        folderTruncated.set(true);
                                        return false;
                                    }
                                    CleaningModels.FileIssue issue = classifySharePointWithoutReading(spf, tempMatchers);
                                    CleaningModels.Suggestion initSugg = (issue == CleaningModels.FileIssue.EMPTY || issue == CleaningModels.FileIssue.TEMPORARY)
                                            ? CleaningModels.Suggestion.REVIEW : CleaningModels.Suggestion.NO_ACTION;
                                    spInsertBuffer.add(new Object[]{
                                            scanId, folder.getId(), spf.relativePath(), null,
                                            spf.fileName().toLowerCase(Locale.ROOT), spf.relativePath().toLowerCase(Locale.ROOT),
                                            spf.extension(), spf.sizeBytes(),
                                            spf.modifiedAt() != null ? Timestamp.from(spf.modifiedAt()) : null,
                                            spf.externalId(), spf.externalId(), spf.quickXorHash(),
                                            spf.webUrl(), spf.etag(),
                                            issue != null ? issue.name() : null, initSugg.name(),
                                            issue != null ? issue.name() : null, CleaningModels.ChoiceSource.RULE.name()
                                    });
                                    if (spInsertBuffer.size() >= INSERT_BATCH_SIZE) flushSharePointFileInserts(spInsertBuffer);
                                    long seenNow = totalSeen.incrementAndGet();
                                    folderFiles.incrementAndGet();
                                    folderBytes.addAndGet(spf.sizeBytes());
                                    totalBytes.addAndGet(spf.sizeBytes());
                                    if (seenNow % 500 == 0) updateInventoryProgress(scanId, seenNow, totalFailed.get(), totalBytes.get());
                                    return true;
                                });
                        flushSharePointFileInserts(spInsertBuffer);
                        accessibleFolders++;
                        spSkippedShortcuts.addAndGet(ws.skippedShortcuts());
                        spSkippedOneNote.addAndGet(ws.skippedOneNote());
                        folder.setDeltaToken(ws.deltaToken());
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
                    } catch (SharePointCleaningSource.SharePointAccessRevokedException revoked) {
                        flushSharePointFileInserts(spInsertBuffer);
                        folder.setFilesSeen(folderFiles.get());
                        folder.setBytesSeen(folderBytes.get());
                        folder.setStatus(CleaningModels.FolderStatus.FAILED);
                        folder.setError(revoked.getMessage());
                        folderRepo.save(folder);
                        incompleteFolders.add(folder.getLabel());
                    } catch (Exception e) {
                        flushSharePointFileInserts(spInsertBuffer);
                        folder.setStatus(CleaningModels.FolderStatus.FAILED);
                        folder.setError("Erreur SharePoint : " + e.getClass().getSimpleName());
                        folderRepo.save(folder);
                        incompleteFolders.add(folder.getLabel());
                    }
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

            // Detect duplicate mounts & synced OneDrive + SharePoint libraries (L3-6)
            List<CleaningDtos.DuplicateMountWarning> duplicateMountWarnings = detectDuplicateMounts(scanId, folders);

            // Phase 2: HASHING (L2-5 + L3-4 QuickXorHash & SHA-256 confirmation + L3-5 Office content hash)
            HashingStats hashingStats = runHashingPhase(scanId, folders, fullRehash, cancelled, totalFailed);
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
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.VERSIONS,
                    0, (long) CleaningVersionService.VERSIONS_PHASE_STEPS, null);
            CleaningVersionService.VersionsPhaseStats versionStats = versionService.runVersionsPhase(
                    scanId, cancelled, step -> updatePhaseDone(scanId, step));
            if (cancelled.get()) {
                finishCancelled(scanId);
                return;
            }

            // Phase 5: PLANNING (L2-6 + L3-5 SAME_OFFICE_CONTENT + L3-6 synced/retention guards + summary)
            updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.PLANNING, 0, null, null);
            CleaningDtos.ScanSummary summary = runPlanningPhase(
                    scanId, folders, hashingStats, textStats, versionStats,
                    spSkippedShortcuts.get(), spSkippedOneNote.get(),
                    duplicateMountWarnings,
                    absorbedFolders, incompleteFolders, maxFilesReached.get(),
                    (System.nanoTime() - startNanos) / 1_000_000L, cancelled);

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

    private record HashingStats(long hashedFiles, long sharePointBytesDownloaded) {}

    private HashingStats runHashingPhase(String scanId, List<CleaningScanFolderEntity> folders,
                                         boolean fullRehash, AtomicBoolean cancelled, AtomicLong totalFailed) {
        Map<Long, CleaningScanFolderEntity> folderById = new HashMap<>();
        for (CleaningScanFolderEntity f : folders) folderById.put(f.getId(), f);

        record HashCandidate(long id, long folderId, String realPath, String externalId, String etag,
                             String quickXorHash, long sizeBytes, Instant modifiedAt, String extension) {}

        Set<Long> sharedSizes = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT size_bytes
                FROM cleaning_files
                WHERE scan_id = ? AND issue IS NULL AND size_bytes > 0
                GROUP BY size_bytes
                HAVING COUNT(*) > 1
                """, Long.class, scanId));

        Set<Long> sharePointSizes = new HashSet<>(jdbcTemplate.queryForList("""
                SELECT DISTINCT f.size_bytes
                FROM cleaning_files f
                JOIN cleaning_scan_folders sf ON sf.id = f.folder_id
                WHERE f.scan_id = ? AND sf.source_type = 'SHAREPOINT' AND f.issue IS NULL AND f.size_bytes > 0
                """, Long.class, scanId));

        List<HashCandidate> localCandidates = new ArrayList<>();
        List<HashCandidate> spCandidatesAll = new ArrayList<>();
        AtomicLong totalBytesToHash = new AtomicLong();

        jdbcTemplate.query("""
                SELECT id, folder_id, real_path, external_id, etag, quick_xor_hash, size_bytes, modified_at, extension
                FROM cleaning_files
                WHERE scan_id = ? AND issue IS NULL AND size_bytes > 0
                ORDER BY id ASC
                """, rs -> {
            long fid = rs.getLong("folder_id");
            CleaningScanFolderEntity folder = folderById.get(fid);
            boolean isSp = folder != null && folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT;
            long size = rs.getLong("size_bytes");
            String ext = rs.getString("extension");
            boolean officeZip = CleaningOfficeContentHash.isOfficeZipExtension(ext);
            if (sharedSizes.contains(size) || isExtractible(ext) || officeZip) {
                Timestamp ts = rs.getTimestamp("modified_at");
                HashCandidate hc = new HashCandidate(
                        rs.getLong("id"), fid, rs.getString("real_path"), rs.getString("external_id"),
                        rs.getString("etag"), rs.getString("quick_xor_hash"), size,
                        ts != null ? ts.toInstant() : null, ext);
                if (isSp) spCandidatesAll.add(hc);
                else localCandidates.add(hc);
                totalBytesToHash.addAndGet(size);
            }
        }, scanId);

        updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.HASHING,
                0L, totalBytesToHash.get(), null);
        if (localCandidates.isEmpty() && spCandidatesAll.isEmpty()) return new HashingStats(0L, 0L);

        AtomicLong bytesDone = new AtomicLong();
        AtomicLong hashedTotal = new AtomicLong();
        AtomicLong spBytesDownloaded = new AtomicLong();

        // ── 1. Hash LOCAL files (reusing previous hashes when !fullRehash; compute QuickXorHash when matching SharePoint sizes & OfficeContentHash for Office ZIPs)
        Map<Long, String> localQuickXorById = new ConcurrentHashMap<>();
        List<HashCandidate> localToStream = new ArrayList<>();
        if (!fullRehash) {
            List<Object[]> reuseUpdates = new ArrayList<>();
            for (HashCandidate c : localCandidates) {
                if (cancelled.get()) return new HashingStats(0L, 0L);
                boolean needQxh = sharePointSizes.contains(c.sizeBytes());
                boolean needOffice = CleaningOfficeContentHash.isOfficeZipExtension(c.extension());
                if (c.realPath() != null && c.modifiedAt() != null && !needQxh) {
                    List<Map<String, Object>> prev = jdbcTemplate.queryForList("""
                            SELECT f.sha256, f.office_content_hash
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
                            """, c.realPath(), c.sizeBytes(), Timestamp.from(c.modifiedAt()),
                            scanId, CleaningModels.ALGORITHM_VERSION);
                    if (!prev.isEmpty() && (!needOffice || prev.get(0).get("OFFICE_CONTENT_HASH") != null)) {
                        reuseUpdates.add(new Object[]{prev.get(0).get("SHA256"), prev.get(0).get("OFFICE_CONTENT_HASH"), c.id()});
                        bytesDone.addAndGet(c.sizeBytes());
                        hashedTotal.incrementAndGet();
                        continue;
                    }
                }
                localToStream.add(c);
            }
            if (!reuseUpdates.isEmpty()) {
                txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                        "UPDATE cleaning_files SET sha256 = ?, office_content_hash = ? WHERE id = ?", reuseUpdates));
                updatePhaseDone(scanId, bytesDone.get());
            }
        } else {
            localToStream.addAll(localCandidates);
        }

        if (!localToStream.isEmpty()) {
            int threads = Math.min(properties.getConcurrency(), Math.max(1, localToStream.size()));
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "cleaning-hash");
                t.setDaemon(true);
                return t;
            });
            ConcurrentLinkedQueue<Object[]> hashUpdates = new ConcurrentLinkedQueue<>();
            ConcurrentLinkedQueue<Object[]> issueUpdates = new ConcurrentLinkedQueue<>();
            try {
                List<Future<?>> futures = new ArrayList<>(localToStream.size());
                for (HashCandidate c : localToStream) {
                    futures.add(pool.submit(() -> {
                        if (cancelled.get()) return;
                        Path p = Path.of(c.realPath());
                        try {
                            BasicFileAttributes before = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                            boolean computeQxh = sharePointSizes.contains(c.sizeBytes());
                            String[] qxhOut = new String[1];
                            String sha = computeSha256AndOptionalQuickXor(p, computeQxh, qxhOut, cancelled, bytesRead -> {
                                long done = bytesDone.addAndGet(bytesRead);
                                if (done % (4L * 1024 * 1024) < HASH_BUFFER_SIZE) updatePhaseDone(scanId, done);
                            });
                            if (sha == null || cancelled.get()) return;
                            String officeHash = null;
                            if (CleaningOfficeContentHash.isOfficeZipExtension(c.extension())) {
                                try (InputStream in = localSource.openStream(p)) {
                                    officeHash = CleaningOfficeContentHash.computeHex(in);
                                }
                            }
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
                            if (qxhOut[0] != null) localQuickXorById.put(c.id(), qxhOut[0]);
                            hashUpdates.add(new Object[]{sha, qxhOut[0], officeHash, c.id()});
                            hashedTotal.incrementAndGet();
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
                    // Écrit au fil de l'eau : la mémoire reste bornée et un arrêt brutal ne perd qu'un lot.
                    if (hashUpdates.size() >= INSERT_BATCH_SIZE) flushHashUpdates(hashUpdates);
                }
            } finally {
                pool.shutdownNow();
            }

            flushHashUpdates(hashUpdates);
            if (!issueUpdates.isEmpty()) {
                List<Object[]> batch = new ArrayList<>(issueUpdates);
                txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                        "UPDATE cleaning_files SET sha256 = NULL, issue = ?, suggestion = ?, reason = ? WHERE id = ?", batch));
            }
        }

        // ── 2. Confirm SHAREPOINT candidates via streaming SHA-256 (L3-4) & Office content hash (L3-5)
        // NEVER assign REMOVE_CANDIDATE on quickXorHash alone! Only download candidates that match
        // (size, quickXorHash) with another file, lack quickXorHash on a shared size, or are Office ZIPs.
        if (!spCandidatesAll.isEmpty() && !cancelled.get()) {
            // Count occurrences of (size + "|" + quickXorHash) across BOTH local & SharePoint files
            Map<String, Integer> sizeQxhCounts = new HashMap<>();
            for (HashCandidate c : localCandidates) {
                String qx = localQuickXorById.get(c.id());
                if (qx != null) sizeQxhCounts.merge(c.sizeBytes() + "|" + qx, 1, Integer::sum);
            }
            for (HashCandidate c : spCandidatesAll) {
                if (c.quickXorHash() != null) sizeQxhCounts.merge(c.sizeBytes() + "|" + c.quickXorHash(), 1, Integer::sum);
            }

            List<HashCandidate> spToDownload = new ArrayList<>();
            for (HashCandidate c : spCandidatesAll) {
                boolean qxhMatch = c.quickXorHash() != null && sizeQxhCounts.getOrDefault(c.sizeBytes() + "|" + c.quickXorHash(), 0) >= 2;
                boolean noQxhSharedSize = c.quickXorHash() == null && sharedSizes.contains(c.sizeBytes());
                boolean officeZip = CleaningOfficeContentHash.isOfficeZipExtension(c.extension());
                if (qxhMatch || noQxhSharedSize || officeZip) {
                    spToDownload.add(c);
                }
            }

            // Téléchargements en parallèle, bornés par spectra.cleaning.sharepoint.concurrency (comme les
            // étiquettes de rétention) : Graph limite le débit par application, d'où une borne basse par défaut.
            ConcurrentLinkedQueue<Object[]> spUpdates = new ConcurrentLinkedQueue<>();
            int spThreads = Math.min(properties.getSharepoint().getConcurrency(), Math.max(1, spToDownload.size()));
            ExecutorService spPool = Executors.newFixedThreadPool(spThreads, r -> {
                Thread t = new Thread(r, "cleaning-sp-download");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> spFutures = new ArrayList<>(spToDownload.size());
                for (HashCandidate c : spToDownload) {
                    spFutures.add(spPool.submit(() -> {
                        if (cancelled.get()) return;
                        CleaningScanFolderEntity folder = folderById.get(c.folderId());
                        if (folder == null || c.externalId() == null || !c.externalId().contains(":")) return;

                        // Reuse previous SharePoint hash if (external_id, size_bytes, etag, modified_at) unchanged (§4.16.7)
                        if (!fullRehash && c.etag() != null && c.modifiedAt() != null) {
                            List<Map<String, Object>> prev = jdbcTemplate.queryForList("""
                                    SELECT f.sha256, f.office_content_hash
                                    FROM cleaning_files f
                                    JOIN cleaning_scans s ON s.id = f.scan_id
                                    WHERE f.external_id = ? AND f.size_bytes = ? AND f.etag = ? AND f.modified_at = ?
                                      AND f.sha256 IS NOT NULL AND f.scan_id <> ? AND s.algorithm_version = ?
                                    ORDER BY f.id DESC LIMIT 1
                                    """, c.externalId(), c.sizeBytes(), c.etag(), Timestamp.from(c.modifiedAt()),
                                    scanId, CleaningModels.ALGORITHM_VERSION);
                            if (!prev.isEmpty()) {
                                spUpdates.add(new Object[]{prev.get(0).get("SHA256"), prev.get(0).get("OFFICE_CONTENT_HASH"), c.id()});
                                hashedTotal.incrementAndGet();
                                return;
                            }
                        }

                        int sep = c.externalId().indexOf(':');
                        String driveId = c.externalId().substring(0, sep);
                        String itemId = c.externalId().substring(sep + 1);
                        try {
                            boolean officeZip = CleaningOfficeContentHash.isOfficeZipExtension(c.extension());
                            String sha;
                            String officeHash = null;
                            try (InputStream in = sharePointSource.openSharePointStream(folder.getConnectionId(), driveId, itemId)) {
                                if (officeZip && c.sizeBytes() <= (long) properties.getMaxExtractionSizeMb() * 1024L * 1024L) {
                                    // Read bounded Office ZIP in memory (ZERO temp files on disk!) to compute both SHA-256 and office_content_hash
                                    byte[] bytes = in.readAllBytes();
                                    spBytesDownloaded.addAndGet(bytes.length);
                                    bytesDone.addAndGet(bytes.length);
                                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                                    sha = HexFormat.of().formatHex(md.digest(bytes));
                                    officeHash = CleaningOfficeContentHash.computeHex(bytes);
                                } else {
                                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                                    byte[] buf = new byte[HASH_BUFFER_SIZE];
                                    int n;
                                    while ((n = in.read(buf)) != -1) {
                                        if (cancelled.get()) break;
                                        md.update(buf, 0, n);
                                        spBytesDownloaded.addAndGet(n);
                                        bytesDone.addAndGet(n);
                                    }
                                    if (cancelled.get()) return;
                                    sha = HexFormat.of().formatHex(md.digest());
                                }
                            }
                            spUpdates.add(new Object[]{sha, officeHash, c.id()});
                            hashedTotal.incrementAndGet();
                            updatePhaseDone(scanId, bytesDone.get());
                        } catch (Exception e) {
                            totalFailed.incrementAndGet();
                        }
                    }));
                }
                for (Future<?> f : spFutures) {
                    try { f.get(); } catch (ExecutionException ignored) {}
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            } finally {
                spPool.shutdownNow();
            }
            if (!spUpdates.isEmpty()) {
                List<Object[]> spBatch = new ArrayList<>(spUpdates);
                txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                        "UPDATE cleaning_files SET sha256 = ?, office_content_hash = ? WHERE id = ?", spBatch));
            }
        }

        updatePhaseDone(scanId, bytesDone.get());
        return new HashingStats(hashedTotal.get(), spBytesDownloaded.get());
    }

    private void flushHashUpdates(ConcurrentLinkedQueue<Object[]> queue) {
        List<Object[]> batch = new ArrayList<>(INSERT_BATCH_SIZE);
        Object[] next;
        while ((next = queue.poll()) != null) {
            batch.add(next);
            if (batch.size() >= INSERT_BATCH_SIZE) {
                writeHashBatch(batch);
                batch = new ArrayList<>(INSERT_BATCH_SIZE);
            }
        }
        if (!batch.isEmpty()) writeHashBatch(batch);
    }

    private void writeHashBatch(List<Object[]> batch) {
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                "UPDATE cleaning_files SET sha256 = ?, quick_xor_hash = COALESCE(?, quick_xor_hash), office_content_hash = ? WHERE id = ?", batch));
    }

    private CleaningDtos.ScanSummary runPlanningPhase(
            String scanId,
            List<CleaningScanFolderEntity> folders,
            HashingStats hashingStats,
            CleaningTextService.TextPhaseStats textStats,
            CleaningVersionService.VersionsPhaseStats versionStats,
            long spSkippedShortcuts,
            long spSkippedOneNote,
            List<CleaningDtos.DuplicateMountWarning> duplicateMountWarnings,
            List<String> absorbedFolders,
            List<String> incompleteFolders,
            boolean maxFilesReached,
            long durationMs,
            AtomicBoolean cancelled) {

        Map<Long, CleaningScanFolderEntity> folderById = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folders) folderById.put(f.getId(), f);

        // Synced OneDrive + SharePoint folder pairs MUST block REMOVE_CANDIDATE between them (L3-6)
        Set<String> syncedFolderPairs = CleaningRemovalGuard.syncedFolderPairs(duplicateMountWarnings);
        CleaningRemovalGuard guard = new CleaningRemovalGuard(folderById, syncedFolderPairs, sharePointSource);

        // Nombre de groupes exacts (SHA-256 présent au moins 2 fois, y compris NO_TEXT / TEXT_TOO_SHORT :
        // la copie exacte prime, §4.7 et §4.12.7), pour la progression de la phase.
        long groupCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT sha256
                    FROM cleaning_files
                    WHERE scan_id = ? AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT')) AND sha256 IS NOT NULL
                    GROUP BY sha256
                    HAVING COUNT(*) > 1
                ) g
                """, Long.class, scanId);
        // Compteurs modifiés depuis le rappel de forEachExactGroup.
        final class PlanTotals {
            long exactGroups;
            long acrossFolderGroups;
            long hardLinkFiles;
            long blockedCopies;
        }
        PlanTotals totals = new PlanTotals();

        Map<Long, Long> removableByFolder = new HashMap<>();
        Map<Long, Long> reclaimableByFolder = new HashMap<>();
        Map<String, long[]> overlapAcc = new HashMap<>(); // "minId:maxId" -> [groups, copies, reclaimableBytes]

        List<Object[]> planUpdates = new ArrayList<>(INSERT_BATCH_SIZE);

        // Passe 1 : repère les copies SharePoint dont il faut lire l'étiquette de rétention, puis les lit
        // en parallèle (borné), au lieu d'un appel Graph séquentiel par copie pendant la passe 2.
        List<CleaningRemovalGuard.LabelRequest> labelRequests = new ArrayList<>();
        forEachExactGroup(scanId, members -> {
            List<PlanMember> ordered = new ArrayList<>(members);
            ordered.sort((a, b) -> compareForReference(a, b, folderById));
            PlanMember ref = ordered.get(0);
            Set<String> keys = new HashSet<>();
            if (ref.fileKey() != null) keys.add(ref.fileKey());
            for (int i = 1; i < ordered.size(); i++) {
                PlanMember m = ordered.get(i);
                if (m.fileKey() != null && !keys.add(m.fileKey())) continue;
                if (guard.needsLabelLookup(ref.folderId(), m.id(), m.folderId(), null)) {
                    labelRequests.add(new CleaningRemovalGuard.LabelRequest(m.id(), m.folderId(), m.externalId()));
                }
            }
            return !cancelled.get();
        });
        long planningTotal = groupCount + labelRequests.size();
        updateScanState(scanId, CleaningModels.ScanStatus.RUNNING, CleaningModels.ScanPhase.PLANNING, 0L, planningTotal, null);
        guard.prefetchLabels(labelRequests, properties.getSharepoint().getConcurrency(), cancelled::get, done -> {
            if (done % 50 == 0) updatePhaseDone(scanId, done);
        });
        if (cancelled.get()) return null;

        // Passe 2 : une seule lecture des membres, triée par empreinte, au lieu d'une requête par groupe.
        long labelsDone = labelRequests.size();
        long[] groupsDone = {0L};
        forEachExactGroup(scanId, members -> {

            // Sort members deterministically according to §4.4 reference selection order
            List<PlanMember> ordered = new ArrayList<>(members);
            ordered.sort((a, b) -> compareForReference(a, b, folderById));
            PlanMember ref = ordered.get(0);
            String refReason = determineWinningRule(ref, ordered.get(1), folderById);

            // Count distinct physical contents (hard links sharing fileKey count once)
            Set<String> seenFileKeys = new HashSet<>();
            if (ref.fileKey() != null) seenFileKeys.add(ref.fileKey());
            List<PlanMember> physicalCopies = new ArrayList<>();
            List<PlanMember> hardLinks = new ArrayList<>();
            List<PlanMember> blockedSyncedCopies = new ArrayList<>();
            List<PlanMember> blockedRetentionCopies = new ArrayList<>();

            for (int i = 1; i < ordered.size(); i++) {
                PlanMember m = ordered.get(i);
                if (m.fileKey() != null && !seenFileKeys.add(m.fileKey())) {
                    hardLinks.add(m);
                    continue;
                }
                String blocked = guard.blockingReason(ref.folderId(), m.id(), m.folderId(), m.externalId(), null);
                if (CleaningRemovalGuard.REASON_SYNCED.equals(blocked)) {
                    blockedSyncedCopies.add(m);
                    continue;
                }
                if (CleaningRemovalGuard.REASON_RETENTION.equals(blocked)) {
                    blockedRetentionCopies.add(m);
                    continue;
                }
                physicalCopies.add(m);
            }

            long groupReclaimable = 0L;
            for (PlanMember copy : physicalCopies) groupReclaimable += copy.sizeBytes();
            int groupSize = ordered.size();
            totals.exactGroups++;
            totals.hardLinkFiles += hardLinks.size();
            totals.blockedCopies += blockedSyncedCopies.size() + blockedRetentionCopies.size();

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
            for (PlanMember sc : blockedSyncedCopies) {
                planUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(),
                        "SYNCED_ONEDRIVE_LIBRARY",
                        ref.id(),
                        CleaningModels.ChoiceSource.RULE.name(),
                        groupSize,
                        0L,
                        sc.id()
                });
            }
            for (PlanMember rc : blockedRetentionCopies) {
                planUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(),
                        "RETENTION_LABEL",
                        ref.id(),
                        CleaningModels.ChoiceSource.RULE.name(),
                        groupSize,
                        0L,
                        rc.id()
                });
            }

            if (planUpdates.size() >= INSERT_BATCH_SIZE) {
                flushPlanUpdates(planUpdates);
            }

            // Across-folders stats & pairwise folder overlaps
            Set<Long> distinctFolderIds = new LinkedHashSet<>();
            for (PlanMember m : ordered) distinctFolderIds.add(m.folderId());
            if (distinctFolderIds.size() > 1) {
                totals.acrossFolderGroups++;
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
            groupsDone[0]++;
            if (groupsDone[0] % 500 == 0) updatePhaseDone(scanId, labelsDone + groupsDone[0]);
            return !cancelled.get();
        });
        flushPlanUpdates(planUpdates);
        txTemplate.executeWithoutResult(st -> guard.persistFetchedLabels(jdbcTemplate));

        // L3-5: Detect SAME_OFFICE_CONTENT relations (different binary sha256, identical office_content_hash -> REVIEW, NEVER REMOVE_CANDIDATE)
        long sameOfficeContentGroups = detectSameOfficeContent(scanId, folderById);

        // Liens GED déjà marqués avant la phase VERSIONS : les empreintes n'ont pas changé depuis.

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

        // P2 (§6): Apply saved human decisions across scans (unchanged real_path + sha256) and flag changed files
        CleaningDecisionService.CarryOverStats carryStats = decisionService.applySavedDecisions(scanId, folderById, syncedFolderPairs);
        // Recompute exact-group reclaimable & archive totals after decision carry-over
        long finalExactRemovable = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND suggestion = 'REMOVE_CANDIDATE'", Long.class, scanId);
        long finalTotalReclaimable = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(reclaimable_bytes), 0) FROM cleaning_files WHERE scan_id = ?", Long.class, scanId);
        long finalArchiveCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND suggestion = 'TO_ARCHIVE'", Long.class, scanId);
        long finalArchiveBytes = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(size_bytes), 0) FROM cleaning_files WHERE scan_id = ? AND suggestion = 'TO_ARCHIVE'", Long.class, scanId);
        long finalPendingFamilies = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_version_families WHERE scan_id = ? AND user_status = 'PENDING'", Long.class, scanId);

        long emptyCount = issueCounts.getOrDefault(CleaningModels.FileIssue.EMPTY.name(), 0L);
        long tempCount = issueCounts.getOrDefault(CleaningModels.FileIssue.TEMPORARY.name(), 0L);
        long reviewCount = textStats.sameTextGroups() + sameOfficeContentGroups + textStats.nearCopyGroups()
                + totals.hardLinkFiles + totals.blockedCopies + emptyCount + tempCount;

        // Répartition local / SharePoint recalculée après la reprise des décisions, comme le total.
        long[] finalSplit = {0L, 0L};
        jdbcTemplate.query("""
                SELECT sf.source_type, COALESCE(SUM(f.size_bytes), 0)
                FROM cleaning_files f
                JOIN cleaning_scan_folders sf ON sf.id = f.folder_id
                WHERE f.scan_id = ? AND f.suggestion = 'REMOVE_CANDIDATE'
                GROUP BY sf.source_type
                """, rs -> {
            if (CleaningModels.SourceType.SHAREPOINT.name().equals(rs.getString(1))) finalSplit[1] += rs.getLong(2);
            else finalSplit[0] += rs.getLong(2);
        }, scanId);

        long[] nativeStats = computeNativeVersionStats(scanId);

        return new CleaningDtos.ScanSummary(
                totalFiles, totalBytes, hashingStats.hashedFiles(),
                totals.exactGroups, finalExactRemovable, finalTotalReclaimable,
                finalSplit[0], finalSplit[1],
                totals.acrossFolderGroups, totals.hardLinkFiles,
                textStats.textComparedFiles(), textStats.sameTextGroups(), sameOfficeContentGroups, textStats.nearCopyGroups(),
                textStats.differentValuesAlerts(), reviewCount,
                versionStats.totalFamilies(), versionStats.established(), versionStats.probable(),
                versionStats.unknown(), finalPendingFamilies, finalArchiveCount, finalArchiveBytes, versionStats.oldVersionsInGed(),
                spSkippedShortcuts, spSkippedOneNote, hashingStats.sharePointBytesDownloaded(),
                issueCounts, folderSummaries, overlaps,
                duplicateMountWarnings, absorbedFolders, incompleteFolders,
                maxFilesReached, durationMs, CleaningModels.ALGORITHM_VERSION,
                carryStats.decisionsCarriedOver(), carryStats.decisionsNeedingReview(), carryStats.validatedFiles(),
                nativeStats[0], nativeStats[1], nativeStats[2]);
    }

    /**
     * Versions natives SharePoint (§4.16.5, lues pour les membres de familles) :
     * [fichiers avec au moins une version antérieure, volume des versions antérieures, fichiers au-delà du seuil d'alerte].
     */
    long[] computeNativeVersionStats(String scanId) {
        int threshold = properties.getSharepoint().getVersionAlertThreshold();
        Map<String, Object> row = jdbcTemplate.queryForMap("""
                SELECT COUNT(CASE WHEN native_version_count > 1 THEN 1 END) AS versioned,
                       COALESCE(SUM(native_versions_bytes), 0) AS bytes,
                       COUNT(CASE WHEN ? > 0 AND native_version_count >= ? THEN 1 END) AS alerts
                FROM cleaning_files
                WHERE scan_id = ? AND native_version_count IS NOT NULL
                """, threshold, threshold, scanId);
        return new long[]{
                ((Number) row.get("VERSIONED")).longValue(),
                ((Number) row.get("BYTES")).longValue(),
                ((Number) row.get("ALERTS")).longValue()};
    }

    /**
     * Parcourt les groupes de copies exactes en une seule requête triée par empreinte (au lieu d'une
     * requête par groupe). Le rappel reçoit les membres d'un groupe (au moins 2) et renvoie {@code false}
     * pour arrêter le parcours.
     */
    private void forEachExactGroup(String scanId, java.util.function.Predicate<List<PlanMember>> handler) {
        List<PlanMember> current = new ArrayList<>();
        String[] currentSha = {null};
        boolean[] stopped = {false};
        jdbcTemplate.query("""
                SELECT id, folder_id, relative_path, file_name_lower, size_bytes, modified_at, file_key, external_id, sha256
                FROM cleaning_files
                WHERE scan_id = ? AND sha256 IS NOT NULL AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                ORDER BY sha256 ASC, id ASC
                """, rs -> {
            if (stopped[0]) return;
            String sha = rs.getString(9);
            if (!sha.equals(currentSha[0])) {
                if (current.size() >= 2 && !handler.test(List.copyOf(current))) {
                    stopped[0] = true;
                    return;
                }
                current.clear();
                currentSha[0] = sha;
            }
            Timestamp ts = rs.getTimestamp(6);
            current.add(new PlanMember(rs.getLong(1), rs.getLong(2), rs.getString(3),
                    rs.getString(4), rs.getLong(5), ts != null ? ts.toInstant() : null,
                    rs.getString(7), rs.getString(8)));
        }, scanId);
        if (!stopped[0] && current.size() >= 2) handler.test(List.copyOf(current));
    }

    private long detectSameOfficeContent(String scanId, Map<Long, CleaningScanFolderEntity> folderById) {
        List<Object[]> relInserts = new ArrayList<>();
        List<Object[]> reviewUpdates = new ArrayList<>();
        long[] groups = {0L};

        // Une seule lecture triée par empreinte Office, au lieu d'une requête par empreinte partagée.
        java.util.function.Consumer<List<PlanMember>> planGroup = groupRows -> {
            List<PlanMember> rows = new ArrayList<>(groupRows);
            // One canonical representative per distinct binary sha256
            Map<String, PlanMember> bySha = new LinkedHashMap<>();
            rows.sort((a, b) -> compareForReference(a, b, folderById));
            for (PlanMember m : rows) {
                String key = m.externalId() != null ? m.externalId() : ("id:" + m.id());
                bySha.putIfAbsent(key, m);
            }
            if (bySha.size() < 2) return;
            List<PlanMember> reps = new ArrayList<>(bySha.values());
            PlanMember ref = reps.get(0);
            groups[0]++;
            reviewUpdates.add(new Object[]{CleaningModels.Suggestion.REVIEW.name(), CleaningModels.RelationType.SAME_OFFICE_CONTENT.name(), ref.id()});
            for (int i = 1; i < reps.size(); i++) {
                PlanMember other = reps.get(i);
                relInserts.add(new Object[]{scanId, ref.id(), other.id(), CleaningModels.RelationType.SAME_OFFICE_CONTENT.name(), 1.0d, false});
                reviewUpdates.add(new Object[]{CleaningModels.Suggestion.REVIEW.name(), CleaningModels.RelationType.SAME_OFFICE_CONTENT.name(), other.id()});
            }
        };
        List<PlanMember> current = new ArrayList<>();
        String[] currentHash = {null};
        jdbcTemplate.query("""
                SELECT id, folder_id, relative_path, file_name_lower, size_bytes, modified_at, file_key, sha256, office_content_hash
                FROM cleaning_files
                WHERE scan_id = ? AND office_content_hash IS NOT NULL
                ORDER BY office_content_hash ASC, id ASC
                """, rs -> {
            String oh = rs.getString(9);
            if (!oh.equals(currentHash[0])) {
                if (current.size() >= 2) planGroup.accept(List.copyOf(current));
                current.clear();
                currentHash[0] = oh;
            }
            Timestamp ts = rs.getTimestamp(6);
            current.add(new PlanMember(rs.getLong(1), rs.getLong(2), rs.getString(3),
                    rs.getString(4), rs.getLong(5), ts != null ? ts.toInstant() : null,
                    rs.getString(7), rs.getString(8))); // externalId porte ici le sha256, pour dédoublonner
        }, scanId);
        if (current.size() >= 2) planGroup.accept(List.copyOf(current));
        if (!relInserts.isEmpty()) {
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                    INSERT INTO cleaning_relations (scan_id, reference_file_id, file_id, relation_type, score, different_values)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, relInserts));
        }
        if (!reviewUpdates.isEmpty()) {
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                    UPDATE cleaning_files SET suggestion = ?, reason = ? WHERE id = ? AND suggestion = 'NO_ACTION'
                    """, reviewUpdates));
        }
        return groups[0];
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
        Map<Long, Set<String>> samplePathSize = new HashMap<>();
        for (CleaningScanFolderEntity f : folders) {
            if (f.getFilesSeen() == 0) continue;
            Set<String> fps = new HashSet<>();
            Set<String> ps = new HashSet<>();
            jdbcTemplate.query("""
                    SELECT relative_path_lower, size_bytes, modified_at
                    FROM cleaning_files
                    WHERE scan_id = ? AND folder_id = ?
                    ORDER BY id ASC
                    LIMIT 2000
                    """, rs -> {
                Timestamp ts = rs.getTimestamp(3);
                String rel = rs.getString(1);
                long sz = rs.getLong(2);
                fps.add(rel + "|" + sz + "|" + (ts != null ? ts.getTime() : 0L));
                ps.add(rel + "|" + sz);
            }, scanId, f.getId());
            if (!fps.isEmpty()) {
                sampleFingerprints.put(f.getId(), fps);
                samplePathSize.put(f.getId(), ps);
            }
        }
        for (int i = 0; i < folders.size(); i++) {
            for (int j = i + 1; j < folders.size(); j++) {
                CleaningScanFolderEntity a = folders.get(i);
                CleaningScanFolderEntity b = folders.get(j);
                boolean crossSource = a.getSourceType() != b.getSourceType();
                Set<String> fa = crossSource ? samplePathSize.get(a.getId()) : sampleFingerprints.get(a.getId());
                Set<String> fb = crossSource ? samplePathSize.get(b.getId()) : sampleFingerprints.get(b.getId());
                if (fa == null || fb == null || fa.isEmpty() || fb.isEmpty()) continue;
                long inter = fa.stream().filter(fb::contains).count();
                double ratio = (double) inter / Math.min(fa.size(), fb.size());
                double threshold = crossSource ? 0.85 : 0.90;
                if (ratio >= threshold) {
                    warnings.add(new CleaningDtos.DuplicateMountWarning(
                            a.getId(), a.getLabel(), b.getId(), b.getLabel(),
                            Math.round(ratio * 100.0) / 100.0, crossSource));
                }
            }
        }
        return warnings;
    }

    private record PlanMember(long id, long folderId, String relativePath, String fileName,
                              long sizeBytes, Instant modifiedAt, String fileKey, String externalId) {}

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

    private String computeSha256AndOptionalQuickXor(Path file, boolean computeQxh, String[] qxhOut,
                                                    AtomicBoolean cancelled, java.util.function.LongConsumer onChunk) throws IOException {
        try (InputStream in = localSource.openStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            CleaningQuickXorHash qxh = computeQxh ? new CleaningQuickXorHash() : null;
            byte[] buf = new byte[HASH_BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (cancelled.get()) return null;
                md.update(buf, 0, n);
                if (qxh != null) qxh.update(buf, 0, n);
                onChunk.accept(n);
            }
            if (qxh != null) qxhOut[0] = qxh.digestBase64();
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private CleaningModels.FileIssue classifySharePointWithoutReading(
            SharePointCleaningSource.SharePointWalkedFile spf, List<PathMatcher> tempMatchers) {
        if (spf.sizeBytes() == 0L) return CleaningModels.FileIssue.EMPTY;
        Path namePath = Path.of(spf.fileName());
        for (PathMatcher m : tempMatchers) {
            if (m.matches(namePath)) return CleaningModels.FileIssue.TEMPORARY;
        }
        return null;
    }

    private void flushSharePointFileInserts(List<Object[]> buffer) {
        if (buffer.isEmpty()) return;
        List<Object[]> batch = new ArrayList<>(buffer);
        buffer.clear();
        txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                INSERT INTO cleaning_files (
                    scan_id, folder_id, relative_path, real_path, file_name_lower, relative_path_lower,
                    extension, size_bytes, modified_at, file_key, external_id, quick_xor_hash,
                    web_url, etag, issue, suggestion, reason, choice_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, batch));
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
