package fr.spectra.cleaning;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * P2 (§6) — Persistance et reprise des décisions humaines d'un scan à l'autre :
 * - Table {@code cleaning_decisions} (empreinte, chemin réel, décision, motif, acteur, date).
 * - Décisions : KEEP, REMOVE_PLANNED, IGNORE_GROUP, VERSION_OF, NOT_A_VERSION.
 * - Reprise automatique si chemin réel ET empreinte SHA-256 sont inchangés, même dans un autre groupe de dossiers.
 * - Si le fichier a changé (même chemin réel, autre empreinte) : marqué NEEDS_REVIEW sans appliquer l'ancienne décision.
 * - Familles confirmées reprises ; une nouvelle version trouvée est proposée en tête sans remplacer la version en vigueur sans confirmation.
 */
@Service
public class CleaningDecisionService {

    private static final Logger log = LoggerFactory.getLogger(CleaningDecisionService.class);

    public record CarryOverStats(
            long decisionsCarriedOver,
            long decisionsNeedingReview,
            long validatedFiles
    ) {}

    private final CleaningDecisionRepository decisionRepo;
    private final CleaningFileRepository fileRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final CleaningVersionFamilyRepository familyRepo;
    private final CleaningVersionMemberRepository memberRepo;
    private final SharePointCleaningSource sharePointSource;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;

    public CleaningDecisionService(CleaningDecisionRepository decisionRepo,
                                   CleaningFileRepository fileRepo,
                                   CleaningScanFolderRepository folderRepo,
                                   CleaningVersionFamilyRepository familyRepo,
                                   CleaningVersionMemberRepository memberRepo,
                                   SharePointCleaningSource sharePointSource,
                                   JdbcTemplate jdbcTemplate,
                                   PlatformTransactionManager txManager) {
        this.decisionRepo = decisionRepo;
        this.fileRepo = fileRepo;
        this.folderRepo = folderRepo;
        this.familyRepo = familyRepo;
        this.memberRepo = memberRepo;
        this.sharePointSource = sharePointSource;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    public static String canonicalPath(String realPath, String externalId, CleaningScanFolderEntity folder) {
        if (folder != null && folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT
                && externalId != null && !externalId.isBlank()) {
            String conn = folder.getConnectionId() != null ? folder.getConnectionId() : "sp";
            String drv = folder.getDriveId() != null ? folder.getDriveId() : "drive";
            return "sp://" + conn + "/" + drv + "/" + externalId;
        }
        return realPath;
    }

    public static String normalizeActor(String actor) {
        if (actor == null || actor.isBlank()) return "api";
        String trimmed = actor.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    // ── CRUD & explicit recording ────────────────────────────────────────────

    public Map<String, Object> listDecisions(String decisionFilter, String q, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(100, size));
        Page<CleaningDecisionEntity> res;
        if (decisionFilter != null && !decisionFilter.isBlank()) {
            CleaningModels.HumanDecision dec = parseDecision(decisionFilter);
            res = decisionRepo.findByDecisionOrderByDecidedAtDesc(dec, PageRequest.of(safePage, safeSize));
        } else {
            res = decisionRepo.findAllByOrderByDecidedAtDesc(PageRequest.of(safePage, safeSize));
        }
        String needle = (q != null && !q.isBlank()) ? q.trim().toLowerCase(Locale.ROOT) : null;
        List<CleaningDtos.DecisionItem> items = res.getContent().stream()
                .filter(d -> needle == null
                        || (d.getSha256() != null && d.getSha256().toLowerCase(Locale.ROOT).contains(needle))
                        || (d.getFamilyLabel() != null && d.getFamilyLabel().toLowerCase(Locale.ROOT).contains(needle))
                        || (d.getReason() != null && d.getReason().toLowerCase(Locale.ROOT).contains(needle))
                        || (d.getActor() != null && d.getActor().toLowerCase(Locale.ROOT).contains(needle)))
                .map(CleaningDecisionService::toDto)
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", items);
        out.put("page", res.getNumber());
        out.put("size", res.getSize());
        out.put("totalElements", res.getTotalElements());
        out.put("totalPages", res.getTotalPages());
        out.put("actorNotice", "Sans authentification par utilisateur, l'acteur est indicatif.");
        return out;
    }

    public CleaningDtos.DecisionItem recordExplicitDecision(String scanId, CleaningDtos.DecisionRequest req, String actor) {
        if (req == null || req.fileId() == null || req.decision() == null || req.decision().isBlank()) {
            throw new IllegalArgumentException("fileId et decision sont requis.");
        }
        CleaningModels.HumanDecision dec = parseDecision(req.decision());
        CleaningFileEntity file = fileRepo.findById(req.fileId())
                .filter(f -> scanId.equals(f.getScanId()))
                .orElseThrow(() -> new NoSuchElementException("Fichier introuvable dans l'analyse : " + req.fileId()));
        if (file.getSha256() == null || file.getSha256().isBlank()) {
            throw new IllegalArgumentException("Impossible d'enregistrer une décision sur un fichier sans empreinte SHA-256.");
        }
        CleaningScanFolderEntity folder = folderRepo.findById(file.getFolderId()).orElse(null);
        String cPath = canonicalPath(file.getRealPath(), file.getExternalId(), folder);
        if (cPath == null || cPath.isBlank()) {
            throw new IllegalArgumentException("Chemin réel indisponible pour ce fichier.");
        }

        String targetSha = null;
        String targetPath = null;
        if (req.targetFileId() != null) {
            CleaningFileEntity target = fileRepo.findById(req.targetFileId())
                    .filter(f -> scanId.equals(f.getScanId()))
                    .orElseThrow(() -> new NoSuchElementException("Fichier cible introuvable : " + req.targetFileId()));
            CleaningScanFolderEntity targetFolder = folderRepo.findById(target.getFolderId()).orElse(null);
            targetSha = target.getSha256();
            targetPath = canonicalPath(target.getRealPath(), target.getExternalId(), targetFolder);
        }

        if (dec == CleaningModels.HumanDecision.REMOVE_PLANNED) {
            if (file.getRetentionLabel() != null && !file.getRetentionLabel().isBlank()) {
                throw new IllegalStateException("Ce fichier porte une étiquette de rétention active et ne peut pas être planifié au retrait.");
            }
            if ("SYNCED_ONEDRIVE_BLOCKED".equals(file.getReason())) {
                throw new IllegalStateException("Ce fichier appartient à un dossier synchronisé OneDrive/SharePoint.");
            }
        }

        String safeActor = normalizeActor(actor);
        String safeReason = req.reason() != null && !req.reason().isBlank() ? truncate(req.reason().trim(), 500) : dec.name();
        String safeFamilyLabel = req.familyLabel() != null && !req.familyLabel().isBlank() ? truncate(req.familyLabel().trim(), 512) : null;

        final String fTargetSha = targetSha;
        final String fTargetPath = targetPath;
        CleaningDecisionEntity saved = txTemplate.execute(st -> {
            CleaningDecisionEntity ent = upsertDecision(
                    file.getSha256(), cPath, dec, fTargetSha, fTargetPath, safeFamilyLabel, safeReason, safeActor, scanId);
            jdbcTemplate.update("""
                    UPDATE cleaning_files
                    SET decision_status = ?, decision_actor = ?, choice_source = 'USER'
                    WHERE id = ? AND scan_id = ?
                    """, CleaningModels.DecisionCarryStatus.VALIDATED.name(), safeActor, file.getId(), scanId);
            return ent;
        });
        return toDto(Objects.requireNonNull(saved));
    }

    public boolean deleteDecision(long decisionId) {
        if (!decisionRepo.existsById(decisionId)) return false;
        decisionRepo.deleteById(decisionId);
        return true;
    }

    // ── Automatic persistence hooks from Lot 4 & Lot 6 actions ───────────────

    /** Décision saisie sur un groupe de copies exactes (hors familles de versions : target_real_path NULL). */
    public record SavedExactDecision(String sha256, String realPath, CleaningModels.HumanDecision decision,
                                     String targetSha256, String familyLabel, String reason, String actor,
                                     Instant decidedAt, String sourceScanId) {}

    /** État des décisions d'un ou plusieurs groupes avant une correction, pour une annulation complète. */
    public record ExactGroupDecisionSnapshot(String scanId, List<String> paths,
                                             List<SavedExactDecision> decisions,
                                             List<Object[]> fileStates) {}

    private record GroupFileRow(long id, long folderId, String sha256, String realPath, String externalId,
                                String suggestion, String decisionStatus, String decisionActor) {}

    /** « ?, ?, ? » : H2 parcourt les index pour IN (...), pas pour = ANY(?). */
    private static String placeholders(int n) {
        return String.join(", ", Collections.nCopies(n, "?"));
    }

    private static final int IN_CHUNK = 500;

    /**
     * Fichiers des groupes donnés. Un seul groupe : lecture par l'index (scan_id, sha256). Plusieurs :
     * une seule lecture de l'analyse filtrée en mémoire, H2 n'exploitant pas l'index pour une liste IN.
     */
    private List<GroupFileRow> loadGroupFiles(String scanId, Collection<String> shas) {
        org.springframework.jdbc.core.RowMapper<GroupFileRow> mapper = (rs, n) -> new GroupFileRow(
                rs.getLong("id"), rs.getLong("folder_id"), rs.getString("sha256"),
                rs.getString("real_path"), rs.getString("external_id"), rs.getString("suggestion"),
                rs.getString("decision_status"), rs.getString("decision_actor"));
        String columns = "SELECT id, folder_id, sha256, real_path, external_id, suggestion, decision_status, decision_actor"
                + " FROM cleaning_files WHERE scan_id = ? ";
        if (shas.size() == 1) {
            return jdbcTemplate.query(columns + "AND sha256 = ? ORDER BY id ASC", mapper, scanId, shas.iterator().next());
        }
        Set<String> wanted = new HashSet<>(shas);
        List<GroupFileRow> out = new ArrayList<>();
        jdbcTemplate.query(columns + "AND sha256 IS NOT NULL ORDER BY id ASC", rs -> {
            if (wanted.contains(rs.getString("sha256"))) out.add(mapper.mapRow(rs, 0));
        }, scanId);
        return out;
    }

    /** Décisions de groupes exacts (target_real_path NULL) des chemins donnés, lues en JDBC par lots. */
    private List<SavedExactDecisionRow> findExactDecisions(Collection<String> paths) {
        List<SavedExactDecisionRow> out = new ArrayList<>();
        List<String> all = new ArrayList<>(new LinkedHashSet<>(paths));
        for (int i = 0; i < all.size(); i += IN_CHUNK) {
            Object[] chunk = all.subList(i, Math.min(all.size(), i + IN_CHUNK)).toArray();
            out.addAll(jdbcTemplate.query(
                    "SELECT id, sha256, real_path, decision, target_sha256, family_label, reason, actor,"
                            + " decided_at, source_scan_id FROM cleaning_decisions"
                            + " WHERE target_real_path IS NULL AND real_path IN (" + placeholders(chunk.length) + ")"
                            + " ORDER BY id ASC", (rs, n) -> new SavedExactDecisionRow(rs.getLong("id"), new SavedExactDecision(
                    rs.getString("sha256"), rs.getString("real_path"),
                    CleaningModels.HumanDecision.valueOf(rs.getString("decision")),
                    rs.getString("target_sha256"), rs.getString("family_label"), rs.getString("reason"),
                    rs.getString("actor"), rs.getTimestamp("decided_at").toInstant(),
                    rs.getString("source_scan_id"))), chunk));
        }
        return out;
    }

    private record SavedExactDecisionRow(long id, SavedExactDecision decision) {}

    private void insertExactDecisions(List<SavedExactDecision> decisions) {
        if (decisions.isEmpty()) return;
        List<Object[]> rows = new ArrayList<>(decisions.size());
        for (SavedExactDecision d : decisions) {
            rows.add(new Object[]{d.sha256(), d.realPath(), d.decision().name(), d.targetSha256(), d.familyLabel(),
                    d.reason(), d.actor(), java.sql.Timestamp.from(d.decidedAt()), d.sourceScanId()});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO cleaning_decisions (sha256, real_path, decision, target_sha256, target_real_path,
                                                family_label, reason, actor, decided_at, source_scan_id)
                VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)
                """, rows);
    }

    public ExactGroupDecisionSnapshot snapshotExactGroupDecisions(String scanId, Collection<String> shas) {
        if (shas == null || shas.isEmpty()) return null;
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);
        List<GroupFileRow> rows = loadGroupFiles(scanId, shas);
        Set<String> paths = new LinkedHashSet<>();
        List<Object[]> fileStates = new ArrayList<>(rows.size());
        for (GroupFileRow r : rows) {
            String cp = canonicalPath(r.realPath(), r.externalId(), folderById.get(r.folderId()));
            if (cp != null && !cp.isBlank()) paths.add(cp);
            fileStates.add(new Object[]{r.decisionStatus(), r.decisionActor(), r.id(), scanId});
        }
        List<SavedExactDecision> saved = findExactDecisions(paths).stream().map(SavedExactDecisionRow::decision).toList();
        return new ExactGroupDecisionSnapshot(scanId, new ArrayList<>(paths), saved, fileStates);
    }

    /** Remet les décisions enregistrées et l'état des fichiers tels qu'ils étaient avant la correction. */
    public void restoreExactGroupDecisions(ExactGroupDecisionSnapshot snapshot) {
        if (snapshot == null) return;
        txTemplate.executeWithoutResult(st -> {
            List<String> paths = snapshot.paths();
            for (int i = 0; i < paths.size(); i += IN_CHUNK) {
                Object[] chunk = paths.subList(i, Math.min(paths.size(), i + IN_CHUNK)).toArray();
                jdbcTemplate.update("DELETE FROM cleaning_decisions WHERE target_real_path IS NULL AND real_path IN ("
                        + placeholders(chunk.length) + ")", chunk);
            }
            insertExactDecisions(snapshot.decisions());
            if (!snapshot.fileStates().isEmpty()) {
                jdbcTemplate.batchUpdate("""
                        UPDATE cleaning_files SET decision_status = ?, decision_actor = ?
                        WHERE id = ? AND scan_id = ?
                        """, snapshot.fileStates());
            }
        });
    }

    public void persistExactGroupDecision(String scanId, String sha256, String action, String actor) {
        if (sha256 == null || sha256.isBlank()) return;
        persistExactGroupDecisions(scanId, List.of(sha256), action, actor);
    }

    /** Enregistre en lot la décision humaine prise sur des groupes exacts (une action seule ou en masse). */
    public void persistExactGroupDecisions(String scanId, Collection<String> shas, String action, String actor) {
        if (shas == null || shas.isEmpty()) return;
        String safeActor = normalizeActor(actor);
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);
        List<GroupFileRow> rows = loadGroupFiles(scanId, shas);
        if (rows.isEmpty()) return;

        Map<Long, String> pathById = new HashMap<>();
        for (GroupFileRow r : rows) {
            String cp = canonicalPath(r.realPath(), r.externalId(), folderById.get(r.folderId()));
            if (cp != null && !cp.isBlank()) pathById.put(r.id(), cp);
        }

        txTemplate.executeWithoutResult(st -> {
            if ("RESET_TO_RULE".equalsIgnoreCase(action)) {
                List<String> paths = new ArrayList<>(new LinkedHashSet<>(pathById.values()));
                for (int i = 0; i < paths.size(); i += IN_CHUNK) {
                    Object[] chunk = paths.subList(i, Math.min(paths.size(), i + IN_CHUNK)).toArray();
                    jdbcTemplate.update("DELETE FROM cleaning_decisions WHERE real_path IN (" + placeholders(chunk.length)
                            + ") AND decision IN ('KEEP', 'REMOVE_PLANNED', 'IGNORE_GROUP')", chunk);
                }
                List<Object[]> resets = rows.stream().map(r -> new Object[]{r.id(), scanId}).toList();
                jdbcTemplate.batchUpdate("""
                        UPDATE cleaning_files SET decision_status = NULL, decision_actor = NULL
                        WHERE id = ? AND scan_id = ?
                        """, resets);
                return;
            }

            Map<String, Long> existingIdByPath = new HashMap<>();
            for (SavedExactDecisionRow d : findExactDecisions(pathById.values())) {
                existingIdByPath.putIfAbsent(d.decision().realPath(), d.id());
            }
            Instant now = Instant.now();
            java.sql.Timestamp nowTs = java.sql.Timestamp.from(now);
            Map<String, SavedExactDecision> inserts = new LinkedHashMap<>();
            List<Object[]> updates = new ArrayList<>();
            List<Object[]> validated = new ArrayList<>(rows.size());
            for (GroupFileRow r : rows) {
                String cPath = pathById.get(r.id());
                if (cPath == null) continue;
                CleaningModels.HumanDecision dec;
                if ("KEEP_ALL".equalsIgnoreCase(action)) {
                    dec = CleaningModels.HumanDecision.IGNORE_GROUP;
                } else if (CleaningModels.Suggestion.REMOVE_CANDIDATE.name().equals(r.suggestion())) {
                    dec = CleaningModels.HumanDecision.REMOVE_PLANNED;
                } else {
                    dec = CleaningModels.HumanDecision.KEEP;
                }
                Long existingId = existingIdByPath.get(cPath);
                if (existingId != null) {
                    updates.add(new Object[]{r.sha256(), dec.name(), action, safeActor, nowTs, scanId, existingId});
                } else {
                    inserts.put(cPath, new SavedExactDecision(r.sha256(), cPath, dec, null, null, action, safeActor, now, scanId));
                }
                validated.add(new Object[]{CleaningModels.DecisionCarryStatus.VALIDATED.name(), safeActor, r.id(), scanId});
            }
            if (!updates.isEmpty()) {
                jdbcTemplate.batchUpdate("""
                        UPDATE cleaning_decisions
                        SET sha256 = ?, decision = ?, target_sha256 = NULL, family_label = NULL, reason = ?,
                            actor = ?, decided_at = ?, source_scan_id = ?
                        WHERE id = ?
                        """, updates);
            }
            insertExactDecisions(new ArrayList<>(inserts.values()));
            jdbcTemplate.batchUpdate("""
                    UPDATE cleaning_files SET decision_status = ?, decision_actor = ?
                    WHERE id = ? AND scan_id = ?
                    """, validated);
        });
    }

    public void persistVersionFamilyDecision(String scanId, CleaningVersionFamilyEntity family,
                                             List<CleaningVersionMemberEntity> members, String action, String actor) {
        if (family == null || members == null || members.isEmpty()) return;
        String safeActor = normalizeActor(actor);
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);
        Map<Long, CleaningFileEntity> fileById = new HashMap<>();
        for (CleaningVersionMemberEntity m : members) {
            fileRepo.findById(m.getFileId()).ifPresent(f -> fileById.put(f.getId(), f));
        }

        txTemplate.executeWithoutResult(st -> {
            if ("CONFIRM".equalsIgnoreCase(action)) {
                CleaningVersionMemberEntity currentMember = members.stream()
                        .filter(m -> m.getRole() == CleaningModels.VersionRole.CURRENT)
                        .findFirst().orElse(null);
                CleaningFileEntity currentFile = currentMember != null ? fileById.get(currentMember.getFileId()) : null;
                String currentPath = currentFile != null
                        ? canonicalPath(currentFile.getRealPath(), currentFile.getExternalId(), folderById.get(currentFile.getFolderId()))
                        : null;
                String currentSha = currentFile != null ? currentFile.getSha256() : null;

                if (currentFile != null && currentPath != null && currentSha != null) {
                    upsertDecision(currentSha, currentPath, CleaningModels.HumanDecision.KEEP,
                            null, null, family.getLabel(), "VERSION_FAMILY_CURRENT", safeActor, scanId);
                    markFileValidated(scanId, currentFile.getId(), safeActor);
                }
                for (CleaningVersionMemberEntity m : members) {
                    if (m.getRole() != CleaningModels.VersionRole.OLD) continue;
                    CleaningFileEntity f = fileById.get(m.getFileId());
                    if (f == null || f.getSha256() == null) continue;
                    String p = canonicalPath(f.getRealPath(), f.getExternalId(), folderById.get(f.getFolderId()));
                    if (p == null || p.isBlank()) continue;
                    upsertDecision(f.getSha256(), p, CleaningModels.HumanDecision.VERSION_OF,
                            currentSha, currentPath, family.getLabel(), "VERSION_FAMILY_CONFIRMED", safeActor, scanId);
                    markFileValidated(scanId, f.getId(), safeActor);
                }
            } else if ("REJECT".equalsIgnoreCase(action)) {
                CleaningFileEntity first = members.stream()
                        .map(m -> fileById.get(m.getFileId()))
                        .filter(f -> f != null && f.getSha256() != null)
                        .findFirst().orElse(null);
                if (first == null) return;
                String firstPath = canonicalPath(first.getRealPath(), first.getExternalId(), folderById.get(first.getFolderId()));
                for (CleaningVersionMemberEntity m : members) {
                    CleaningFileEntity f = fileById.get(m.getFileId());
                    if (f == null || f.getSha256() == null || Objects.equals(f.getId(), first.getId())) continue;
                    String p = canonicalPath(f.getRealPath(), f.getExternalId(), folderById.get(f.getFolderId()));
                    if (p == null || p.isBlank()) continue;
                    upsertDecision(f.getSha256(), p, CleaningModels.HumanDecision.NOT_A_VERSION,
                            first.getSha256(), firstPath, family.getLabel(), "VERSION_FAMILY_REJECTED", safeActor, scanId);
                    markFileValidated(scanId, f.getId(), safeActor);
                }
            }
        });
    }

    // ── Cross-scan carry-over engine (invoked during PLANNING phase) ─────────

    public CarryOverStats applySavedDecisions(String scanId, Map<Long, CleaningScanFolderEntity> folderById) {
        return applySavedDecisions(scanId, folderById, Set.of());
    }

    public CarryOverStats applySavedDecisions(String scanId, Map<Long, CleaningScanFolderEntity> folderById,
                                              Set<String> syncedFolderPairs) {
        CleaningRemovalGuard guard = new CleaningRemovalGuard(folderById, syncedFolderPairs, sharePointSource);
        record ScanFileRow(long id, long folderId, String realPath, String externalId, String sha256,
                           long sizeBytes, String fileKey, String suggestion, String reason,
                           String retentionLabel, int groupSize, Long referenceFileId) {}

        List<ScanFileRow> files = jdbcTemplate.query("""
                SELECT id, folder_id, real_path, external_id, sha256, size_bytes, file_key,
                       suggestion, reason, retention_label, group_size, reference_file_id
                FROM cleaning_files
                WHERE scan_id = ? AND sha256 IS NOT NULL
                """, (rs, i) -> new ScanFileRow(
                rs.getLong("id"), rs.getLong("folder_id"), rs.getString("real_path"),
                rs.getString("external_id"), rs.getString("sha256"), rs.getLong("size_bytes"),
                rs.getString("file_key"), rs.getString("suggestion"), rs.getString("reason"),
                rs.getString("retention_label"), rs.getInt("group_size"),
                rs.getObject("reference_file_id") != null ? rs.getLong("reference_file_id") : null), scanId);

        if (files.isEmpty()) {
            return new CarryOverStats(0L, 0L, 0L);
        }

        Map<Long, String> pathByFileId = new HashMap<>(files.size() * 2);
        Map<String, List<ScanFileRow>> filesBySha = new HashMap<>();
        Set<String> allPaths = new HashSet<>();
        for (ScanFileRow f : files) {
            String cp = canonicalPath(f.realPath(), f.externalId(), folderById.get(f.folderId()));
            if (cp != null && !cp.isBlank()) {
                pathByFileId.put(f.id(), cp);
                allPaths.add(cp);
            }
            filesBySha.computeIfAbsent(f.sha256(), k -> new ArrayList<>()).add(f);
        }
        if (allPaths.isEmpty()) {
            return new CarryOverStats(0L, 0L, 0L);
        }

        // Batch-load saved decisions matching any canonical path in this scan
        Map<String, List<CleaningDecisionEntity>> decisionsByPath = new HashMap<>();
        List<String> pathList = new ArrayList<>(allPaths);
        for (int i = 0; i < pathList.size(); i += 500) {
            List<String> chunk = pathList.subList(i, Math.min(i + 500, pathList.size()));
            for (CleaningDecisionEntity d : decisionRepo.findByRealPathIn(chunk)) {
                decisionsByPath.computeIfAbsent(d.getRealPath(), k -> new ArrayList<>()).add(d);
            }
        }
        if (decisionsByPath.isEmpty()) {
            return new CarryOverStats(0L, 0L, 0L);
        }

        long carriedOver = 0L;
        long needsReview = 0L;
        Set<Long> handledFileIds = new HashSet<>();

        // Mises à jour regroupées en lots (une par fichier auparavant), appliquées dans l'ordre des requêtes.
        BatchWriter writes = new BatchWriter();

        // 1. Detect modified files (real_path matches a saved decision, but sha256 changed)
        for (ScanFileRow f : files) {
            String cp = pathByFileId.get(f.id());
            if (cp == null) continue;
            List<CleaningDecisionEntity> saved = decisionsByPath.get(cp);
            if (saved == null || saved.isEmpty()) continue;

            boolean anyExactMatch = saved.stream().anyMatch(d -> Objects.equals(d.getSha256(), f.sha256()));
            if (!anyExactMatch) {
                writes.add("""
                        UPDATE cleaning_files
                        SET decision_status = ?
                        WHERE id = ? AND scan_id = ?
                        """, CleaningModels.DecisionCarryStatus.NEEDS_REVIEW.name(), f.id(), scanId);
                needsReview++;
                handledFileIds.add(f.id());
            }
        }

        // 2. Carry over exact-group decisions (IGNORE_GROUP, KEEP, REMOVE_PLANNED) when real_path & sha256 match
        for (Map.Entry<String, List<ScanFileRow>> entry : filesBySha.entrySet()) {
            List<ScanFileRow> group = entry.getValue();
            if (group.size() < 2) {
                // Single file with unchanged KEEP/IGNORE_GROUP decision: still mark carried over if KEEP
                ScanFileRow only = group.get(0);
                if (handledFileIds.contains(only.id())) continue;
                String cp = pathByFileId.get(only.id());
                List<CleaningDecisionEntity> saved = cp != null ? decisionsByPath.get(cp) : null;
                if (saved != null) {
                    CleaningDecisionEntity exact = saved.stream()
                            .filter(d -> Objects.equals(d.getSha256(), only.sha256())
                                    && (d.getDecision() == CleaningModels.HumanDecision.KEEP
                                    || d.getDecision() == CleaningModels.HumanDecision.REMOVE_PLANNED))
                            .findFirst().orElse(null);
                    if (exact != null) {
                        if (exact.getDecision() == CleaningModels.HumanDecision.REMOVE_PLANNED) {
                            // No longer has a duplicate reference -> must review, never auto-remove alone!
                            writes.add("UPDATE cleaning_files SET decision_status = ? WHERE id = ? AND scan_id = ?",
                                    CleaningModels.DecisionCarryStatus.NEEDS_REVIEW.name(), only.id(), scanId);
                            needsReview++;
                        } else {
                            writes.add("UPDATE cleaning_files SET decision_status = ?, decision_actor = ?, choice_source = 'USER' WHERE id = ? AND scan_id = ?",
                                    CleaningModels.DecisionCarryStatus.CARRIED_OVER.name(), exact.getActor(), only.id(), scanId);
                            carriedOver++;
                        }
                    }
                }
                continue;
            }

            // Group of >= 2 exact copies
            CleaningDecisionEntity ignoreGroupDec = null;
            ScanFileRow chosenKeep = null;
            CleaningDecisionEntity chosenKeepDec = null;

            for (ScanFileRow member : group) {
                if (handledFileIds.contains(member.id())) continue;
                String cp = pathByFileId.get(member.id());
                List<CleaningDecisionEntity> saved = cp != null ? decisionsByPath.get(cp) : null;
                if (saved == null) continue;
                for (CleaningDecisionEntity d : saved) {
                    if (!Objects.equals(d.getSha256(), member.sha256())) continue;
                    if (d.getDecision() == CleaningModels.HumanDecision.IGNORE_GROUP) {
                        ignoreGroupDec = d;
                    } else if (d.getDecision() == CleaningModels.HumanDecision.KEEP && chosenKeep == null) {
                        chosenKeep = member;
                        chosenKeepDec = d;
                    }
                }
            }

            if (ignoreGroupDec != null) {
                String actor = ignoreGroupDec.getActor();
                // Le groupe garde sa référence : il reste visible (et modifiable) dans la liste des groupes.
                long anchorId = group.stream()
                        .filter(m -> m.referenceFileId() != null && m.referenceFileId() == m.id())
                        .map(ScanFileRow::id).findFirst().orElse(group.get(0).id());
                for (ScanFileRow member : group) {
                    writes.add("""
                            UPDATE cleaning_files
                            SET suggestion = 'KEEP', reason = 'DECISION_CARRIED_OVER',
                                reference_file_id = ?, choice_source = 'USER',
                                reclaimable_bytes = 0, decision_status = ?, decision_actor = ?
                            WHERE id = ? AND scan_id = ?
                            """, anchorId, CleaningModels.DecisionCarryStatus.CARRIED_OVER.name(), actor, member.id(), scanId);
                    carriedOver++;
                }
                continue;
            }

            if (chosenKeep != null && chosenKeepDec != null) {
                long refId = chosenKeep.id();
                String actor = chosenKeepDec.getActor();
                long removableCount = 0L;
                Set<String> seenFileKeys = new HashSet<>();
                if (chosenKeep.fileKey() != null) seenFileKeys.add(chosenKeep.fileKey());
                writes.add("""
                        UPDATE cleaning_files
                        SET suggestion = 'KEEP', reason = 'DECISION_CARRIED_OVER',
                            reference_file_id = ?, choice_source = 'USER',
                            decision_status = ?, decision_actor = ?
                        WHERE id = ? AND scan_id = ?
                        """, refId, CleaningModels.DecisionCarryStatus.CARRIED_OVER.name(), actor, refId, scanId);
                carriedOver++;
                for (ScanFileRow member : group) {
                    if (member.id() == refId) continue;
                    // Mêmes garde-fous qu'à l'analyse : lien physique, OneDrive synchronisé, étiquette de rétention.
                    String blocked = (member.fileKey() != null && !seenFileKeys.add(member.fileKey()))
                            ? CleaningRemovalGuard.REASON_HARD_LINK
                            : guard.blockingReason(chosenKeep.folderId(), member.id(), member.folderId(),
                                    member.externalId(), member.retentionLabel());
                    if (blocked != null) {
                        writes.add("""
                                UPDATE cleaning_files
                                SET suggestion = 'REVIEW', reason = ?, reference_file_id = ?, reclaimable_bytes = 0
                                WHERE id = ? AND scan_id = ?
                                """, blocked, refId, member.id(), scanId);
                        continue;
                    }
                    String mPath = pathByFileId.get(member.id());
                    boolean hasSavedRemove = mPath != null && decisionsByPath.getOrDefault(mPath, List.of()).stream()
                            .anyMatch(d -> Objects.equals(d.getSha256(), member.sha256())
                                    && d.getDecision() == CleaningModels.HumanDecision.REMOVE_PLANNED);
                    writes.add("""
                            UPDATE cleaning_files
                            SET suggestion = 'REMOVE_CANDIDATE',
                                reason = ?,
                                reference_file_id = ?,
                                choice_source = 'USER',
                                reclaimable_bytes = 0,
                                decision_status = ?,
                                decision_actor = ?
                            WHERE id = ? AND scan_id = ?
                            """,
                            hasSavedRemove ? "DECISION_CARRIED_OVER" : "EXACT_COPY_OF_REFERENCE",
                            refId,
                            hasSavedRemove ? CleaningModels.DecisionCarryStatus.CARRIED_OVER.name() : null,
                            hasSavedRemove ? actor : null,
                            member.id(), scanId);
                    removableCount++;
                    if (hasSavedRemove) carriedOver++;
                }
                long groupReclaimable = removableCount * chosenKeep.sizeBytes();
                writes.add("UPDATE cleaning_files SET reclaimable_bytes = ? WHERE id = ? AND scan_id = ?",
                        groupReclaimable, refId, scanId);
            }
        }

        txTemplate.executeWithoutResult(st -> {
            writes.flush(jdbcTemplate);
            guard.persistFetchedLabels(jdbcTemplate);
        });

        // 3. Carry over confirmed version families (and propose new version at head without auto-replacing CURRENT!)
        long[] familyStats = applySavedVersionFamilyDecisions(scanId, folderById, decisionsByPath);
        carriedOver += familyStats[0];
        needsReview += familyStats[1];

        Long validatedCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cleaning_files
                WHERE scan_id = ? AND (choice_source = 'USER' OR decision_status IN ('CARRIED_OVER', 'VALIDATED'))
                """, Long.class, scanId);

        log.info("Module Désherber P2 : analyse {} — {} décision(s) reprise(s), {} fichier(s) modifié(s) à revoir",
                scanId, carriedOver, needsReview);
        return new CarryOverStats(carriedOver, needsReview, validatedCount != null ? validatedCount : 0L);
    }

    /**
     * Regroupe des mises à jour par requête SQL pour les exécuter en lots JDBC. Les requêtes sont
     * rejouées dans l'ordre de leur premier ajout, et les lignes d'une même requête dans leur ordre d'ajout.
     */
    private static final class BatchWriter {
        private final Map<String, List<Object[]>> bySql = new LinkedHashMap<>();

        void add(String sql, Object... args) {
            bySql.computeIfAbsent(sql, k -> new ArrayList<>()).add(args);
        }

        void flush(JdbcTemplate jdbc) {
            bySql.forEach(jdbc::batchUpdate);
            bySql.clear();
        }
    }

    private long[] applySavedVersionFamilyDecisions(String scanId,
                                                    Map<Long, CleaningScanFolderEntity> folderById,
                                                    Map<String, List<CleaningDecisionEntity>> decisionsByPath) {
        long carried = 0L;
        long review = 0L;
        List<CleaningVersionFamilyEntity> families = familyRepo.findByScanId(scanId);
        if (families.isEmpty()) return new long[]{0L, 0L};

        // Batch-load all members & files across all families for this scan to avoid N+1 findById queries
        Map<Long, List<CleaningVersionMemberEntity>> membersByFamily = new HashMap<>(families.size());
        Set<Long> allMemberFileIds = new LinkedHashSet<>();
        for (CleaningVersionFamilyEntity family : families) {
            List<CleaningVersionMemberEntity> mList = memberRepo.findByFamilyIdOrderByVersionRankAscIdAsc(family.getId());
            if (mList.size() >= 2) {
                membersByFamily.put(family.getId(), mList);
                for (CleaningVersionMemberEntity m : mList) allMemberFileIds.add(m.getFileId());
            }
        }
        if (allMemberFileIds.isEmpty()) return new long[]{0L, 0L};

        Map<Long, CleaningFileEntity> allFilesById = new HashMap<>(allMemberFileIds.size());
        for (CleaningFileEntity f : fileRepo.findAllById(allMemberFileIds)) {
            allFilesById.put(f.getId(), f);
        }

        BatchWriter writer = new BatchWriter();
        List<CleaningVersionFamilyEntity> modifiedFamilies = new ArrayList<>();
        List<CleaningVersionMemberEntity> modifiedMembers = new ArrayList<>();

        for (CleaningVersionFamilyEntity family : families) {
            List<CleaningVersionMemberEntity> members = membersByFamily.get(family.getId());
            if (members == null || members.size() < 2) continue;

            Map<Long, CleaningFileEntity> fileById = new HashMap<>(members.size());
            Map<Long, String> cpByFileId = new HashMap<>(members.size());
            for (CleaningVersionMemberEntity m : members) {
                CleaningFileEntity f = allFilesById.get(m.getFileId());
                if (f != null) {
                    fileById.put(f.getId(), f);
                    String cp = canonicalPath(f.getRealPath(), f.getExternalId(), folderById.get(f.getFolderId()));
                    if (cp != null) cpByFileId.put(f.getId(), cp);
                }
            }

            // Check NOT_A_VERSION rejections first
            boolean rejectedPreviously = false;
            for (CleaningVersionMemberEntity m : members) {
                CleaningFileEntity f = fileById.get(m.getFileId());
                String cp = cpByFileId.get(m.getFileId());
                if (f == null || cp == null) continue;
                List<CleaningDecisionEntity> saved = decisionsByPath.getOrDefault(cp, List.of());
                if (saved.stream().anyMatch(d -> d.getDecision() == CleaningModels.HumanDecision.NOT_A_VERSION
                        && Objects.equals(d.getSha256(), f.getSha256()))) {
                    rejectedPreviously = true;
                    break;
                }
            }
            if (rejectedPreviously) continue;

            // Find members with saved VERSION_OF pointing to a confirmed current path in this family
            Map<Long, CleaningDecisionEntity> matchedOldDecisions = new LinkedHashMap<>();
            CleaningVersionMemberEntity confirmedCurrentMember = null;
            String confirmedActor = "api";

            for (CleaningVersionMemberEntity m : members) {
                CleaningFileEntity f = fileById.get(m.getFileId());
                String cp = cpByFileId.get(m.getFileId());
                if (f == null || cp == null || f.getSha256() == null) continue;
                for (CleaningDecisionEntity d : decisionsByPath.getOrDefault(cp, List.of())) {
                    if (d.getDecision() == CleaningModels.HumanDecision.VERSION_OF
                            && Objects.equals(d.getSha256(), f.getSha256())
                            && d.getTargetRealPath() != null) {
                        // Look for the target current member in this family with unchanged sha256
                        CleaningVersionMemberEntity targetMember = members.stream()
                                .filter(cand -> {
                                    CleaningFileEntity cf = fileById.get(cand.getFileId());
                                    String ccp = cpByFileId.get(cand.getFileId());
                                    return cf != null && Objects.equals(ccp, d.getTargetRealPath())
                                            && Objects.equals(cf.getSha256(), d.getTargetSha256());
                                }).findFirst().orElse(null);
                        if (targetMember != null) {
                            matchedOldDecisions.put(m.getFileId(), d);
                            confirmedCurrentMember = targetMember;
                            confirmedActor = d.getActor();
                        }
                    }
                }
            }

            if (matchedOldDecisions.isEmpty() || confirmedCurrentMember == null) continue;

            // Check if a NEW member (neither confirmedCurrent nor matchedOld) is ranked ahead of confirmedCurrent!
            final CleaningVersionMemberEntity prevCurrent = confirmedCurrentMember;
            Integer prevRank = prevCurrent.getVersionRank();
            CleaningVersionMemberEntity newerCandidate = members.stream()
                    .filter(m -> !Objects.equals(m.getFileId(), prevCurrent.getFileId())
                            && !matchedOldDecisions.containsKey(m.getFileId()))
                    .filter(m -> m.getRole() == CleaningModels.VersionRole.CURRENT
                            || (m.getVersionRank() != null && prevRank != null && m.getVersionRank() < prevRank))
                    .findFirst().orElse(null);

            if (newerCandidate != null) {
                // P2 RULE (§6): Propose new version at head WITHOUT replacing CURRENT until user confirms!
                family.setProposedNewCurrentFileId(newerCandidate.getFileId());
                family.setUserStatus(CleaningModels.FamilyUserStatus.PENDING);
                family.setContradictionNote("Nouvelle version détectée proposée en tête de famille — confirmation requise avant de remplacer la version en vigueur.");
                modifiedFamilies.add(family);

                // Keep previously confirmed current as CURRENT; mark newerCandidate as UNORDERED pending confirmation
                for (CleaningVersionMemberEntity m : members) {
                    if (Objects.equals(m.getFileId(), prevCurrent.getFileId())) {
                        m.setRole(CleaningModels.VersionRole.CURRENT);
                    } else if (Objects.equals(m.getFileId(), newerCandidate.getFileId())) {
                        m.setRole(CleaningModels.VersionRole.UNORDERED);
                    }
                }
                modifiedMembers.addAll(members);
                writer.add("UPDATE cleaning_files SET decision_status = ? WHERE id = ? AND scan_id = ?",
                        new Object[]{CleaningModels.DecisionCarryStatus.NEEDS_REVIEW.name(), newerCandidate.getFileId(), scanId});
                review++;
            } else {
                // All confirmed members unchanged and no newer version appeared -> carry forward CONFIRMED family!
                family.setUserStatus(CleaningModels.FamilyUserStatus.CONFIRMED);
                family.setProposedNewCurrentFileId(null);
                modifiedFamilies.add(family);

                for (CleaningVersionMemberEntity m : members) {
                    if (Objects.equals(m.getFileId(), prevCurrent.getFileId())) {
                        m.setRole(CleaningModels.VersionRole.CURRENT);
                        m.setChoiceSource(CleaningModels.ChoiceSource.USER);
                        writer.add("""
                                UPDATE cleaning_files
                                SET decision_status = ?, decision_actor = ?, choice_source = 'USER'
                                WHERE id = ? AND scan_id = ?
                                """, new Object[]{CleaningModels.DecisionCarryStatus.CARRIED_OVER.name(), confirmedActor, m.getFileId(), scanId});
                        carried++;
                    } else if (matchedOldDecisions.containsKey(m.getFileId())) {
                        m.setRole(CleaningModels.VersionRole.OLD);
                        m.setChoiceSource(CleaningModels.ChoiceSource.USER);
                        writer.add("""
                                UPDATE cleaning_files
                                SET suggestion = CASE WHEN suggestion = 'REMOVE_CANDIDATE' THEN suggestion ELSE 'TO_ARCHIVE' END,
                                    reason = CASE WHEN suggestion = 'REMOVE_CANDIDATE' THEN reason ELSE 'OLD_VERSION_CONFIRMED' END,
                                    choice_source = 'USER',
                                    decision_status = ?,
                                    decision_actor = ?
                                WHERE id = ? AND scan_id = ?
                                """, new Object[]{CleaningModels.DecisionCarryStatus.CARRIED_OVER.name(), confirmedActor, m.getFileId(), scanId});
                        carried++;
                    }
                }
                modifiedMembers.addAll(members);
            }
        }
        if (!modifiedFamilies.isEmpty()) familyRepo.saveAll(modifiedFamilies);
        if (!modifiedMembers.isEmpty()) memberRepo.saveAll(modifiedMembers);
        writer.flush(jdbcTemplate);
        return new long[]{carried, review};
    }

    private CleaningDecisionEntity upsertDecision(String sha256, String realPath,
                                                  CleaningModels.HumanDecision decision,
                                                  String targetSha256, String targetRealPath,
                                                  String familyLabel, String reason,
                                                  String actor, String scanId) {
        List<CleaningDecisionEntity> existing = decisionRepo.findByRealPath(realPath);
        CleaningDecisionEntity match = existing.stream()
                .filter(e -> Objects.equals(e.getTargetRealPath(), targetRealPath))
                .findFirst().orElse(null);
        if (match != null) {
            match.setSha256(sha256);
            match.setDecision(decision);
            match.setTargetSha256(targetSha256);
            match.setFamilyLabel(familyLabel);
            match.setReason(reason);
            match.setActor(actor);
            match.setDecidedAt(Instant.now());
            match.setSourceScanId(scanId);
            return decisionRepo.save(match);
        }
        return decisionRepo.save(new CleaningDecisionEntity(
                sha256, realPath, decision, targetSha256, targetRealPath,
                familyLabel, reason, actor, Instant.now(), scanId));
    }

    private void markFileValidated(String scanId, long fileId, String actor) {
        jdbcTemplate.update("""
                UPDATE cleaning_files
                SET decision_status = ?, decision_actor = ?, choice_source = 'USER'
                WHERE id = ? AND scan_id = ?
                """, CleaningModels.DecisionCarryStatus.VALIDATED.name(), actor, fileId, scanId);
    }

    private Map<Long, CleaningScanFolderEntity> loadFolderMap(String scanId) {
        Map<Long, CleaningScanFolderEntity> map = new HashMap<>();
        for (CleaningScanFolderEntity f : folderRepo.findByScanIdOrderByPositionAsc(scanId)) {
            map.put(f.getId(), f);
        }
        return map;
    }

    private static CleaningModels.HumanDecision parseDecision(String raw) {
        try {
            return CleaningModels.HumanDecision.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Décision non prise en charge : " + raw
                    + " (valeurs autorisées : KEEP, REMOVE_PLANNED, IGNORE_GROUP, VERSION_OF, NOT_A_VERSION)");
        }
    }

    private static CleaningDtos.DecisionItem toDto(CleaningDecisionEntity e) {
        return new CleaningDtos.DecisionItem(
                e.getId(), e.getSha256(), e.getRealPath(), e.getDecision().name(),
                e.getTargetSha256(), e.getTargetRealPath(), e.getFamilyLabel(),
                e.getReason(), e.getActor(), e.getDecidedAt(), e.getSourceScanId());
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
