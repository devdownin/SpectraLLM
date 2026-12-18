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

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/**
 * Détection des familles d'anciennes versions (L6-2), classification de l'ordre (L6-3),
 * décisions sur les familles (L6-4) et gestion de la liste « Documents à archiver » (L6-6).
 *
 * <p>Garantie stricte V1 : ce service ne modifie jamais les fichiers sources ni la GED.
 * Une ancienne version confirmée reçoit {@code TO_ARCHIVE}, jamais {@code REMOVE_CANDIDATE}.</p>
 */
@Service
public class CleaningVersionService {

    private static final Logger log = LoggerFactory.getLogger(CleaningVersionService.class);
    private static final int LSH_VERSION_BANDS = 32;
    private static final int LSH_VERSION_ROWS = 4;

    public static class ExactCopyArchiveConflictException extends RuntimeException {
        private final Long referenceFileId;
        public ExactCopyArchiveConflictException(String message, Long referenceFileId) {
            super(message);
            this.referenceFileId = referenceFileId;
        }
        public Long getReferenceFileId() { return referenceFileId; }
    }

    public record VersionsPhaseStats(
            long totalFamilies,
            long established,
            long probable,
            long unknown,
            long pending,
            long oldVersionsInGed
    ) {}

    private final CleaningProperties properties;
    private final CleaningScanRepository scanRepo;
    private final CleaningVersionFamilyRepository familyRepo;
    private final CleaningVersionMemberRepository memberRepo;
    private final CleaningQueryService queryService;
    private final SharePointCleaningSource sharePointSource;
    private final CleaningDecisionService decisionService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper mapper;

    public CleaningVersionService(CleaningProperties properties,
                                  CleaningScanRepository scanRepo,
                                  CleaningVersionFamilyRepository familyRepo,
                                  CleaningVersionMemberRepository memberRepo,
                                  CleaningQueryService queryService,
                                  SharePointCleaningSource sharePointSource,
                                  CleaningDecisionService decisionService,
                                  JdbcTemplate jdbcTemplate,
                                  PlatformTransactionManager txManager) {
        this.properties = properties;
        this.scanRepo = scanRepo;
        this.familyRepo = familyRepo;
        this.memberRepo = memberRepo;
        this.queryService = queryService;
        this.sharePointSource = sharePointSource;
        this.decisionService = decisionService;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    private record FileSlot(
            long id,
            long folderId,
            String relativePath,
            String fileNameLower,
            String extension,
            long sizeBytes,
            Instant modifiedAt,
            String sha256,
            String textHash,
            int[] minhash,
            int shingleCount,
            String nameKey,
            String cleanLabel,
            CleaningVersionSignals.SignalPayload signals,
            boolean gedActive,
            List<FileSlot> companions // e.g., PDF sharing same textHash as DOCX
    ) {}

    // ── Phase VERSIONS (L6-2 & L6-3) ─────────────────────────────────────────

    /** Nombre d'étapes signalées à {@code progress} par {@link #runVersionsPhase(String, AtomicBoolean, LongConsumer)}. */
    public static final int VERSIONS_PHASE_STEPS = 6;

    public VersionsPhaseStats runVersionsPhase(String scanId, AtomicBoolean cancelled) {
        return runVersionsPhase(scanId, cancelled, step -> {});
    }

    public VersionsPhaseStats runVersionsPhase(String scanId, AtomicBoolean cancelled, LongConsumer progress) {
        double simThreshold = properties.getVersionSimilarityThreshold();
        int maxFamilySize = properties.getMaxFamilySize();

        // 1. Load candidate files (excluding EMPTY, TEMPORARY, UNREADABLE, CHANGED_DURING_SCAN)
        List<FileSlot> rawFiles = new ArrayList<>();
        jdbcTemplate.query("""
                SELECT id, folder_id, relative_path, file_name_lower, extension, size_bytes, modified_at,
                       sha256, text_hash, minhash, shingle_count, name_key, version_signals_json,
                       ged_known, ged_lifecycle
                FROM cleaning_files
                WHERE scan_id = ?
                  AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT'))
                  AND size_bytes > 0
                ORDER BY id ASC
                """, rs -> {
            Timestamp ts = rs.getTimestamp("modified_at");
            String relPath = rs.getString("relative_path");
            String fileNameLower = rs.getString("file_name_lower");
            CleaningVersionSignals.NameSignals ns = CleaningVersionSignals.parseFileName(relPath, fileNameLower);
            String sigJson = rs.getString("version_signals_json");
            CleaningVersionSignals.SignalPayload sig = (sigJson != null && !sigJson.isBlank())
                    ? CleaningVersionSignals.fromJson(sigJson)
                    : CleaningVersionSignals.extractSignals(ns, null, null);
            String nameKey = rs.getString("name_key");
            if (nameKey == null || nameKey.isBlank()) nameKey = ns.nameKey();
            boolean gedKnown = rs.getBoolean("ged_known");
            String gedLifecycle = rs.getString("ged_lifecycle");
            boolean gedActive = gedKnown && (gedLifecycle == null || !"ARCHIVED".equalsIgnoreCase(gedLifecycle));
            int sc = rs.getInt("shingle_count");
            if (rs.wasNull()) sc = 0;

            rawFiles.add(new FileSlot(
                    rs.getLong("id"),
                    rs.getLong("folder_id"),
                    relPath,
                    fileNameLower,
                    rs.getString("extension"),
                    rs.getLong("size_bytes"),
                    ts != null ? ts.toInstant() : null,
                    rs.getString("sha256"),
                    rs.getString("text_hash"),
                    CleaningMinHash.fromBytes(rs.getBytes("minhash")),
                    sc,
                    nameKey,
                    ns.cleanLabel(),
                    sig,
                    gedActive,
                    new ArrayList<>()));
        }, scanId);

        if (rawFiles.size() < 2 || cancelled.get()) {
            return new VersionsPhaseStats(0, 0, 0, 0, 0, 0);
        }

        progress.accept(1);
        // 2. Collapse exact copies (by sha256) and SAME_TEXT companions (e.g. DOCX + exported PDF = 1 version!)
        Map<String, FileSlot> bySha = new LinkedHashMap<>();
        for (FileSlot f : rawFiles) {
            String shaKey = (f.sha256() != null && !f.sha256().isBlank()) ? f.sha256() : ("id:" + f.id());
            bySha.putIfAbsent(shaKey, f);
        }
        List<FileSlot> uniqueBinaries = new ArrayList<>(bySha.values());

        Map<String, FileSlot> byText = new LinkedHashMap<>();
        List<FileSlot> slots = new ArrayList<>();
        for (FileSlot f : uniqueBinaries) {
            if (f.textHash() != null && !f.textHash().isBlank()) {
                FileSlot existing = byText.get(f.textHash());
                if (existing != null) {
                    // Prefer editable source (docx/txt) over pdf as primary slot, attach companion
                    existing.companions().add(f);
                    continue;
                }
                byText.put(f.textHash(), f);
            }
            slots.add(f);
        }

        if (slots.size() < 2 || cancelled.get()) {
            return new VersionsPhaseStats(0, 0, 0, 0, 0, 0);
        }

        int n = slots.size();
        // Adjacency list: slotIndex -> map(neighborIndex -> edgeConfirmedByRule)
        Map<Integer, Map<Integer, Boolean>> edges = new HashMap<>();

        progress.accept(2);
        // 3a. Name-based candidate edges (same non-blank nameKey with at least one explicit version/status marker)
        Map<String, List<Integer>> byNameKey = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String nk = slots.get(i).nameKey();
            if (nk != null && !nk.isBlank()) {
                byNameKey.computeIfAbsent(nk, k -> new ArrayList<>()).add(i);
            }
        }
        for (List<Integer> group : byNameKey.values()) {
            if (group.size() < 2) continue;
            boolean anyVersionMarker = group.stream()
                    .anyMatch(idx -> slots.get(idx).signals().hasVersionOrStatusMarker());
            if (!anyVersionMarker) continue;

            for (int i = 0; i < group.size(); i++) {
                int u = group.get(i);
                FileSlot su = slots.get(u);
                for (int j = i + 1; j < group.size(); j++) {
                    int v = group.get(j);
                    FileSlot sv = slots.get(v);
                    boolean confirmed = false;
                    if (su.minhash() != null && sv.minhash() != null) {
                        double score = similarityWithContainment(su, sv);
                        confirmed = score >= simThreshold;
                    }
                    edges.computeIfAbsent(u, k -> new HashMap<>()).merge(v, confirmed, Boolean::logicalOr);
                    edges.computeIfAbsent(v, k -> new HashMap<>()).merge(u, confirmed, Boolean::logicalOr);
                }
            }
        }

        progress.accept(3);
        // 3b. Broad MinHash LSH (32 bands x 4 rows, threshold 0.50) for renamed versions with explicit text link
        List<Integer> mhSlotIndices = new ArrayList<>();
        List<int[]> mhSigs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (slots.get(i).minhash() != null) {
                mhSlotIndices.add(i);
                mhSigs.add(slots.get(i).minhash());
            }
        }
        if (mhSigs.size() >= 2 && !cancelled.get()) {
            List<CleaningMinHash.CandidatePair> broadPairs = CleaningMinHash.findCandidatePairsLsh(
                    mhSigs, LSH_VERSION_BANDS, LSH_VERSION_ROWS, simThreshold);
            for (CleaningMinHash.CandidatePair p : broadPairs) {
                int u = mhSlotIndices.get(p.idxA());
                int v = mhSlotIndices.get(p.idxB());
                FileSlot su = slots.get(u);
                FileSlot sv = slots.get(v);
                if (Objects.equals(su.nameKey(), sv.nameKey())) continue; // already handled above
                boolean sameRef = su.signals().docRef() != null && Objects.equals(su.signals().docRef(), sv.signals().docRef());
                boolean supersedesLink = (su.signals().supersedesTarget() != null
                        && (Objects.equals(su.signals().supersedesTarget(), sv.signals().nameVersion())
                            || Objects.equals(su.signals().supersedesTarget(), sv.signals().textVersion())))
                        || (sv.signals().supersedesTarget() != null
                        && (Objects.equals(sv.signals().supersedesTarget(), su.signals().nameVersion())
                            || Objects.equals(sv.signals().supersedesTarget(), su.signals().textVersion())));
                boolean explicitLink = sameRef || supersedesLink;
                if (explicitLink) {
                    edges.computeIfAbsent(u, k -> new HashMap<>()).merge(v, true, Boolean::logicalOr);
                    edges.computeIfAbsent(v, k -> new HashMap<>()).merge(u, true, Boolean::logicalOr);
                }
            }
        }

        // 3c. Éditions annuelles (Budget_2023, Budget_2024_final) : même nom à l'année près ET texte proche.
        // Réservé aux fichiers sans autre lien, pour ne pas affaiblir une famille déjà ordonnée.
        Map<Integer, Integer> yearBySlot = new HashMap<>();
        Map<String, List<Integer>> byYearBase = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            if (edges.containsKey(i) || slots.get(i).minhash() == null) continue;
            CleaningVersionSignals.YearEdition ed = CleaningVersionSignals.parseYearEdition(slots.get(i).nameKey());
            if (ed == null) continue;
            yearBySlot.put(i, ed.year());
            byYearBase.computeIfAbsent(ed.baseKey(), k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> group : byYearBase.values()) {
            for (int i = 0; i < group.size() && !cancelled.get(); i++) {
                for (int j = i + 1; j < group.size(); j++) {
                    int u = group.get(i);
                    int v = group.get(j);
                    if (yearBySlot.get(u).equals(yearBySlot.get(v))
                            || similarityWithContainment(slots.get(u), slots.get(v)) < simThreshold) continue;
                    edges.computeIfAbsent(u, k -> new HashMap<>()).put(v, true);
                    edges.computeIfAbsent(v, k -> new HashMap<>()).put(u, true);
                }
            }
        }

        if (edges.isEmpty() || cancelled.get()) {
            return new VersionsPhaseStats(0, 0, 0, 0, 0, 0);
        }

        progress.accept(4);
        // 4. Connected components -> Families + Order classification (L6-3)
        boolean[] visited = new boolean[n];
        long totalFamilies = 0, establishedCount = 0, probableCount = 0, unknownCount = 0, oldInGed = 0;
        Set<Long> familyFileIds = new HashSet<>();
        List<Long> proposedOldFileIds = new ArrayList<>();

        for (int start : edges.keySet()) {
            if (visited[start] || cancelled.get()) continue;
            List<Integer> comp = new ArrayList<>();
            Deque<Integer> q = new ArrayDeque<>();
            visited[start] = true;
            q.add(start);
            while (!q.isEmpty()) {
                int cur = q.poll();
                comp.add(cur);
                for (int nb : edges.getOrDefault(cur, Map.of()).keySet()) {
                    if (!visited[nb]) {
                        visited[nb] = true;
                        q.add(nb);
                    }
                }
            }
            if (comp.size() < 2) continue;

            // Membership: CONFIRMED_BY_RULE only if <= maxFamilySize and at least one confirmed content edge
            boolean hasConfirmedEdge = false;
            for (int u : comp) {
                for (Boolean c : edges.getOrDefault(u, Map.of()).values()) {
                    if (Boolean.TRUE.equals(c)) { hasConfirmedEdge = true; break; }
                }
                if (hasConfirmedEdge) break;
            }
            CleaningModels.FamilyMembership membership = (comp.size() <= maxFamilySize && hasConfirmedEdge)
                    ? CleaningModels.FamilyMembership.CONFIRMED_BY_RULE
                    : CleaningModels.FamilyMembership.POSSIBLE;

            List<FileSlot> members = comp.stream().map(slots::get).toList();
            // Un fichier daté n'a de lien que par l'année (3c) : toute sa famille est faite d'éditions annuelles.
            OrderResult orderResult = yearBySlot.containsKey(comp.get(0))
                    ? orderByYear(comp, slots, yearBySlot)
                    : classifyOrder(members);

            String label = pickFamilyLabel(members);
            if (comp.size() > maxFamilySize) {
                String capNote = "Famille de plus de " + maxFamilySize + " versions : vérifier qu'il ne s'agit pas d'un modèle ou d'une série.";
                orderResult = new OrderResult(orderResult.status(), orderResult.rankedSlots(), orderResult.evidenceBySlotId(),
                        orderResult.contradictionNote() != null ? orderResult.contradictionNote() + " " + capNote : capNote);
            }

            boolean hasGedOld = false;
            boolean currentInGed = false;
            if (orderResult.status() != CleaningModels.OrderStatus.UNKNOWN) {
                for (int i = 0; i < orderResult.rankedSlots().size(); i++) {
                    FileSlot s = orderResult.rankedSlots().get(i);
                    boolean active = isSlotGedActive(s);
                    if (i == 0) currentInGed = active;
                    else if (active) hasGedOld = true;
                }
            }
            boolean gedAlertPriority = hasGedOld && !currentInGed;
            if (hasGedOld) oldInGed++;

            CleaningVersionFamilyEntity savedFamily = familyRepo.save(new CleaningVersionFamilyEntity(
                    scanId, label, membership, orderResult.status(),
                    hasGedOld, gedAlertPriority, members.size(), orderResult.contradictionNote()));

            List<CleaningVersionMemberEntity> memberEntities = new ArrayList<>();
            List<FileSlot> ordered = orderResult.rankedSlots();
            for (int i = 0; i < ordered.size(); i++) {
                FileSlot slot = ordered.get(i);
                Integer rank = orderResult.status() == CleaningModels.OrderStatus.UNKNOWN ? null : (i + 1);
                CleaningModels.VersionRole role = orderResult.status() == CleaningModels.OrderStatus.UNKNOWN
                        ? CleaningModels.VersionRole.UNORDERED
                        : (i == 0 ? CleaningModels.VersionRole.CURRENT : CleaningModels.VersionRole.OLD);
                String ev = orderResult.evidenceBySlotId().getOrDefault(slot.id(), "");
                memberEntities.add(new CleaningVersionMemberEntity(
                        savedFamily.getId(), scanId, slot.id(), rank, role, ev, CleaningModels.ChoiceSource.RULE));
                familyFileIds.add(slot.id());
                for (FileSlot compFile : slot.companions()) familyFileIds.add(compFile.id());
                if (role == CleaningModels.VersionRole.OLD) {
                    proposedOldFileIds.add(slot.id());
                }
            }
            memberRepo.saveAll(memberEntities);

            totalFamilies++;
            switch (orderResult.status()) {
                case ESTABLISHED -> establishedCount++;
                case PROBABLE -> probableCount++;
                case UNKNOWN -> unknownCount++;
            }
        }

        progress.accept(5);
        // 5. Mark proposed OLD versions as REVIEW (ONLY where suggestion = NO_ACTION, NEVER REMOVE_CANDIDATE!)
        if (!proposedOldFileIds.isEmpty()) {
            List<Object[]> batch = proposedOldFileIds.stream()
                    .map(id -> new Object[]{CleaningModels.Suggestion.REVIEW.name(), "OLD_VERSION_PROPOSED", id})
                    .toList();
            txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate("""
                    UPDATE cleaning_files
                    SET suggestion = ?, reason = ?
                    WHERE id = ? AND suggestion = 'NO_ACTION'
                    """, batch));
        }

        progress.accept(6);
        // 6. Deduplicate NEAR_COPY relations for pairs already shown in a version family (§4.15.6)
        if (!familyFileIds.isEmpty()) {
            // 6a. Fetch native SharePoint version counts ONLY for SharePoint members of version families (§4.16.5)
            Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);
            Long[] famIdsArr = familyFileIds.toArray(Long[]::new);
            List<Object[]> nativeUpdates = new ArrayList<>();
            jdbcTemplate.query("""
                    SELECT id, folder_id, external_id FROM cleaning_files
                    WHERE scan_id = ? AND id = ANY(?) AND external_id IS NOT NULL
                    """, rs -> {
                long fid = rs.getLong(1);
                CleaningScanFolderEntity folder = folderById.get(rs.getLong(2));
                String extId = rs.getString(3);
                if (folder != null && folder.getSourceType() == CleaningModels.SourceType.SHAREPOINT && extId.contains(":")) {
                    int sep = extId.indexOf(':');
                    SharePointCleaningSource.NativeVersions nv = sharePointSource.fetchNativeVersions(
                            folder.getConnectionId(), extId.substring(0, sep), extId.substring(sep + 1));
                    if (nv != null) nativeUpdates.add(new Object[]{nv.count(), nv.olderVersionsBytes(), fid});
                }
            }, scanId, (Object) famIdsArr);
            if (!nativeUpdates.isEmpty()) {
                txTemplate.executeWithoutResult(st -> jdbcTemplate.batchUpdate(
                        "UPDATE cleaning_files SET native_version_count = ?, native_versions_bytes = ? WHERE id = ?",
                        nativeUpdates));
            }

            txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                    DELETE FROM cleaning_relations r
                    WHERE r.scan_id = ?
                      AND r.relation_type = 'NEAR_COPY'
                      AND EXISTS (
                          SELECT 1 FROM cleaning_version_members m1
                          JOIN cleaning_version_members m2 ON m1.family_id = m2.family_id
                          WHERE m1.scan_id = r.scan_id
                            AND m1.file_id = r.reference_file_id
                            AND m2.file_id = r.file_id
                      )
                    """, scanId));
        }

        return new VersionsPhaseStats(totalFamilies, establishedCount, probableCount, unknownCount, totalFamilies, oldInGed);
    }

    private record OrderResult(
            CleaningModels.OrderStatus status,
            List<FileSlot> rankedSlots,
            Map<Long, String> evidenceBySlotId,
            String contradictionNote
    ) {}

    /**
     * Classifie l'ordre des versions selon §4.15.2 :
     * - Indices FORTS : version dans le texte, « annule et remplace », date d'effet, numéro de version dans le nom.
     * - Indices MOYENS : date de modification interne (DOCX/PDF), révision DOCX.
     * - Indices FAIBLES : mot d'état (brouillon/final), dossier Archives, date fichier OS.
     * La date fichier OS seule ne classe JAMAIS aucune version comme ancienne (-> UNKNOWN).
     */
    private OrderResult classifyOrder(List<FileSlot> members) {
        Map<Long, String> evidence = new HashMap<>();

        // 1. Check intra-file strong contradiction (e.g. filename says v3 while text says version 2)
        for (FileSlot m : members) {
            String nv = m.signals().nameVersion();
            String tv = m.signals().textVersion();
            if (nv != null && tv != null && CleaningVersionSignals.compareVersionStrings(nv, tv) != 0) {
                String note = "Le nom indique v" + nv + ", mais le texte indique version " + tv + ".";
                for (FileSlot s : members) evidence.put(s.id(), buildEvidenceLabel(s));
                return new OrderResult(CleaningModels.OrderStatus.UNKNOWN, members, evidence, note);
            }
        }

        // 2. Check if STRONG signals provide a clear ordering (at least 2 distinct strong keys)
        boolean anyStrongDiff = false;
        List<FileSlot> strongOrdered = new ArrayList<>(members);
        strongOrdered.sort((a, b) -> -compareStrong(a, b)); // descending (newest first)
        for (int i = 0; i < strongOrdered.size() - 1; i++) {
            if (compareStrong(strongOrdered.get(i), strongOrdered.get(i + 1)) != 0) {
                anyStrongDiff = true;
                break;
            }
        }

        if (anyStrongDiff) {
            // Check contradiction between STRONG and MEDIUM signals
            for (int i = 0; i < strongOrdered.size(); i++) {
                for (int j = i + 1; j < strongOrdered.size(); j++) {
                    FileSlot newer = strongOrdered.get(i);
                    FileSlot older = strongOrdered.get(j);
                    int sCmp = compareStrong(newer, older);
                    int mCmp = compareMedium(newer, older);
                    if (sCmp > 0 && mCmp < 0) {
                        String note = "Contradiction entre le numéro de version et la date interne du document.";
                        for (FileSlot s : members) evidence.put(s.id(), buildEvidenceLabel(s));
                        return new OrderResult(CleaningModels.OrderStatus.UNKNOWN, members, evidence, note);
                    }
                }
            }
            // Check if contradicted only by a WEAK signal (e.g. inverted OS mtime) -> PROBABLE, else ESTABLISHED
            boolean weakContradiction = false;
            for (int i = 0; i < strongOrdered.size() - 1; i++) {
                FileSlot newer = strongOrdered.get(i);
                FileSlot older = strongOrdered.get(i + 1);
                if (newer.modifiedAt() != null && older.modifiedAt() != null
                        && newer.modifiedAt().isBefore(older.modifiedAt())) {
                    weakContradiction = true;
                    break;
                }
            }
            for (FileSlot s : strongOrdered) evidence.put(s.id(), buildEvidenceLabel(s));
            CleaningModels.OrderStatus st = weakContradiction
                    ? CleaningModels.OrderStatus.PROBABLE
                    : CleaningModels.OrderStatus.ESTABLISHED;
            return new OrderResult(st, strongOrdered, evidence, null);
        }

        // 3. No STRONG signal distinguishes versions -> check MEDIUM signals (internalModifiedDate, docxRevision)
        boolean anyMediumDiff = false;
        List<FileSlot> mediumOrdered = new ArrayList<>(members);
        mediumOrdered.sort((a, b) -> -compareMedium(a, b));
        for (int i = 0; i < mediumOrdered.size() - 1; i++) {
            if (compareMedium(mediumOrdered.get(i), mediumOrdered.get(i + 1)) != 0) {
                anyMediumDiff = true;
                break;
            }
        }
        if (anyMediumDiff) {
            for (FileSlot s : mediumOrdered) evidence.put(s.id(), buildEvidenceLabel(s));
            return new OrderResult(CleaningModels.OrderStatus.PROBABLE, mediumOrdered, evidence, null);
        }

        // 4. WEAK signals only (file mtime, status word, archive folder) -> NEVER mark as OLD (§4.15.2)!
        for (FileSlot s : members) evidence.put(s.id(), buildEvidenceLabel(s));
        return new OrderResult(CleaningModels.OrderStatus.UNKNOWN, members, evidence, null);
    }

    /**
     * Ordre des éditions annuelles, jamais ESTABLISHED : l'édition précédente peut rester à conserver,
     * chaque famille demande donc une confirmation individuelle.
     */
    private static OrderResult orderByYear(List<Integer> comp, List<FileSlot> slots, Map<Integer, Integer> yearBySlot) {
        List<Integer> sorted = new ArrayList<>(comp);
        sorted.sort(Comparator.comparing((Integer i) -> yearBySlot.get(i)).reversed());
        Map<Long, String> evidence = new HashMap<>();
        for (int i : sorted) evidence.put(slots.get(i).id(), "Année " + yearBySlot.get(i) + " dans le nom");
        boolean distinctYears = sorted.stream().map(yearBySlot::get).distinct().count() == sorted.size();
        return new OrderResult(
                distinctYears ? CleaningModels.OrderStatus.PROBABLE : CleaningModels.OrderStatus.UNKNOWN,
                sorted.stream().map(slots::get).toList(), evidence,
                "Éditions annuelles : vérifiez que les années précédentes ne sont plus à conserver.");
    }

    private static int compareStrong(FileSlot a, FileSlot b) {
        String va = a.signals().textVersion() != null ? a.signals().textVersion() : a.signals().nameVersion();
        String vb = b.signals().textVersion() != null ? b.signals().textVersion() : b.signals().nameVersion();
        if (va != null && vb != null) {
            int cmp = CleaningVersionSignals.compareVersionStrings(va, vb);
            if (cmp != 0) return cmp;
        } else if (va != null || vb != null) {
            // A versioned file (e.g. v2) is newer than an unversioned base file when same nameKey
            return va != null ? 1 : -1;
        }
        // Supersedes mention pointing to the other's version
        if (a.signals().supersedesMention() && !b.signals().supersedesMention()) return 1;
        if (b.signals().supersedesMention() && !a.signals().supersedesMention()) return -1;

        String ea = a.signals().effectiveDate();
        String eb = b.signals().effectiveDate();
        if (ea != null && eb != null) {
            int cmp = ea.compareTo(eb);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static int compareMedium(FileSlot a, FileSlot b) {
        String ma = a.signals().internalModifiedDate();
        String mb = b.signals().internalModifiedDate();
        if (ma != null && mb != null) {
            int cmp = Instant.parse(ma).compareTo(Instant.parse(mb));
            if (cmp != 0) return cmp;
        }
        Integer ra = a.signals().docxRevision();
        Integer rb = b.signals().docxRevision();
        if (ra != null && rb != null) {
            int cmp = Integer.compare(ra, rb);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static String buildEvidenceLabel(FileSlot s) {
        List<String> parts = new ArrayList<>();
        if (s.signals().supersedesMention()) {
            parts.add(s.signals().supersedesTarget() != null
                    ? "Mention « annule et remplace v" + s.signals().supersedesTarget() + " »"
                    : "Mention « annule et remplace »");
        }
        if (s.signals().textVersion() != null) parts.add("Version texte " + s.signals().textVersion());
        if (s.signals().nameVersion() != null) parts.add("Version nom v" + s.signals().nameVersion());
        if (s.signals().effectiveDate() != null) parts.add("Date d'effet " + s.signals().effectiveDate());
        if (s.signals().internalModifiedDate() != null) parts.add("Date interne " + s.signals().internalModifiedDate().substring(0, 10));
        if (s.signals().docxRevision() != null) parts.add("Révision DOCX #" + s.signals().docxRevision());
        if (s.signals().statusWord() != null) parts.add("Statut " + s.signals().statusWord());
        if (s.signals().inArchiveFolder()) parts.add("Dossier archives");
        return parts.isEmpty() ? "Nom de base commun" : String.join(" · ", parts);
    }

    private static double similarityWithContainment(FileSlot a, FileSlot b) {
        double jaccard = CleaningMinHash.estimateJaccard(a.minhash(), b.minhash());
        if (a.shingleCount() > 0 && b.shingleCount() > 0) {
            int minSc = Math.min(a.shingleCount(), b.shingleCount());
            double containment = Math.min(1.0, jaccard * (a.shingleCount() + b.shingleCount()) / (2.0 * minSc));
            return Math.max(jaccard, containment);
        }
        return jaccard;
    }

    private static boolean isSlotGedActive(FileSlot s) {
        if (s.gedActive()) return true;
        for (FileSlot c : s.companions()) if (c.gedActive()) return true;
        return false;
    }

    private static String pickFamilyLabel(List<FileSlot> members) {
        return members.stream()
                .map(FileSlot::cleanLabel)
                .filter(l -> l != null && !l.isBlank())
                .min(Comparator.comparingInt(String::length))
                .orElse("Famille de versions");
    }

    // ── Query & Actions API (L6-4 & L6-6) ────────────────────────────────────

    public CleaningDtos.CursorPage<CleaningDtos.VersionFamilyDto> listFamilies(
            String scanId, String orderFilter, String statusFilter, Long folderId, String q, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(100, limit <= 0 ? 50 : limit));
        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);

        StringBuilder where = new StringBuilder(" WHERE vf.scan_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        if (orderFilter != null && !orderFilter.isBlank()) {
            where.append(" AND vf.order_status = ? ");
            params.add(orderFilter.trim().toUpperCase(Locale.ROOT));
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            where.append(" AND vf.user_status = ? ");
            params.add(statusFilter.trim().toUpperCase(Locale.ROOT));
        }
        if (folderId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM cleaning_version_members m JOIN cleaning_files f ON f.id = m.file_id WHERE m.family_id = vf.id AND f.folder_id = ?) ");
            params.add(folderId);
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" AND (LOWER(vf.label) LIKE ? ESCAPE '\\' OR EXISTS (SELECT 1 FROM cleaning_version_members m JOIN cleaning_files f ON f.id = m.file_id WHERE m.family_id = vf.id AND (f.file_name_lower LIKE ? ESCAPE '\\' OR f.relative_path_lower LIKE ? ESCAPE '\\'))) ");
            params.add(like);
            params.add(like);
            params.add(like);
        }

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_version_families vf" + where, Long.class, params.toArray());
        long totalCount = total != null ? total : 0L;

        record FamilyPageKey(long id, int hasGedOldInt, int gedAlertInt, int orderRank) {}
        FamilyCursor ck = decodeFamilyCursor(cursor);

        StringBuilder pageSql = new StringBuilder("""
                SELECT sub.id, sub.has_ged_old_int, sub.ged_alert_int, sub.order_rank
                FROM (
                    SELECT vf.id,
                           CASE WHEN vf.has_ged_old THEN 1 ELSE 0 END AS has_ged_old_int,
                           CASE WHEN vf.ged_alert_priority THEN 1 ELSE 0 END AS ged_alert_int,
                           CASE vf.order_status WHEN 'ESTABLISHED' THEN 0 WHEN 'PROBABLE' THEN 1 ELSE 2 END AS order_rank
                    FROM cleaning_version_families vf
                """)
                .append(where)
                .append(" ) sub ");

        List<Object> pageParams = new ArrayList<>(params);
        if (ck != null) {
            pageSql.append("""
                    WHERE (
                        sub.has_ged_old_int < ?
                        OR (sub.has_ged_old_int = ? AND sub.ged_alert_int < ?)
                        OR (sub.has_ged_old_int = ? AND sub.ged_alert_int = ? AND sub.order_rank > ?)
                        OR (sub.has_ged_old_int = ? AND sub.ged_alert_int = ? AND sub.order_rank = ? AND sub.id > ?)
                    )
                    """);
            pageParams.add(ck.hasGedOldInt());
            pageParams.add(ck.hasGedOldInt());
            pageParams.add(ck.gedAlertInt());
            pageParams.add(ck.hasGedOldInt());
            pageParams.add(ck.gedAlertInt());
            pageParams.add(ck.orderRank());
            pageParams.add(ck.hasGedOldInt());
            pageParams.add(ck.gedAlertInt());
            pageParams.add(ck.orderRank());
            pageParams.add(ck.id());
        }
        // Sort: GED old versions first, then ESTABLISHED, PROBABLE, UNKNOWN (§4.15.6)
        pageSql.append(" ORDER BY sub.has_ged_old_int DESC, sub.ged_alert_int DESC, sub.order_rank ASC, sub.id ASC LIMIT ? ");
        pageParams.add(safeLimit + 1);

        List<FamilyPageKey> pageKeys = jdbcTemplate.query(
                pageSql.toString(),
                (rs, i) -> new FamilyPageKey(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)),
                pageParams.toArray());

        boolean hasMore = pageKeys.size() > safeLimit;
        List<FamilyPageKey> pageSlice = hasMore ? pageKeys.subList(0, safeLimit) : pageKeys;
        List<Long> pageIds = pageSlice.stream().map(FamilyPageKey::id).toList();

        List<CleaningDtos.VersionFamilyDto> items = toFamilyDtos(scanId, pageIds, folderById);

        String nextCursor = null;
        if (hasMore && !pageSlice.isEmpty()) {
            FamilyPageKey last = pageSlice.get(pageSlice.size() - 1);
            nextCursor = encodeFamilyCursor(last.hasGedOldInt(), last.gedAlertInt(), last.orderRank(), last.id());
        }
        return new CleaningDtos.CursorPage<>(items, nextCursor, null, totalCount);
    }

    public CleaningDtos.VersionFamilyDto patchFamily(String scanId, long familyId, CleaningDtos.FamilyPatchRequest req) {
        return patchFamily(scanId, familyId, req, "api");
    }

    public CleaningDtos.VersionFamilyDto patchFamily(String scanId, long familyId, CleaningDtos.FamilyPatchRequest req, String actor) {
        requireEditableScan(scanId);
        CleaningVersionFamilyEntity family = familyRepo.findByIdAndScanId(familyId, scanId)
                .orElseThrow(() -> new NoSuchElementException("Famille introuvable : " + familyId));
        if (req == null || req.action() == null || req.action().isBlank()) {
            throw new IllegalArgumentException("Action requise (CONFIRM, REJECT, SET_CURRENT, REORDER, REMOVE_MEMBER).");
        }
        String action = req.action().trim().toUpperCase(Locale.ROOT);
        List<CleaningVersionMemberEntity> members = memberRepo.findByFamilyIdOrderByVersionRankAscIdAsc(familyId);

        txTemplate.executeWithoutResult(st -> {
            switch (action) {
                case "CONFIRM" -> {
                    family.setUserStatus(CleaningModels.FamilyUserStatus.CONFIRMED);
                    family.setProposedNewCurrentFileId(null);
                    familyRepo.save(family);
                    applyConfirmedFamilyToArchive(scanId, members);
                }
                case "REJECT" -> {
                    family.setUserStatus(CleaningModels.FamilyUserStatus.REJECTED);
                    family.setProposedNewCurrentFileId(null);
                    familyRepo.save(family);
                    // Remove ONLY family-sourced TO_ARCHIVE items; preserve manual USER_ARCHIVE (§5.2 / L6-6)!
                    for (CleaningVersionMemberEntity m : members) {
                        jdbcTemplate.update("""
                                UPDATE cleaning_files
                                SET suggestion = 'NO_ACTION', reason = NULL
                                WHERE id = ? AND scan_id = ?
                                  AND suggestion = 'TO_ARCHIVE'
                                  AND reason = 'OLD_VERSION_CONFIRMED'
                                """, m.getFileId(), scanId);
                    }
                }
                case "SET_CURRENT" -> {
                    if (req.currentFileId() == null) throw new IllegalArgumentException("currentFileId requis");
                    boolean found = members.stream().anyMatch(m -> Objects.equals(m.getFileId(), req.currentFileId()));
                    if (!found) throw new IllegalArgumentException("Fichier absent de la famille");
                    int rank = 2;
                    for (CleaningVersionMemberEntity m : members) {
                        if (Objects.equals(m.getFileId(), req.currentFileId())) {
                            m.setRole(CleaningModels.VersionRole.CURRENT);
                            m.setVersionRank(1);
                            m.setChoiceSource(CleaningModels.ChoiceSource.USER);
                            // If previously marked OLD_VERSION_CONFIRMED, un-archive it!
                            jdbcTemplate.update("""
                                    UPDATE cleaning_files SET suggestion = 'NO_ACTION', reason = NULL
                                    WHERE id = ? AND scan_id = ? AND suggestion = 'TO_ARCHIVE' AND reason = 'OLD_VERSION_CONFIRMED'
                                    """, m.getFileId(), scanId);
                        } else {
                            m.setRole(CleaningModels.VersionRole.OLD);
                            m.setVersionRank(rank++);
                            m.setChoiceSource(CleaningModels.ChoiceSource.USER);
                        }
                    }
                    memberRepo.saveAll(members);
                    family.setProposedNewCurrentFileId(null);
                    familyRepo.save(family);
                    if (family.getUserStatus() == CleaningModels.FamilyUserStatus.CONFIRMED) {
                        applyConfirmedFamilyToArchive(scanId, members);
                    }
                }
                case "REORDER" -> {
                    if (req.orderedFileIds() == null || req.orderedFileIds().isEmpty()) {
                        throw new IllegalArgumentException("orderedFileIds requis");
                    }
                    Map<Long, CleaningVersionMemberEntity> byFile = new HashMap<>();
                    for (CleaningVersionMemberEntity m : members) byFile.put(m.getFileId(), m);
                    int rank = 1;
                    for (Long fid : req.orderedFileIds()) {
                        CleaningVersionMemberEntity m = byFile.get(fid);
                        if (m != null) {
                            m.setVersionRank(rank);
                            m.setRole(rank == 1 ? CleaningModels.VersionRole.CURRENT : CleaningModels.VersionRole.OLD);
                            m.setChoiceSource(CleaningModels.ChoiceSource.USER);
                            rank++;
                        }
                    }
                    memberRepo.saveAll(members);
                    family.setProposedNewCurrentFileId(null);
                    familyRepo.save(family);
                    if (family.getUserStatus() == CleaningModels.FamilyUserStatus.CONFIRMED) {
                        applyConfirmedFamilyToArchive(scanId, members);
                    }
                }
                case "REMOVE_MEMBER" -> {
                    if (req.fileId() == null) throw new IllegalArgumentException("fileId requis");
                    members.stream()
                            .filter(m -> Objects.equals(m.getFileId(), req.fileId()))
                            .findFirst()
                            .ifPresent(m -> {
                                memberRepo.delete(m);
                                jdbcTemplate.update("""
                                        UPDATE cleaning_files SET suggestion = 'NO_ACTION', reason = NULL
                                        WHERE id = ? AND scan_id = ? AND suggestion = 'TO_ARCHIVE' AND reason = 'OLD_VERSION_CONFIRMED'
                                        """, m.getFileId(), scanId);
                                family.setMemberCount(Math.max(0, family.getMemberCount() - 1));
                                familyRepo.save(family);
                            });
                }
                default -> throw new IllegalArgumentException("Action non prise en charge : " + action);
            }
        });

        if ("CONFIRM".equals(action) || "REJECT".equals(action)) {
            List<CleaningVersionMemberEntity> updatedMembers = memberRepo.findByFamilyIdOrderByVersionRankAscIdAsc(familyId);
            decisionService.persistVersionFamilyDecision(scanId, familyRepo.findById(familyId).orElse(family), updatedMembers, action, actor);
        }

        recomputeVersionAndArchiveSummary(scanId);
        return toFamilyDto(familyRepo.findById(familyId).orElseThrow(), queryService.loadFolderMap(scanId));
    }

    /**
     * Confirmation en lot strictement réservée aux familles à l'ordre ESTABLISHED (L6-4 — §4.15.3).
     */
    public CleaningDtos.BatchConfirmResult confirmEstablishedBatch(String scanId) {
        requireEditableScan(scanId);
        List<CleaningVersionFamilyEntity> targets = familyRepo.findByScanId(scanId).stream()
                .filter(f -> f.getUserStatus() == CleaningModels.FamilyUserStatus.PENDING
                        && f.getOrderStatus() == CleaningModels.OrderStatus.ESTABLISHED)
                .toList();

        long[] archivedNow = {0L};
        txTemplate.executeWithoutResult(st -> {
            for (CleaningVersionFamilyEntity f : targets) {
                f.setUserStatus(CleaningModels.FamilyUserStatus.CONFIRMED);
                familyRepo.save(f);
                List<CleaningVersionMemberEntity> members = memberRepo.findByFamilyIdOrderByVersionRankAscIdAsc(f.getId());
                archivedNow[0] += applyConfirmedFamilyToArchive(scanId, members);
            }
        });

        // Comme une confirmation individuelle : reprise dans les analyses suivantes.
        for (CleaningVersionFamilyEntity f : targets) {
            decisionService.persistVersionFamilyDecision(scanId, f,
                    memberRepo.findByFamilyIdOrderByVersionRankAscIdAsc(f.getId()), "CONFIRM", null);
        }

        long[] totals = recomputeVersionAndArchiveSummary(scanId);
        return new CleaningDtos.BatchConfirmResult(targets.size(), archivedNow[0], totals[0], totals[1]);
    }

    /** Filtres de la liste « À archiver », partagés par l'écran et l'export Excel. */
    public record ArchiveFilter(Long folderId, String origin, Boolean ged, String q) {

        public static final ArchiveFilter NONE = new ArchiveFilter(null, null, null, null);

        public boolean active() {
            return folderId != null || (origin != null && !origin.isBlank()) || ged != null
                    || (q != null && !q.isBlank());
        }

        /** Conditions sur {@code cleaning_files f}. */
        void appendTo(StringBuilder where, List<Object> params) {
            if (folderId != null) {
                where.append(" AND f.folder_id = ? ");
                params.add(folderId);
            }
            if ("MANUAL".equalsIgnoreCase(origin)) {
                where.append(" AND f.reason = 'USER_ARCHIVE' ");
            } else if ("VERSION_FAMILY".equalsIgnoreCase(origin)) {
                where.append(" AND (f.reason IS NULL OR f.reason <> 'USER_ARCHIVE') ");
            }
            if (Boolean.TRUE.equals(ged)) {
                where.append(" AND f.ged_known = TRUE AND (f.ged_lifecycle IS NULL OR f.ged_lifecycle <> 'ARCHIVED') ");
            } else if (Boolean.FALSE.equals(ged)) {
                where.append(" AND (f.ged_known = FALSE OR f.ged_lifecycle = 'ARCHIVED') ");
            }
            if (q != null && !q.isBlank()) {
                String like = "%" + CleaningQueryService.escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";
                where.append(" AND (f.file_name_lower LIKE ? ESCAPE '\\' OR f.relative_path_lower LIKE ? ESCAPE '\\') ");
                params.add(like);
                params.add(like);
            }
        }
    }

    public CleaningDtos.ArchiveListResponse listArchive(
            String scanId, ArchiveFilter filter, String sort, String cursor, int limit) {
        return listArchive(scanId, filter, sort, null, cursor, limit);
    }

    /** {@code dir} : « asc » ou « desc » ; sinon l'ordre habituel de la colonne (taille décroissante). */
    public CleaningDtos.ArchiveListResponse listArchive(
            String scanId, ArchiveFilter filter, String sort, String dir, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(100, limit <= 0 ? 50 : limit));
        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);

        // Unfiltered header totals (do NOT change with filters — §4.15.7)
        Map<String, Object> globalTotals = jdbcTemplate.queryForMap("""
                SELECT COUNT(*) AS cnt, COALESCE(SUM(size_bytes), 0) AS bytes
                FROM cleaning_files
                WHERE scan_id = ? AND suggestion = 'TO_ARCHIVE'
                """, scanId);
        long totalCount = ((Number) globalTotals.get("CNT")).longValue();
        long totalBytes = ((Number) globalTotals.get("BYTES")).longValue();

        Long pendingFamilies = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cleaning_version_families
                WHERE scan_id = ? AND user_status = 'PENDING'
                """, Long.class, scanId);
        long pendingCount = pendingFamilies != null ? pendingFamilies : 0L;

        // Filtered query
        StringBuilder where = new StringBuilder(" WHERE f.scan_id = ? AND f.suggestion = 'TO_ARCHIVE' ");
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        filter.appendTo(where, params);

        Long displayed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files f" + where, Long.class, params.toArray());
        long displayedCount = displayed != null ? displayed : 0L;

        String column = sort != null ? sort.toLowerCase(Locale.ROOT) : "folder";
        boolean desc = "desc".equalsIgnoreCase(dir) || (!"asc".equalsIgnoreCase(dir) && "size".equals(column));
        String way = desc ? " DESC" : " ASC";
        String orderBy = " ORDER BY " + switch (column) {
            case "name" -> "f.file_name_lower" + way;
            case "date" -> "f.modified_at" + way + " NULLS LAST";
            case "size" -> "f.size_bytes" + way;
            default -> "f.folder_id" + way + ", f.relative_path_lower" + way;
        } + ", f.id ASC ";

        long offset = decodeOffset(cursor);
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(safeLimit + 1);
        pageParams.add(offset);

        List<CleaningDtos.FileItem> rows = jdbcTemplate.query(
                "SELECT f.* FROM cleaning_files f" + where + orderBy + " LIMIT ? OFFSET ?",
                (rs, i) -> queryService.mapFileRow(rs, folderById),
                pageParams.toArray());

        boolean hasMore = rows.size() > safeLimit;
        List<CleaningDtos.FileItem> pageRows = hasMore ? rows.subList(0, safeLimit) : rows;

        // Batch-load family & current version info for this page
        Map<Long, CurrentVersionInfo> currentByFileId = loadCurrentVersionInfoForFiles(scanId, pageRows, folderById);

        List<CleaningDtos.ArchiveFileItem> items = new ArrayList<>(pageRows.size());
        for (CleaningDtos.FileItem item : pageRows) {
            String itemOrigin = "USER_ARCHIVE".equals(item.reason()) ? "MANUAL" : "VERSION_FAMILY";
            CurrentVersionInfo cur = currentByFileId.get(item.id());
            boolean gedActive = item.gedKnown() && (item.gedLifecycle() == null || !"ARCHIVED".equalsIgnoreCase(item.gedLifecycle()));
            items.add(new CleaningDtos.ArchiveFileItem(
                    item,
                    itemOrigin,
                    cur != null ? cur.familyId() : null,
                    cur != null ? cur.currentName() : null,
                    cur != null ? cur.currentDisplayPath() : null,
                    gedActive));
        }

        String nextCursor = hasMore ? encodeOffset(offset + safeLimit) : null;
        return new CleaningDtos.ArchiveListResponse(
                totalCount, totalBytes, displayedCount, pendingCount, items, nextCursor);
    }

    public Map<String, Object> addManualArchive(String scanId, long fileId) {
        requireEditableScan(scanId);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, suggestion, reference_file_id FROM cleaning_files WHERE scan_id = ? AND id = ?",
                scanId, fileId);
        if (rows.isEmpty()) throw new NoSuchElementException("Fichier introuvable : " + fileId);

        String currentSugg = (String) rows.get(0).get("SUGGESTION");
        if (CleaningModels.Suggestion.REMOVE_CANDIDATE.name().equals(currentSugg)) {
            Number refNum = (Number) rows.get(0).get("REFERENCE_FILE_ID");
            throw new ExactCopyArchiveConflictException(
                    "Une copie exacte en trop ne s'ajoute pas à la liste d'archivage : ajoutez plutôt l'exemplaire à garder.",
                    refNum != null ? refNum.longValue() : null);
        }

        txTemplate.executeWithoutResult(st -> jdbcTemplate.update("""
                UPDATE cleaning_files
                SET suggestion = 'TO_ARCHIVE', reason = 'USER_ARCHIVE', choice_source = 'USER'
                WHERE scan_id = ? AND id = ?
                """, scanId, fileId));

        long[] totals = recomputeVersionAndArchiveSummary(scanId);
        return Map.of("scanId", scanId, "fileId", fileId, "archiveCount", totals[0], "archiveBytes", totals[1]);
    }

    public static final int MAX_BULK_IDS = 1_000;

    /**
     * Ajoute ou retire plusieurs documents : soit les {@code fileIds} cochés, soit tous ceux des critères
     * (documents anciens pour ADD, filtres de la liste pour REMOVE). {@code expectedCount} est le nombre
     * affiché à l'écran : s'il a changé, rien n'est modifié.
     */
    public CleaningDtos.ArchiveBulkResult bulkArchive(String scanId, CleaningDtos.ArchiveBulkRequest req) {
        requireEditableScan(scanId);
        boolean add = "ADD".equalsIgnoreCase(req.action());
        if (!add && !"REMOVE".equalsIgnoreCase(req.action())) {
            throw new IllegalArgumentException("Action attendue : ADD ou REMOVE.");
        }
        StringBuilder where = new StringBuilder(" WHERE f.scan_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(scanId);
        // Une copie exacte en trop ne s'archive pas : c'est l'exemplaire à garder qui compte (§4.15.3).
        where.append(add
                ? " AND (f.suggestion IS NULL OR f.suggestion NOT IN ('REMOVE_CANDIDATE', 'TO_ARCHIVE')) "
                : " AND f.suggestion = 'TO_ARCHIVE' ");
        boolean byIds = req.fileIds() != null;
        if (byIds) {
            List<Long> ids = req.fileIds().stream().filter(Objects::nonNull).distinct().toList();
            if (ids.isEmpty() || ids.size() > MAX_BULK_IDS) {
                throw new IllegalArgumentException("Sélectionnez entre 1 et " + MAX_BULK_IDS + " documents.");
            }
            where.append(" AND f.id IN (").append(String.join(", ", Collections.nCopies(ids.size(), "?"))).append(") ");
            params.addAll(ids);
        } else {
            if (req.expectedCount() == null) {
                throw new IllegalArgumentException("expectedCount est requis pour une action sur toute la liste.");
            }
            if (add) {
                if (req.olderThanYears() == null) {
                    throw new IllegalArgumentException("olderThanYears est requis pour ajouter sans sélection.");
                }
                CleaningQueryService.appendNotModifiedSince(where, params, req.olderThanYears());
            }
            new ArchiveFilter(req.folderId(), add ? null : req.origin(), add ? null : req.ged(), req.q())
                    .appendTo(where, params);
        }
        String update = add
                ? "UPDATE cleaning_files f SET suggestion = 'TO_ARCHIVE', reason = 'USER_ARCHIVE', choice_source = 'USER'"
                : "UPDATE cleaning_files f SET suggestion = 'NO_ACTION', reason = NULL, choice_source = 'USER'";
        Integer changed = txTemplate.execute(st -> {
            int count = jdbcTemplate.update(update + where, params.toArray());
            if (!byIds && count != req.expectedCount()) {
                throw new IllegalStateException("La liste a changé (" + count + " documents au lieu de "
                        + req.expectedCount() + "). Rechargez-la avant de recommencer.");
            }
            return count;
        });
        long done = changed != null ? changed : 0L;
        long[] totals = recomputeVersionAndArchiveSummary(scanId);
        return new CleaningDtos.ArchiveBulkResult(done,
                byIds ? req.fileIds().stream().filter(Objects::nonNull).distinct().count() - done : 0L,
                totals[0], totals[1]);
    }

    /**
     * Retire un document de la liste « À archiver » SANS défaire sa famille de versions (L6-6).
     */
    public Map<String, Object> removeFromArchive(String scanId, long fileId) {
        requireEditableScan(scanId);
        int updated = Boolean.TRUE.equals(txTemplate.execute(st -> jdbcTemplate.update("""
                UPDATE cleaning_files
                SET suggestion = 'NO_ACTION', reason = NULL, choice_source = 'USER'
                WHERE scan_id = ? AND id = ? AND suggestion = 'TO_ARCHIVE'
                """, scanId, fileId) > 0)) ? 1 : 0;
        if (updated == 0) {
            throw new NoSuchElementException("Document absent de la liste à archiver : " + fileId);
        }
        long[] totals = recomputeVersionAndArchiveSummary(scanId);
        return Map.of("scanId", scanId, "fileId", fileId, "removed", true, "archiveCount", totals[0], "archiveBytes", totals[1]);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private long applyConfirmedFamilyToArchive(String scanId, List<CleaningVersionMemberEntity> members) {
        long count = 0;
        for (CleaningVersionMemberEntity m : members) {
            if (m.getRole() == CleaningModels.VersionRole.OLD) {
                // NEVER overwrite REMOVE_CANDIDATE or NOT_ASSESSED (§4.15.3)
                int u = jdbcTemplate.update("""
                        UPDATE cleaning_files
                        SET suggestion = 'TO_ARCHIVE', reason = 'OLD_VERSION_CONFIRMED', choice_source = 'USER'
                        WHERE id = ? AND scan_id = ?
                          AND suggestion NOT IN ('REMOVE_CANDIDATE', 'NOT_ASSESSED')
                        """, m.getFileId(), scanId);
                count += u;
            }
        }
        return count;
    }

    public long[] recomputeVersionAndArchiveSummary(String scanId) {
        Map<String, Object> arch = jdbcTemplate.queryForMap("""
                SELECT COUNT(*) AS cnt, COALESCE(SUM(size_bytes), 0) AS bytes
                FROM cleaning_files
                WHERE scan_id = ? AND suggestion = 'TO_ARCHIVE'
                """, scanId);
        long archiveCount = ((Number) arch.get("CNT")).longValue();
        long archiveBytes = ((Number) arch.get("BYTES")).longValue();

        Long pendingFam = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cleaning_version_families
                WHERE scan_id = ? AND user_status = 'PENDING'
                """, Long.class, scanId);
        long pendingVal = pendingFam != null ? pendingFam : 0L;

        CleaningScanEntity scan = scanRepo.findById(scanId).orElseThrow();
        CleaningDtos.ScanSummary prev = queryService.parseSummary(scan);
        if (prev != null) {
            CleaningDtos.ScanSummary updated = prev.withArchive(pendingVal, archiveCount, archiveBytes);
            try {
                scan.setSummaryJson(mapper.writeValueAsString(updated));
                scanRepo.save(scan);
            } catch (Exception ignored) {}
        }
        return new long[]{archiveCount, archiveBytes};
    }

    private List<CleaningDtos.VersionFamilyDto> toFamilyDtos(
            String scanId, List<Long> pageIds, Map<Long, CleaningScanFolderEntity> folderById) {
        if (pageIds.isEmpty()) return List.of();

        Map<Long, CleaningVersionFamilyEntity> familyById = new HashMap<>(pageIds.size());
        for (CleaningVersionFamilyEntity f : familyRepo.findAllById(pageIds)) {
            familyById.put(f.getId(), f);
        }

        record MemberRow(long id, long familyId, long fileId, Integer versionRank,
                         String role, String evidenceJson, String choiceSource) {}

        Long[] famIdsArr = pageIds.toArray(Long[]::new);
        Map<Long, List<MemberRow>> membersByFamilyId = new HashMap<>(pageIds.size());
        Set<Long> allFileIds = new LinkedHashSet<>();
        jdbcTemplate.query("""
                SELECT id, family_id, file_id, version_rank, role, evidence_json, choice_source
                FROM cleaning_version_members
                WHERE family_id = ANY(?)
                ORDER BY family_id ASC, version_rank ASC, id ASC
                """, rs -> {
            int rankRaw = rs.getInt("version_rank");
            Integer rank = rs.wasNull() ? null : rankRaw;
            MemberRow mr = new MemberRow(
                    rs.getLong("id"), rs.getLong("family_id"), rs.getLong("file_id"),
                    rank, rs.getString("role"), rs.getString("evidence_json"), rs.getString("choice_source"));
            membersByFamilyId.computeIfAbsent(mr.familyId(), k -> new ArrayList<>()).add(mr);
            allFileIds.add(mr.fileId());
        }, (Object) famIdsArr);

        Map<Long, CleaningDtos.FileItem> fileById = new HashMap<>(allFileIds.size());
        Map<Long, String> textHashByFileId = new HashMap<>(allFileIds.size());
        if (!allFileIds.isEmpty()) {
            Long[] fileIdsArr = allFileIds.toArray(Long[]::new);
            jdbcTemplate.query(
                    "SELECT * FROM cleaning_files WHERE id = ANY(?)",
                    rs -> {
                        CleaningDtos.FileItem fi = queryService.mapFileRow(rs, folderById);
                        fileById.put(fi.id(), fi);
                        String th = rs.getString("text_hash");
                        if (th != null && !th.isBlank()) textHashByFileId.put(fi.id(), th);
                    }, (Object) fileIdsArr);
        }

        // Batch-load SAME_TEXT companion extensions (e.g. "+ PDF") for all distinct text_hashes on this page
        record ExtEntry(long fileId, String ext) {}
        Map<String, List<ExtEntry>> extEntriesByTextHash = new HashMap<>();
        String[] distinctTextHashes = textHashByFileId.values().stream().distinct().toArray(String[]::new);
        if (distinctTextHashes.length > 0) {
            jdbcTemplate.query("""
                    SELECT text_hash, id, extension
                    FROM cleaning_files
                    WHERE scan_id = ? AND text_hash = ANY(?) AND extension IS NOT NULL
                    """, rs -> {
                extEntriesByTextHash
                        .computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                        .add(new ExtEntry(rs.getLong(2), rs.getString(3)));
            }, scanId, (Object) distinctTextHashes);
        }

        List<CleaningDtos.VersionFamilyDto> items = new ArrayList<>(pageIds.size());
        for (Long fid : pageIds) {
            CleaningVersionFamilyEntity f = familyById.get(fid);
            if (f == null) continue;
            List<MemberRow> mRows = membersByFamilyId.getOrDefault(fid, List.of());
            mRows.sort(Comparator
                    .comparing(MemberRow::versionRank, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparingLong(MemberRow::id));

            List<CleaningDtos.VersionMemberDto> memberDtos = new ArrayList<>(mRows.size());
            for (MemberRow m : mRows) {
                CleaningDtos.FileItem fi = fileById.get(m.fileId());
                if (fi == null) continue;
                boolean gedActive = fi.gedKnown() && (fi.gedLifecycle() == null || !"ARCHIVED".equalsIgnoreCase(fi.gedLifecycle()));
                String th = textHashByFileId.get(m.fileId());
                List<String> companions = List.of();
                if (th != null) {
                    List<ExtEntry> entries = extEntriesByTextHash.getOrDefault(th, List.of());
                    if (!entries.isEmpty()) {
                        LinkedHashSet<String> exts = new LinkedHashSet<>();
                        for (ExtEntry e : entries) {
                            if (e.fileId() != m.fileId()) exts.add(e.ext());
                        }
                        if (!exts.isEmpty()) companions = new ArrayList<>(exts);
                    }
                }
                memberDtos.add(new CleaningDtos.VersionMemberDto(
                        m.id(), fi, m.versionRank(), m.role(),
                        m.evidenceJson(), m.choiceSource(), gedActive, companions));
            }
            items.add(new CleaningDtos.VersionFamilyDto(
                    f.getId(), f.getLabel(), f.getMembership().name(),
                    f.getOrderStatus().name(), f.getUserStatus().name(),
                    f.isHasGedOld(), f.isGedAlertPriority(),
                    f.getMemberCount(), f.getContradictionNote(), memberDtos,
                    f.getProposedNewCurrentFileId()));
        }
        return items;
    }

    private CleaningDtos.VersionFamilyDto toFamilyDto(
            CleaningVersionFamilyEntity f, Map<Long, CleaningScanFolderEntity> folderById) {
        List<CleaningDtos.VersionFamilyDto> list = toFamilyDtos(f.getScanId(), List.of(f.getId()), folderById);
        return list.isEmpty() ? null : list.get(0);
    }

    public record CurrentVersionInfo(Long familyId, String currentName, String currentDisplayPath) {}

    public Map<Long, CurrentVersionInfo> loadCurrentVersionInfoForFiles(
            String scanId, List<CleaningDtos.FileItem> files, Map<Long, CleaningScanFolderEntity> folderById) {
        if (files.isEmpty()) return Map.of();
        Long[] ids = files.stream().map(CleaningDtos.FileItem::id).toArray(Long[]::new);
        Map<Long, CurrentVersionInfo> out = new HashMap<>();
        jdbcTemplate.query("""
                SELECT m.file_id AS old_id, m.family_id, cur_f.*
                FROM cleaning_version_members m
                JOIN cleaning_version_members cur_m ON cur_m.family_id = m.family_id AND cur_m.role = 'CURRENT'
                JOIN cleaning_files cur_f ON cur_f.id = cur_m.file_id
                WHERE m.scan_id = ? AND m.file_id = ANY(?)
                """, rs -> {
            long oldId = rs.getLong("old_id");
            long famId = rs.getLong("family_id");
            CleaningDtos.FileItem curItem = queryService.mapFileRow(rs, folderById);
            String curName = curItem.relativePath().substring(curItem.relativePath().lastIndexOf('/') + 1);
            out.putIfAbsent(oldId, new CurrentVersionInfo(famId, curName, curItem.displayPath()));
        }, scanId, (Object) ids);
        return out;
    }

    private void requireEditableScan(String scanId) {
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        if (scan.getStatus() != CleaningModels.ScanStatus.COMPLETED
                && scan.getStatus() != CleaningModels.ScanStatus.PARTIAL) {
            throw new IllegalStateException("Action possible uniquement sur une analyse terminée ou partielle.");
        }
    }

    private static String encodeFamilyCursor(int hasGedOldInt, int gedAlertInt, int orderRank, long id) {
        String raw = hasGedOldInt + "|" + gedAlertInt + "|" + orderRank + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private record FamilyCursor(long id, int hasGedOldInt, int gedAlertInt, int orderRank) {}

    private static FamilyCursor decodeFamilyCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", 4);
            if (parts.length != 4) return null;
            return new FamilyCursor(
                    Long.parseLong(parts[3]),
                    Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]));
        } catch (Exception e) {
            return null;
        }
    }

    private static String encodeOffset(long offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(String.valueOf(offset).getBytes(StandardCharsets.UTF_8));
    }

    private static long decodeOffset(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0L;
        try {
            return Math.max(0L, Long.parseLong(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return 0L;
        }
    }
}
