package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Lot 4 (L4-1, L4-2) — Corrections des propositions de nettoyage :
 * - Modifier un groupe (changer la référence, tout garder, revenir à la règle)
 * - Modifier l'ordre des dossiers privilégiés (en préservant les choix manuels USER)
 * - Actions en masse par critère (synchrones <= 1 000, asynchrones > 1 000, tout-ou-rien)
 * - Annulation atomique complète par undoToken (jusqu'à 10 000+ éléments).
 */
@Service
public class CleaningCorrectionService {

    private static final Logger log = LoggerFactory.getLogger(CleaningCorrectionService.class);
    public static final int ASYNC_BULK_THRESHOLD = 1_000;
    private static final int BATCH_SIZE = 1_000;
    private static final int MAX_UNDO_PER_SCAN = 20;

    private static final Pattern COPY_MARKER_PATTERN = Pattern.compile(
            "(?i)(?:^|[\\s_\\-.])(?:copie|copy)(?:$|[\\s_\\-.0-9])|\\(\\d+\\)(?=\\.[^.]+$|$)");

    public static class CountMismatchException extends RuntimeException {
        private final long actualCount;
        private final long expectedCount;

        public CountMismatchException(long actualCount, long expectedCount) {
            super("Le nombre d'éléments concernés a changé (" + actualCount + " au lieu de " + expectedCount + "). Veuillez confirmer à nouveau.");
            this.actualCount = actualCount;
            this.expectedCount = expectedCount;
        }

        public long getActualCount() { return actualCount; }
        public long getExpectedCount() { return expectedCount; }
    }

    private record FileSnapshot(
            long id,
            String suggestion,
            String reason,
            Long referenceFileId,
            String choiceSource,
            long reclaimableBytes
    ) {}

    private record UndoSnapshot(
            String token,
            String scanId,
            List<FileSnapshot> files,
            Map<Long, Integer> previousFolderRanks,
            CleaningDecisionService.ExactGroupDecisionSnapshot decisions
    ) {}

    private static final class BulkJobState {
        final String jobId = UUID.randomUUID().toString();
        final String scanId;
        final String action;
        volatile String status = "PENDING";
        volatile long processed = 0;
        volatile long total = 0;
        volatile String undoToken;
        volatile long reclaimableBytes;
        volatile long exactCopiesRemovable;
        volatile String error;
        volatile long finishedAtMillis;

        BulkJobState(String scanId, String action, long total) {
            this.scanId = scanId;
            this.action = action;
            this.total = total;
        }

        CleaningDtos.BulkJobStatus snapshot() {
            return new CleaningDtos.BulkJobStatus(jobId, scanId, action, status, processed, total,
                    undoToken, reclaimableBytes, exactCopiesRemovable, error);
        }
    }

    private final CleaningScanRepository scanRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final CleaningQueryService queryService;
    private final CleaningDecisionService decisionService;
    private final SharePointCleaningSource sharePointSource;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper mapper;

    private final Map<String, BulkJobState> bulkJobs = new ConcurrentHashMap<>();
    /** Une seule correction à la fois par analyse : lignes, décisions et résumé restent cohérents. */
    private final Map<String, ReentrantLock> scanLocks = new ConcurrentHashMap<>();
    private static final long FINISHED_JOB_RETENTION_MS = 60L * 60L * 1000L;
    private final ExecutorService bulkExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "cleaning-bulk");
        t.setDaemon(true);
        return t;
    });

    public CleaningCorrectionService(CleaningScanRepository scanRepo,
                                     CleaningScanFolderRepository folderRepo,
                                     CleaningQueryService queryService,
                                     CleaningDecisionService decisionService,
                                     SharePointCleaningSource sharePointSource,
                                     JdbcTemplate jdbcTemplate,
                                     PlatformTransactionManager txManager) {
        this.scanRepo = scanRepo;
        this.folderRepo = folderRepo;
        this.queryService = queryService;
        this.decisionService = decisionService;
        this.sharePointSource = sharePointSource;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    // ── L4-1: Single group correction ────────────────────────────────────────

    public CleaningDtos.CorrectionResult patchGroup(String scanId, String sha256, CleaningDtos.GroupPatchRequest req) {
        return patchGroup(scanId, sha256, req, "api");
    }

    public CleaningDtos.CorrectionResult patchGroup(String scanId, String sha256, CleaningDtos.GroupPatchRequest req, String actor) {
        return withScanLock(scanId, () -> doPatchGroup(scanId, sha256, req, actor));
    }

    private CleaningDtos.CorrectionResult doPatchGroup(String scanId, String sha256, CleaningDtos.GroupPatchRequest req, String actor) {
        requireEditableScan(scanId);
        if (req == null || req.action() == null || req.action().isBlank()) {
            throw new IllegalArgumentException("Une action est requise (SET_REFERENCE, KEEP_ALL, RESET_TO_RULE).");
        }
        String action = req.action().trim().toUpperCase(Locale.ROOT);
        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);

        List<GroupRow> rows = loadGroupRows(scanId, sha256);
        if (rows.size() < 2) {
            throw new NoSuchElementException("Groupe de copies exactes introuvable : " + sha256);
        }

        List<FileSnapshot> undoFiles = snapshotRows(rows);
        CleaningRemovalGuard guard = newGuard(scanId, folderById);
        List<Object[]> updates = computeGroupUpdates(rows, action, req.referenceFileId(), null, folderById, guard);
        if (updates.isEmpty()) {
            throw new IllegalArgumentException("Action ou fichier de référence invalide.");
        }

        CleaningDecisionService.ExactGroupDecisionSnapshot decisionsBefore =
                decisionService.snapshotExactGroupDecisions(scanId, List.of(sha256));
        txTemplate.executeWithoutResult(st -> {
            guard.persistFetchedLabels(jdbcTemplate);
            applyFileUpdatesBatched(updates);
        });
        decisionService.persistExactGroupDecision(scanId, sha256, action, actor);
        String token = recordUndo(scanId, undoFiles, null, decisionsBefore);
        long[] totals = recomputeAndSaveSummary(scanId);
        return new CleaningDtos.CorrectionResult(scanId, 1L, totals[0], totals[1], token);
    }

    // ── L4-2: Preferred folders (manual USER choices survive!) ───────────────

    public CleaningDtos.CorrectionResult updatePreferredFolders(String scanId, CleaningDtos.PreferredFoldersRequest req) {
        return withScanLock(scanId, () -> doUpdatePreferredFolders(scanId, req));
    }

    private CleaningDtos.CorrectionResult doUpdatePreferredFolders(String scanId, CleaningDtos.PreferredFoldersRequest req) {
        requireEditableScan(scanId);
        List<Long> preferredIds = req != null && req.preferredFolderIds() != null ? req.preferredFolderIds() : List.of();
        List<CleaningScanFolderEntity> folders = folderRepo.findByScanIdOrderByPositionAsc(scanId);
        Map<Long, Integer> prevRanks = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folders) prevRanks.put(f.getId(), f.getPreferredRank());

        Map<Long, CleaningScanFolderEntity> folderById = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folders) {
            int idx = preferredIds.indexOf(f.getId());
            f.setPreferredRank(idx >= 0 ? idx + 1 : null);
            folderById.put(f.getId(), f);
        }

        // Only recalculate groups whose reference has choice_source != 'USER'
        List<String> ruleShas = jdbcTemplate.queryForList("""
                SELECT sha256 FROM cleaning_files
                WHERE scan_id = ? AND group_size >= 2 AND id = reference_file_id
                  AND (choice_source IS NULL OR choice_source <> 'USER')
                """, String.class, scanId);

        List<FileSnapshot> undoFiles = new ArrayList<>();
        List<Object[]> allUpdates = new ArrayList<>();
        CleaningRemovalGuard guard = newGuard(scanId, folderById);
        for (int start = 0; start < ruleShas.size(); start += BATCH_SIZE) {
            List<String> chunk = ruleShas.subList(start, Math.min(ruleShas.size(), start + BATCH_SIZE));
            Map<String, List<GroupRow>> bySha = loadGroupRowsBatch(scanId, chunk);
            for (String sha : chunk) {
                List<GroupRow> rows = bySha.get(sha);
                if (rows == null || rows.size() < 2) continue;
                undoFiles.addAll(snapshotRows(rows));
                allUpdates.addAll(computeGroupUpdates(rows, "RESET_TO_RULE", null, null, folderById, guard));
            }
        }

        txTemplate.executeWithoutResult(st -> {
            folderRepo.saveAll(folders);
            guard.persistFetchedLabels(jdbcTemplate);
            applyFileUpdatesBatched(allUpdates);
        });
        String token = recordUndo(scanId, undoFiles, prevRanks, null);
        long[] totals = recomputeAndSaveSummary(scanId);
        return new CleaningDtos.CorrectionResult(scanId, ruleShas.size(), totals[0], totals[1], token);
    }

    // ── L4-2: Bulk action (sync <= 1000, async > 1000, atomic) ───────────────

    public record BulkDispatchResult(boolean async, CleaningDtos.CorrectionResult syncResult, CleaningDtos.BulkJobStatus asyncJob) {}

    public BulkDispatchResult executeBulk(String scanId, CleaningDtos.BulkActionRequest req) {
        requireEditableScan(scanId);
        if (req == null || req.action() == null || req.action().isBlank()) {
            throw new IllegalArgumentException("Une action en masse est requise.");
        }
        String action = req.action().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("KEEP_ALL", "RESET_TO_RULE", "PREFER_FOLDER").contains(action)) {
            throw new IllegalArgumentException("Action en masse non reconnue : " + action);
        }
        if ("PREFER_FOLDER".equals(action) && req.preferredFolderId() == null) {
            throw new IllegalArgumentException("preferredFolderId est requis pour PREFER_FOLDER.");
        }

        List<String> targetShas = resolveMatchingGroupShas(scanId, req.criteria(), req.excludeSha256s());
        long actualCount = targetShas.size();
        if (req.expectedCount() != null && req.expectedCount() != actualCount) {
            throw new CountMismatchException(actualCount, req.expectedCount());
        }

        if (actualCount <= ASYNC_BULK_THRESHOLD) {
            CleaningDtos.CorrectionResult res = withScanLock(scanId,
                    () -> runBulkAtomic(scanId, action, req.preferredFolderId(), targetShas, null));
            return new BulkDispatchResult(false, res, null);
        }

        purgeFinishedBulkJobs();
        BulkJobState job = new BulkJobState(scanId, action, actualCount);
        bulkJobs.put(job.jobId, job);
        bulkExecutor.submit(() -> {
            job.status = "RUNNING";
            try {
                CleaningDtos.CorrectionResult res = withScanLock(scanId,
                        () -> runBulkAtomic(scanId, action, req.preferredFolderId(), targetShas, job));
                job.undoToken = res.undoToken();
                job.reclaimableBytes = res.reclaimableBytes();
                job.exactCopiesRemovable = res.exactCopiesRemovable();
                job.processed = res.affectedGroups();
                job.status = "COMPLETED";
            } catch (Exception e) {
                log.warn("Action en masse {} échouée : {}", job.jobId, e.getMessage());
                job.error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                job.status = "FAILED";
            } finally {
                job.finishedAtMillis = System.currentTimeMillis();
            }
        });
        return new BulkDispatchResult(true, null, job.snapshot());
    }

    public Optional<CleaningDtos.BulkJobStatus> getBulkJob(String jobId) {
        BulkJobState s = bulkJobs.get(jobId);
        return s != null ? Optional.of(s.snapshot()) : Optional.empty();
    }

    // ── Atomic Undo ──────────────────────────────────────────────────────────

    public CleaningDtos.CorrectionResult undo(String scanId, String undoToken) {
        return withScanLock(scanId, () -> doUndo(scanId, undoToken));
    }

    private CleaningDtos.CorrectionResult doUndo(String scanId, String undoToken) {
        requireEditableScan(scanId);
        UndoSnapshot found = takeUndo(scanId, undoToken);
        if (found == null) {
            throw new NoSuchElementException("Action d'annulation introuvable ou expirée : " + undoToken);
        }
        final UndoSnapshot snapshot = found;
        List<Object[]> restoreUpdates = new ArrayList<>(snapshot.files().size());
        for (FileSnapshot fs : snapshot.files()) {
            restoreUpdates.add(new Object[]{
                    fs.suggestion(), fs.reason(), fs.referenceFileId(), fs.choiceSource(), fs.reclaimableBytes(), fs.id()
            });
        }

        txTemplate.executeWithoutResult(st -> {
            if (snapshot.previousFolderRanks() != null) {
                List<CleaningScanFolderEntity> folders = folderRepo.findByScanIdOrderByPositionAsc(scanId);
                for (CleaningScanFolderEntity f : folders) {
                    if (snapshot.previousFolderRanks().containsKey(f.getId())) {
                        f.setPreferredRank(snapshot.previousFolderRanks().get(f.getId()));
                    }
                }
                folderRepo.saveAll(folders);
            }
            applyFileUpdatesBatched(restoreUpdates);
        });
        if (snapshot.decisions() != null) {
            decisionService.restoreExactGroupDecisions(snapshot.decisions());
        }

        long[] totals = recomputeAndSaveSummary(scanId);
        return new CleaningDtos.CorrectionResult(scanId, snapshot.files().size(), totals[0], totals[1], null);
    }

    // ── Internal batch execution ─────────────────────────────────────────────

    private CleaningDtos.CorrectionResult runBulkAtomic(
            String scanId, String action, Long preferredFolderId, List<String> targetShas, BulkJobState job) {
        if (targetShas.isEmpty()) {
            long[] totals = recomputeAndSaveSummary(scanId);
            return new CleaningDtos.CorrectionResult(scanId, 0, totals[0], totals[1], null);
        }

        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);
        CleaningRemovalGuard guard = newGuard(scanId, folderById);
        List<String> affectedShas = new ArrayList<>();

        // Fast bulk path: load all rows for targetShas in chunks using H2 = ANY(?)
        List<FileSnapshot> undoFiles = new ArrayList<>(targetShas.size() * 2);
        List<Object[]> allUpdates = new ArrayList<>(targetShas.size() * 2);
        long affectedGroups = 0L;

        for (int start = 0; start < targetShas.size(); start += BATCH_SIZE) {
            List<String> shaChunk = targetShas.subList(start, Math.min(targetShas.size(), start + BATCH_SIZE));
            Map<String, List<GroupRow>> bySha = loadGroupRowsBatch(scanId, shaChunk);
            for (String sha : shaChunk) {
                List<GroupRow> rows = bySha.get(sha);
                if (rows == null || rows.size() < 2) continue;

                // For PREFER_FOLDER, preserve manual USER choices!
                if ("PREFER_FOLDER".equals(action)) {
                    boolean hasUserChoice = rows.stream().anyMatch(r ->
                            Objects.equals(r.id(), r.referenceFileId()) && "USER".equals(r.choiceSource()));
                    if (hasUserChoice) continue;
                    boolean hasFolderMember = rows.stream().anyMatch(r -> r.folderId() == preferredFolderId);
                    if (!hasFolderMember) continue;
                }

                List<Object[]> groupUpdates = computeGroupUpdates(rows, action, null, preferredFolderId, folderById, guard);
                if (!groupUpdates.isEmpty()) {
                    undoFiles.addAll(snapshotRows(rows));
                    allUpdates.addAll(groupUpdates);
                    affectedShas.add(sha);
                    affectedGroups++;
                }
            }
            if (job != null) job.processed = Math.min(targetShas.size(), start + shaChunk.size());
        }

        // Les décisions humaines (KEEP_ALL, RESET_TO_RULE) sont enregistrées comme pour un groupe seul,
        // pour être reprises à l'analyse suivante. PREFER_FOLDER reste un choix de règle propre à l'analyse.
        boolean persistDecisions = !"PREFER_FOLDER".equals(action);
        CleaningDecisionService.ExactGroupDecisionSnapshot decisionsBefore = persistDecisions
                ? decisionService.snapshotExactGroupDecisions(scanId, affectedShas) : null;

        // Single atomic transaction (all-or-nothing) with batched JDBC updates!
        txTemplate.executeWithoutResult(st -> {
            guard.persistFetchedLabels(jdbcTemplate);
            applyFileUpdatesBatched(allUpdates);
        });
        if (persistDecisions) {
            decisionService.persistExactGroupDecisions(scanId, affectedShas, action, "api");
        }

        String token = recordUndo(scanId, undoFiles, null, decisionsBefore);
        long[] totals = recomputeAndSaveSummary(scanId);
        return new CleaningDtos.CorrectionResult(scanId, affectedGroups, totals[0], totals[1], token);
    }

    private List<String> resolveMatchingGroupShas(String scanId, CleaningDtos.BulkCriteria criteria, List<String> excludes) {
        Set<String> excludeSet = excludes != null ? new HashSet<>(excludes) : Set.of();

        if (criteria != null && criteria.sha256s() != null && !criteria.sha256s().isEmpty()) {
            List<String> out = new ArrayList<>();
            for (String sha : criteria.sha256s()) {
                if (sha != null && !excludeSet.contains(sha)) out.add(sha);
            }
            return out;
        }

        StringBuilder sql = new StringBuilder("""
                SELECT f.sha256 FROM cleaning_files f
                WHERE f.scan_id = ? AND f.group_size >= 2 AND f.id = f.reference_file_id
                """);
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        if (criteria != null) {
            if (criteria.folderId() != null) {
                sql.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256 AND m.folder_id = ?) ");
                params.add(criteria.folderId());
            }
            if (Boolean.TRUE.equals(criteria.across())) {
                sql.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256 AND m.folder_id <> f.folder_id) ");
            }
            if (criteria.q() != null && !criteria.q().isBlank()) {
                String like = "%" + criteria.q().trim().toLowerCase(Locale.ROOT)
                        .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                sql.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256"
                        + " AND (m.file_name_lower LIKE ? ESCAPE '\\' OR m.relative_path_lower LIKE ? ESCAPE '\\')) ");
                params.add(like);
                params.add(like);
            }
        }
        sql.append(" ORDER BY f.id ASC");

        List<String> found = jdbcTemplate.queryForList(sql.toString(), String.class, params.toArray());
        if (excludeSet.isEmpty()) return found;
        return found.stream().filter(s -> !excludeSet.contains(s)).toList();
    }

    private record GroupRow(
            long id, long folderId, String sha256, String relativePath, String fileNameLower,
            long sizeBytes, Instant modifiedAt, String fileKey,
            String suggestion, String reason, Long referenceFileId, String choiceSource, long reclaimableBytes,
            String externalId, String retentionLabel
    ) {}

    private List<GroupRow> loadGroupRows(String scanId, String sha256) {
        return jdbcTemplate.query("""
                SELECT id, folder_id, sha256, relative_path, file_name_lower, size_bytes, modified_at,
                       file_key, suggestion, reason, reference_file_id, choice_source, reclaimable_bytes,
                       external_id, retention_label
                FROM cleaning_files
                WHERE scan_id = ? AND sha256 = ? AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                ORDER BY id ASC
                """, (rs, i) -> mapGroupRow(rs), scanId, sha256);
    }

    private Map<String, List<GroupRow>> loadGroupRowsBatch(String scanId, List<String> shas) {
        Map<String, List<GroupRow>> map = new HashMap<>(shas.size());
        String[] arr = shas.toArray(String[]::new);
        jdbcTemplate.query("""
                SELECT id, folder_id, sha256, relative_path, file_name_lower, size_bytes, modified_at,
                       file_key, suggestion, reason, reference_file_id, choice_source, reclaimable_bytes,
                       external_id, retention_label
                FROM cleaning_files
                WHERE scan_id = ? AND sha256 = ANY(?) AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                ORDER BY id ASC
                """, rs -> {
            GroupRow row = mapGroupRow(rs);
            map.computeIfAbsent(row.sha256(), k -> new ArrayList<>(4)).add(row);
        }, scanId, (Object) arr);
        return map;
    }

    private static GroupRow mapGroupRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp ts = rs.getTimestamp("modified_at");
        long refRaw = rs.getLong("reference_file_id");
        Long refId = rs.wasNull() ? null : refRaw;
        return new GroupRow(
                rs.getLong("id"), rs.getLong("folder_id"), rs.getString("sha256"),
                rs.getString("relative_path"), rs.getString("file_name_lower"),
                rs.getLong("size_bytes"), ts != null ? ts.toInstant() : null,
                rs.getString("file_key"), rs.getString("suggestion"), rs.getString("reason"),
                refId, rs.getString("choice_source"), rs.getLong("reclaimable_bytes"),
                rs.getString("external_id"), rs.getString("retention_label"));
    }

    private List<Object[]> computeGroupUpdates(List<GroupRow> rows, String action, Long requestedRefId,
                                               Long preferredFolderId, Map<Long, CleaningScanFolderEntity> folderById,
                                               CleaningRemovalGuard guard) {
        List<Object[]> updates = new ArrayList<>(rows.size());
        switch (action) {
            case "KEEP_ALL" -> {
                GroupRow anchor = rows.stream()
                        .filter(r -> Objects.equals(r.id(), r.referenceFileId()))
                        .findFirst().orElse(rows.get(0));
                for (GroupRow r : rows) {
                    updates.add(new Object[]{
                            CleaningModels.Suggestion.KEEP.name(),
                            "USER_KEEP_ALL",
                            anchor.id(),
                            CleaningModels.ChoiceSource.USER.name(),
                            0L,
                            r.id()
                    });
                }
            }
            case "SET_REFERENCE" -> {
                if (requestedRefId == null) return List.of();
                GroupRow ref = rows.stream().filter(r -> r.id() == requestedRefId).findFirst().orElse(null);
                if (ref == null) return List.of();
                buildReferenceGroupUpdates(rows, ref, "USER_CHOICE", CleaningModels.ChoiceSource.USER.name(), updates, guard);
            }
            case "PREFER_FOLDER" -> {
                if (preferredFolderId == null) return List.of();
                List<GroupRow> inFolder = rows.stream()
                        .filter(r -> r.folderId() == preferredFolderId)
                        .sorted((a, b) -> compareForRule(a, b, folderById))
                        .toList();
                if (inFolder.isEmpty()) return List.of();
                buildReferenceGroupUpdates(rows, inFolder.get(0), "PREFERRED_FOLDER", CleaningModels.ChoiceSource.RULE.name(), updates, guard);
            }
            case "RESET_TO_RULE" -> {
                List<GroupRow> ordered = new ArrayList<>(rows);
                ordered.sort((a, b) -> compareForRule(a, b, folderById));
                GroupRow ref = ordered.get(0);
                String ruleReason = determineRuleReason(ref, ordered.get(1), folderById);
                buildReferenceGroupUpdates(ordered, ref, ruleReason, CleaningModels.ChoiceSource.RULE.name(), updates, guard);
            }
            default -> { return List.of(); }
        }
        return updates;
    }

    /**
     * Désigne {@code ref} comme référence du groupe. Une copie n'est proposée à la suppression que si
     * aucun garde-fou de l'analyse ne s'y oppose (lien physique, OneDrive synchronisé, étiquette de
     * rétention) : une correction ne rouvre jamais une suppression bloquée.
     */
    private static void buildReferenceGroupUpdates(List<GroupRow> rows, GroupRow ref, String refReason,
                                                   String choiceSource, List<Object[]> updates,
                                                   CleaningRemovalGuard guard) {
        Set<String> seenFileKeys = new HashSet<>();
        if (ref.fileKey() != null) seenFileKeys.add(ref.fileKey());
        List<GroupRow> physicalCopies = new ArrayList<>();
        List<Object[]> reviewUpdates = new ArrayList<>();
        for (GroupRow r : rows) {
            if (r.id() == ref.id()) continue;
            if (r.fileKey() != null && !seenFileKeys.add(r.fileKey())) {
                reviewUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(), CleaningRemovalGuard.REASON_HARD_LINK,
                        ref.id(), choiceSource, 0L, r.id()});
                continue;
            }
            String blocked = guard.blockingReason(ref.folderId(), r.id(), r.folderId(), r.externalId(), r.retentionLabel());
            if (blocked != null) {
                reviewUpdates.add(new Object[]{
                        CleaningModels.Suggestion.REVIEW.name(), blocked, ref.id(), choiceSource, 0L, r.id()});
                continue;
            }
            physicalCopies.add(r);
        }
        long groupReclaimable = ref.sizeBytes() * physicalCopies.size();
        updates.add(new Object[]{
                CleaningModels.Suggestion.KEEP.name(), refReason, ref.id(), choiceSource, groupReclaimable, ref.id()
        });
        for (GroupRow copy : physicalCopies) {
            updates.add(new Object[]{
                    CleaningModels.Suggestion.REMOVE_CANDIDATE.name(), "EXACT_COPY", ref.id(), choiceSource, 0L, copy.id()
            });
        }
        updates.addAll(reviewUpdates);
    }

    private void applyFileUpdatesBatched(List<Object[]> updates) {
        if (updates.isEmpty()) return;
        String sql = """
                UPDATE cleaning_files
                SET suggestion = ?, reason = ?, reference_file_id = ?, choice_source = ?, reclaimable_bytes = ?
                WHERE id = ?
                """;
        for (int i = 0; i < updates.size(); i += BATCH_SIZE) {
            List<Object[]> chunk = updates.subList(i, Math.min(updates.size(), i + BATCH_SIZE));
            jdbcTemplate.batchUpdate(sql, chunk);
        }
    }

    private long[] recomputeAndSaveSummary(String scanId) {
        Long reclaimable = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(reclaimable_bytes), 0)
                FROM cleaning_files
                WHERE scan_id = ? AND group_size >= 2 AND id = reference_file_id
                """, Long.class, scanId);
        Long removableCopies = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM cleaning_files
                WHERE scan_id = ? AND suggestion = 'REMOVE_CANDIDATE'
                """, Long.class, scanId);
        long recVal = reclaimable != null ? reclaimable : 0L;
        long remVal = removableCopies != null ? removableCopies : 0L;

        CleaningScanEntity scan = scanRepo.findById(scanId).orElseThrow();
        CleaningDtos.ScanSummary prev = queryService.parseSummary(scan);
        if (prev != null) {
            CleaningDtos.ScanSummary updated = new CleaningDtos.ScanSummary(
                    prev.totalFiles(), prev.totalBytes(), prev.hashedFiles(),
                    prev.exactGroups(), remVal, recVal,
                    prev.reclaimableBytesLocal(), prev.reclaimableBytesSharePoint(),
                    prev.acrossFolderGroups(), prev.hardLinkFiles(),
                    prev.textComparedFiles(), prev.sameTextGroups(), prev.sameOfficeContentGroups(), prev.nearCopyGroups(),
                    prev.differentValuesAlerts(), prev.reviewCount(),
                    prev.versionFamiliesTotal(), prev.versionFamiliesEstablished(),
                    prev.versionFamiliesProbable(), prev.versionFamiliesUnknown(),
                    prev.versionFamiliesPending(), prev.archiveCount(), prev.archiveBytes(), prev.oldVersionsInGed(),
                    prev.sharePointSkippedShortcuts(), prev.sharePointSkippedOneNote(), prev.sharePointBytesDownloaded(),
                    prev.issueCounts(), prev.folders(), prev.folderOverlaps(),
                    prev.duplicateMountWarnings(), prev.absorbedFolders(), prev.incompleteFolders(),
                    prev.maxFilesReached(), prev.durationMs(), prev.algorithmVersion(),
                    prev.decisionsCarriedOver(), prev.decisionsNeedingReview(), countValidatedFiles(scanId));
            try {
                scan.setSummaryJson(mapper.writeValueAsString(updated));
                scanRepo.save(scan);
            } catch (Exception ignored) {}
        }
        return new long[]{recVal, remVal};
    }

    private String recordUndo(String scanId, List<FileSnapshot> files, Map<Long, Integer> prevRanks,
                              CleaningDecisionService.ExactGroupDecisionSnapshot decisions) {
        String token = UUID.randomUUID().toString();
        String payload;
        try {
            payload = mapper.writeValueAsString(new UndoSnapshot(token, scanId, files, prevRanks, decisions));
        } catch (Exception e) {
            throw new IllegalStateException("Impossible d'enregistrer l'annulation", e);
        }
        // En base : l'annulation survit à un redémarrage. Seules les MAX_UNDO_PER_SCAN dernières sont gardées.
        txTemplate.executeWithoutResult(st -> {
            jdbcTemplate.update("INSERT INTO cleaning_undo (token, scan_id, created_at, payload) VALUES (?, ?, ?, ?)",
                    token, scanId, Timestamp.from(Instant.now()), payload);
            List<String> stale = jdbcTemplate.queryForList("""
                    SELECT token FROM cleaning_undo WHERE scan_id = ?
                    ORDER BY created_at DESC, token ASC OFFSET ? ROWS
                    """, String.class, scanId, MAX_UNDO_PER_SCAN);
            for (String t : stale) jdbcTemplate.update("DELETE FROM cleaning_undo WHERE token = ?", t);
        });
        return token;
    }

    /** Retire et renvoie l'annulation {@code token} de l'analyse, ou {@code null} si elle n'existe plus. */
    private UndoSnapshot takeUndo(String scanId, String token) {
        List<String> payloads = jdbcTemplate.queryForList(
                "SELECT payload FROM cleaning_undo WHERE token = ? AND scan_id = ?", String.class, token, scanId);
        if (payloads.isEmpty()) return null;
        UndoSnapshot snapshot;
        try {
            snapshot = mapper.readValue(payloads.get(0), UndoSnapshot.class);
        } catch (Exception e) {
            throw new IllegalStateException("Annulation illisible : " + token, e);
        }
        jdbcTemplate.update("DELETE FROM cleaning_undo WHERE token = ?", token);
        return snapshot;
    }

    private static List<FileSnapshot> snapshotRows(List<GroupRow> rows) {
        List<FileSnapshot> out = new ArrayList<>(rows.size());
        for (GroupRow r : rows) {
            out.add(new FileSnapshot(r.id(), r.suggestion(), r.reason(), r.referenceFileId(), r.choiceSource(), r.reclaimableBytes()));
        }
        return out;
    }

    private <T> T withScanLock(String scanId, Supplier<T> action) {
        ReentrantLock lock = scanLocks.computeIfAbsent(scanId, k -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private void purgeFinishedBulkJobs() {
        long cutoff = System.currentTimeMillis() - FINISHED_JOB_RETENTION_MS;
        bulkJobs.values().removeIf(j -> j.finishedAtMillis > 0 && j.finishedAtMillis < cutoff);
    }

    private CleaningRemovalGuard newGuard(String scanId, Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningDtos.ScanSummary summary = scanRepo.findById(scanId).map(queryService::parseSummary).orElse(null);
        Set<String> syncedPairs = summary != null
                ? CleaningRemovalGuard.syncedFolderPairs(summary.duplicateMountWarnings()) : Set.of();
        return new CleaningRemovalGuard(folderById, syncedPairs, sharePointSource);
    }

    private long countValidatedFiles(String scanId) {
        Long n = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cleaning_files
                WHERE scan_id = ? AND (choice_source = 'USER' OR decision_status IN ('CARRIED_OVER', 'VALIDATED'))
                """, Long.class, scanId);
        return n != null ? n : 0L;
    }

    private CleaningScanEntity requireEditableScan(String scanId) {
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        if (scan.getStatus() != CleaningModels.ScanStatus.COMPLETED
                && scan.getStatus() != CleaningModels.ScanStatus.PARTIAL) {
            throw new IllegalStateException("Les corrections ne sont possibles que sur une analyse terminée ou partielle.");
        }
        return scan;
    }

    private static int compareForRule(GroupRow a, GroupRow b, Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity fa = folderById.get(a.folderId());
        CleaningScanFolderEntity fb = folderById.get(b.folderId());
        int rankA = fa != null && fa.getPreferredRank() != null ? fa.getPreferredRank() : Integer.MAX_VALUE;
        int rankB = fb != null && fb.getPreferredRank() != null ? fb.getPreferredRank() : Integer.MAX_VALUE;
        if (rankA != rankB) return Integer.compare(rankA, rankB);

        boolean copyA = hasCopyMarker(a.fileNameLower());
        boolean copyB = hasCopyMarker(b.fileNameLower());
        if (copyA != copyB) return Boolean.compare(copyA, copyB);

        Instant ma = a.modifiedAt() != null ? a.modifiedAt() : Instant.MAX;
        Instant mb = b.modifiedAt() != null ? b.modifiedAt() : Instant.MAX;
        int modCmp = ma.compareTo(mb);
        if (modCmp != 0) return modCmp;

        int lenCmp = Integer.compare(a.relativePath().length(), b.relativePath().length());
        if (lenCmp != 0) return lenCmp;

        String la = fa != null && fa.getLabel() != null ? fa.getLabel() : "";
        String lb = fb != null && fb.getLabel() != null ? fb.getLabel() : "";
        int lc = la.compareToIgnoreCase(lb);
        return lc != 0 ? lc : a.relativePath().compareToIgnoreCase(b.relativePath());
    }

    private static String determineRuleReason(GroupRow ref, GroupRow runnerUp, Map<Long, CleaningScanFolderEntity> folderById) {
        CleaningScanFolderEntity fa = folderById.get(ref.folderId());
        CleaningScanFolderEntity fb = folderById.get(runnerUp.folderId());
        int rankA = fa != null && fa.getPreferredRank() != null ? fa.getPreferredRank() : Integer.MAX_VALUE;
        int rankB = fb != null && fb.getPreferredRank() != null ? fb.getPreferredRank() : Integer.MAX_VALUE;
        if (rankA != rankB) return "PREFERRED_FOLDER";
        if (hasCopyMarker(ref.fileNameLower()) != hasCopyMarker(runnerUp.fileNameLower())) return "NO_COPY_MARKER";
        Instant ma = ref.modifiedAt() != null ? ref.modifiedAt() : Instant.MAX;
        Instant mb = runnerUp.modifiedAt() != null ? runnerUp.modifiedAt() : Instant.MAX;
        if (!ma.equals(mb)) return "OLDEST_MODIFIED";
        if (ref.relativePath().length() != runnerUp.relativePath().length()) return "SHORTEST_PATH";
        return "ALPHABETICAL";
    }

    private static boolean hasCopyMarker(String fileName) {
        return fileName != null && COPY_MARKER_PATTERN.matcher(fileName).find();
    }
}
