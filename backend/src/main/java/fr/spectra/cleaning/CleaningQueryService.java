package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.util.*;

/**
 * Requêtes paginées par curseur à grande échelle (L2-8 — §4.12.13) :
 * groupes exacts, membres d'un groupe en tranches, liste des fichiers, recoupements de dossiers.
 */
@Service
public class CleaningQueryService {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 100;
    public static final int SAMPLE_COPIES_COUNT = 4;

    private final CleaningScanRepository scanRepo;
    private final CleaningScanFolderRepository folderRepo;
    private final LocalCleaningSource localSource;
    private final JdbcTemplate jdbcTemplate;
    private final CleaningProperties properties;
    private final ObjectMapper mapper;

    public CleaningQueryService(CleaningScanRepository scanRepo,
                                CleaningScanFolderRepository folderRepo,
                                LocalCleaningSource localSource,
                                JdbcTemplate jdbcTemplate,
                                CleaningProperties properties) {
        this.properties = properties;
        this.scanRepo = scanRepo;
        this.folderRepo = folderRepo;
        this.localSource = localSource;
        this.jdbcTemplate = jdbcTemplate;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public CleaningDtos.ScanSummary parseSummary(CleaningScanEntity scan) {
        if (scan.getSummaryJson() == null || scan.getSummaryJson().isBlank()) return null;
        try {
            return mapper.readValue(scan.getSummaryJson(), CleaningDtos.ScanSummary.class);
        } catch (Exception e) {
            return null;
        }
    }

    public List<CleaningDtos.FolderOverlap> getFolderOverlaps(String scanId) {
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        CleaningDtos.ScanSummary summary = parseSummary(scan);
        return summary != null && summary.folderOverlaps() != null ? summary.folderOverlaps() : List.of();
    }

    public CleaningDtos.CursorPage<CleaningDtos.ExactGroupItem> listExactGroups(
            String scanId, Long folderId, Boolean across, String sort, String q, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(MAX_LIMIT, limit <= 0 ? DEFAULT_LIMIT : limit));
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);

        StringBuilder where = new StringBuilder(" WHERE f.scan_id = ? AND f.group_size >= 2 AND f.id = f.reference_file_id ");
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        if (folderId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256 AND m.folder_id = ?) ");
            params.add(folderId);
        }
        if (Boolean.TRUE.equals(across)) {
            where.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256 AND m.folder_id <> f.folder_id) ");
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";
            // Recherche sur tous les membres du groupe : le nom d'une copie retrouve son groupe.
            where.append(" AND EXISTS (SELECT 1 FROM cleaning_files m WHERE m.scan_id = f.scan_id AND m.sha256 = f.sha256"
                    + " AND (m.file_name_lower LIKE ? ESCAPE '\\' OR m.relative_path_lower LIKE ? ESCAPE '\\')) ");
            params.add(like);
            params.add(like);
        }

        Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cleaning_files f" + where, Long.class, params.toArray());
        long totalCount = total != null ? total : 0L;

        String effectiveSort = sort != null ? sort.toLowerCase(Locale.ROOT) : "reclaimable";
        StringBuilder querySql = new StringBuilder("SELECT f.* FROM cleaning_files f").append(where);
        List<Object> pageParams = new ArrayList<>(params);

        CursorKey ck = decodeCursor(cursor);
        if (ck != null) {
            switch (effectiveSort) {
                case "name" -> {
                    querySql.append(" AND (f.file_name_lower > ? OR (f.file_name_lower = ? AND f.id > ?)) ");
                    pageParams.add(ck.strVal());
                    pageParams.add(ck.strVal());
                    pageParams.add(ck.id());
                }
                case "count" -> {
                    querySql.append(" AND (f.group_size < ? OR (f.group_size = ? AND f.id > ?)) ");
                    pageParams.add((int) ck.numVal());
                    pageParams.add((int) ck.numVal());
                    pageParams.add(ck.id());
                }
                default -> { // reclaimable DESC, id ASC
                    querySql.append(" AND (f.reclaimable_bytes < ? OR (f.reclaimable_bytes = ? AND f.id > ?)) ");
                    pageParams.add(ck.numVal());
                    pageParams.add(ck.numVal());
                    pageParams.add(ck.id());
                }
            }
        }

        switch (effectiveSort) {
            case "name" -> querySql.append(" ORDER BY f.file_name_lower ASC, f.id ASC ");
            case "count" -> querySql.append(" ORDER BY f.group_size DESC, f.id ASC ");
            default -> querySql.append(" ORDER BY f.reclaimable_bytes DESC, f.id ASC ");
        }
        querySql.append(" LIMIT ?");
        pageParams.add(safeLimit + 1);

        // Le curseur « name » reprend file_name_lower tel qu'en base, et non un nom recalculé depuis le chemin.
        Map<Long, String> nameLowerById = new HashMap<>();
        List<CleaningDtos.FileItem> refRows = jdbcTemplate.query(
                querySql.toString(), (rs, i) -> {
                    CleaningDtos.FileItem item = mapFileRow(rs, folderById);
                    nameLowerById.put(item.id(), rs.getString("file_name_lower"));
                    return item;
                }, pageParams.toArray());

        boolean hasMore = refRows.size() > safeLimit;
        List<CleaningDtos.FileItem> pageRefs = hasMore ? refRows.subList(0, safeLimit) : refRows;

        List<CleaningDtos.ExactGroupItem> items = new ArrayList<>(pageRefs.size());
        if (!pageRefs.isEmpty()) {
            String[] pageShas = pageRefs.stream()
                    .map(CleaningDtos.FileItem::sha256)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toArray(String[]::new);

            Map<String, List<CleaningDtos.FileItem>> sampleCopiesBySha = new HashMap<>(pageShas.length);
            Map<String, Integer> distinctFoldersBySha = new HashMap<>(pageShas.length);

            if (pageShas.length > 0) {
                jdbcTemplate.query("""
                        SELECT * FROM (
                            SELECT f.*, ROW_NUMBER() OVER (PARTITION BY f.sha256 ORDER BY f.id ASC) AS rn
                            FROM cleaning_files f
                            WHERE f.scan_id = ? AND f.sha256 = ANY(?)
                              AND (f.reference_file_id IS NULL OR f.id <> f.reference_file_id)
                        ) sub
                        WHERE sub.rn <= ?
                        ORDER BY sub.sha256 ASC, sub.id ASC
                        """, rs -> {
                    CleaningDtos.FileItem copy = mapFileRow(rs, folderById);
                    sampleCopiesBySha.computeIfAbsent(copy.sha256(), k -> new ArrayList<>(SAMPLE_COPIES_COUNT)).add(copy);
                }, scanId, (Object) pageShas, SAMPLE_COPIES_COUNT);

                jdbcTemplate.query("""
                        SELECT sha256, COUNT(DISTINCT folder_id) AS cnt
                        FROM cleaning_files
                        WHERE scan_id = ? AND sha256 = ANY(?)
                        GROUP BY sha256
                        """, rs -> {
                    distinctFoldersBySha.put(rs.getString(1), rs.getInt(2));
                }, scanId, (Object) pageShas);
            }

            for (CleaningDtos.FileItem ref : pageRefs) {
                List<CleaningDtos.FileItem> sampleCopies = sampleCopiesBySha.getOrDefault(ref.sha256(), List.of());
                Integer distinctFolders = distinctFoldersBySha.get(ref.sha256());

                int totalCopies = Math.max(0, ref.groupSize() - 1);
                int remaining = Math.max(0, totalCopies - sampleCopies.size());
                int distinctPhysical = ref.sizeBytes() > 0
                        ? (int) (ref.reclaimableBytes() / ref.sizeBytes()) + 1
                        : 1;
                items.add(new CleaningDtos.ExactGroupItem(
                        ref.sha256(), ref, ref.groupSize(), distinctPhysical,
                        ref.reclaimableBytes(), distinctFolders != null && distinctFolders > 1,
                        sampleCopies, remaining));
            }
        }

        String nextCursor = null;
        if (hasMore && !pageRefs.isEmpty()) {
            CleaningDtos.FileItem last = pageRefs.get(pageRefs.size() - 1);
            nextCursor = switch (effectiveSort) {
                case "name" -> encodeCursor(0L, Objects.requireNonNullElse(nameLowerById.get(last.id()), ""), last.id());
                case "count" -> encodeCursor(last.groupSize(), "", last.id());
                default -> encodeCursor(last.reclaimableBytes(), "", last.id());
            };
        }
        return new CleaningDtos.CursorPage<>(items, nextCursor, null, totalCount);
    }

    public CleaningDtos.CursorPage<CleaningDtos.FileItem> listGroupFiles(
            String scanId, String sha256, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(MAX_LIMIT, limit <= 0 ? 20 : limit));
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ? AND sha256 = ?",
                Long.class, scanId, sha256);
        long totalCount = total != null ? total : 0L;

        CursorKey ck = decodeCursor(cursor);
        long afterId = ck != null ? ck.id() : 0L;

        List<CleaningDtos.FileItem> rows = jdbcTemplate.query("""
                SELECT * FROM cleaning_files
                WHERE scan_id = ? AND sha256 = ? AND id > ?
                ORDER BY id ASC
                LIMIT ?
                """, (rs, i) -> mapFileRow(rs, folderById), scanId, sha256, afterId, safeLimit + 1);

        boolean hasMore = rows.size() > safeLimit;
        List<CleaningDtos.FileItem> page = hasMore ? rows.subList(0, safeLimit) : rows;
        String nextCursor = hasMore && !page.isEmpty()
                ? encodeCursor(0L, "", page.get(page.size() - 1).id()) : null;
        return new CleaningDtos.CursorPage<>(page, nextCursor, null, totalCount);
    }

    public CleaningDtos.CursorPage<CleaningDtos.FileItem> listFiles(
            String scanId, String issue, String suggestion, Long folderId, String q, String sort, String cursor, int limit) {
        return listFiles(scanId, issue, suggestion, null, folderId, q, sort, cursor, limit);
    }

    public CleaningDtos.CursorPage<CleaningDtos.FileItem> listFiles(
            String scanId, String issue, String suggestion, String reason, Long folderId, String q, String sort, String cursor, int limit) {
        return listFiles(scanId, issue, suggestion, reason, folderId, q, null, sort, cursor, limit);
    }

    /** {@code olderThanYears} : documents archivables non modifiés depuis N ans, du plus ancien au plus récent. */
    public CleaningDtos.CursorPage<CleaningDtos.FileItem> listFiles(
            String scanId, String issue, String suggestion, String reason, Long folderId, String q,
            Integer olderThanYears, String sort, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(MAX_LIMIT, limit <= 0 ? DEFAULT_LIMIT : limit));
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);

        StringBuilder where = new StringBuilder(" WHERE scan_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        if (issue != null && !issue.isBlank()) {
            if ("ANY".equalsIgnoreCase(issue)) {
                where.append(" AND issue IS NOT NULL ");
            } else {
                where.append(" AND issue = ? ");
                params.add(issue.trim().toUpperCase(Locale.ROOT));
            }
        }
        if (suggestion != null && !suggestion.isBlank()) {
            where.append(" AND suggestion = ? ");
            params.add(suggestion.trim().toUpperCase(Locale.ROOT));
        }
        if (reason != null && !reason.isBlank()) {
            where.append(" AND reason = ? ");
            params.add(reason.trim().toUpperCase(Locale.ROOT));
        }
        if (folderId != null) {
            where.append(" AND folder_id = ? ");
            params.add(folderId);
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (file_name_lower LIKE ? ESCAPE '\\' OR relative_path_lower LIKE ? ESCAPE '\\') ");
            params.add(like);
            params.add(like);
        }

        if (olderThanYears != null) {
            where.append(" AND (suggestion IS NULL OR suggestion NOT IN ('REMOVE_CANDIDATE', 'TO_ARCHIVE')) ");
            appendNotModifiedSince(where, params, olderThanYears);
        }

        Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cleaning_files" + where, Long.class, params.toArray());
        long totalCount = total != null ? total : 0L;

        String effectiveSort = olderThanYears != null ? "date" : sort != null ? sort.toLowerCase(Locale.ROOT) : "id";
        StringBuilder sql = new StringBuilder("SELECT * FROM cleaning_files").append(where);
        List<Object> pageParams = new ArrayList<>(params);

        CursorKey ck = decodeCursor(cursor);
        if (ck != null) {
            switch (effectiveSort) {
                case "size" -> {
                    sql.append(" AND (size_bytes < ? OR (size_bytes = ? AND id > ?)) ");
                    pageParams.add(ck.numVal());
                    pageParams.add(ck.numVal());
                    pageParams.add(ck.id());
                }
                case "name" -> {
                    sql.append(" AND (file_name_lower > ? OR (file_name_lower = ? AND id > ?)) ");
                    pageParams.add(ck.strVal());
                    pageParams.add(ck.strVal());
                    pageParams.add(ck.id());
                }
                case "date" -> {
                    // Pas de date nulle ici : le filtre d'ancienneté les écarte.
                    Timestamp last = Timestamp.from(Instant.EPOCH.plus(ck.numVal(), ChronoUnit.MICROS));
                    sql.append(" AND (modified_at > ? OR (modified_at = ? AND id > ?)) ");
                    pageParams.add(last);
                    pageParams.add(last);
                    pageParams.add(ck.id());
                }
                default -> {
                    sql.append(" AND id > ? ");
                    pageParams.add(ck.id());
                }
            }
        }
        switch (effectiveSort) {
            case "size" -> sql.append(" ORDER BY size_bytes DESC, id ASC ");
            case "name" -> sql.append(" ORDER BY file_name_lower ASC, id ASC ");
            case "date" -> sql.append(" ORDER BY modified_at ASC, id ASC ");
            default -> sql.append(" ORDER BY id ASC ");
        }
        sql.append(" LIMIT ?");
        pageParams.add(safeLimit + 1);

        Map<Long, String> nameLowerById = new HashMap<>();
        List<CleaningDtos.FileItem> rows = jdbcTemplate.query(
                sql.toString(), (rs, i) -> {
                    CleaningDtos.FileItem item = mapFileRow(rs, folderById);
                    nameLowerById.put(item.id(), rs.getString("file_name_lower"));
                    return item;
                }, pageParams.toArray());
        boolean hasMore = rows.size() > safeLimit;
        List<CleaningDtos.FileItem> page = hasMore ? rows.subList(0, safeLimit) : rows;
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            CleaningDtos.FileItem last = page.get(page.size() - 1);
            nextCursor = switch (effectiveSort) {
                case "size" -> encodeCursor(last.sizeBytes(), "", last.id());
                case "name" -> encodeCursor(0L, Objects.requireNonNullElse(nameLowerById.get(last.id()), ""), last.id());
                case "date" -> encodeCursor(ChronoUnit.MICROS.between(Instant.EPOCH, last.modifiedAt()), "", last.id());
                default -> encodeCursor(0L, "", last.id());
            };
        }
        return new CleaningDtos.CursorPage<>(page, nextCursor, null, totalCount);
    }

    /**
     * Liste paginée des groupes de ressemblances ({@code SAME_TEXT}, {@code NEAR_COPY},
     * {@code SAME_OFFICE_CONTENT} ou {@code REVIEW} pour tous les motifs — Lot 5, L5-5).
     * Les groupes comportant une alerte {@code DIFFERENT_VALUES} passent toujours en premier.
     */
    public CleaningDtos.CursorPage<CleaningDtos.RelationGroupItem> listRelationGroups(
            String scanId, String type, Long folderId, Boolean across, String q, String cursor, int limit) {
        if (!scanRepo.existsById(scanId)) {
            throw new NoSuchElementException("Analyse introuvable : " + scanId);
        }
        int safeLimit = Math.max(1, Math.min(MAX_LIMIT, limit <= 0 ? DEFAULT_LIMIT : limit));
        Map<Long, CleaningScanFolderEntity> folderById = loadFolderMap(scanId);

        StringBuilder where = new StringBuilder("""
                 WHERE r.scan_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(scanId);

        String normType = type != null ? type.trim().toUpperCase(Locale.ROOT) : "REVIEW";
        if (!"REVIEW".equals(normType) && !"ALL".equals(normType) && !"ALL_RELATIONS".equals(normType)) {
            where.append(" AND r.relation_type = ? ");
            params.add(normType);
        }
        if (folderId != null) {
            where.append(" AND (ref.folder_id = ? OR mem.folder_id = ?) ");
            params.add(folderId);
            params.add(folderId);
        }
        if (Boolean.TRUE.equals(across)) {
            where.append(" AND ref.folder_id <> mem.folder_id ");
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + escapeLike(q.trim().toLowerCase(Locale.ROOT)) + "%";
            where.append(" AND (ref.file_name_lower LIKE ? ESCAPE '\\' OR ref.relative_path_lower LIKE ? ESCAPE '\\'"
                    + " OR mem.file_name_lower LIKE ? ESCAPE '\\' OR mem.relative_path_lower LIKE ? ESCAPE '\\') ");
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }

        String fromJoin = """
                 FROM cleaning_relations r
                 JOIN cleaning_files ref ON ref.id = r.reference_file_id
                 JOIN cleaning_files mem ON mem.id = r.file_id
                """;

        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT r.reference_file_id, r.relation_type" + fromJoin + where
                        + " GROUP BY r.reference_file_id, r.relation_type) grp",
                Long.class, params.toArray());
        long totalCount = total != null ? total : 0L;

        // Keyset cursor over aggregated (reference_file_id, relation_type) ordered by
        // has_diff DESC, max_score DESC, reference_file_id ASC, relation_type ASC so DIFFERENT_VALUES always come FIRST
        record RelGroupHeader(long refId, String relType, boolean hasDiff, double maxScore) {}
        RelCursorKey relCk = decodeRelCursor(cursor);

        StringBuilder outerSql = new StringBuilder("""
                SELECT grp.reference_file_id, grp.relation_type, grp.has_diff, grp.max_score
                FROM (
                    SELECT r.reference_file_id, r.relation_type,
                           MAX(CASE WHEN r.different_values THEN 1 ELSE 0 END) AS has_diff,
                           MAX(r.score) AS max_score
                """)
                .append(fromJoin)
                .append(where)
                .append(" GROUP BY r.reference_file_id, r.relation_type ) grp ");

        List<Object> pageParams = new ArrayList<>(params);
        if (relCk != null) {
            outerSql.append("""
                    WHERE (
                        grp.has_diff < ?
                        OR (grp.has_diff = ? AND grp.max_score < ?)
                        OR (grp.has_diff = ? AND grp.max_score = ? AND grp.reference_file_id > ?)
                        OR (grp.has_diff = ? AND grp.max_score = ? AND grp.reference_file_id = ? AND grp.relation_type > ?)
                    )
                    """);
            pageParams.add(relCk.hasDiff());
            pageParams.add(relCk.hasDiff());
            pageParams.add(relCk.maxScore());
            pageParams.add(relCk.hasDiff());
            pageParams.add(relCk.maxScore());
            pageParams.add(relCk.refId());
            pageParams.add(relCk.hasDiff());
            pageParams.add(relCk.maxScore());
            pageParams.add(relCk.refId());
            pageParams.add(relCk.relType());
        }
        outerSql.append(" ORDER BY grp.has_diff DESC, grp.max_score DESC, grp.reference_file_id ASC, grp.relation_type ASC LIMIT ? ");
        pageParams.add(safeLimit + 1);

        List<RelGroupHeader> headers = jdbcTemplate.query(
                outerSql.toString(),
                (rs, i) -> new RelGroupHeader(
                        rs.getLong(1), rs.getString(2), rs.getInt(3) == 1, rs.getDouble(4)),
                pageParams.toArray());

        boolean hasMore = headers.size() > safeLimit;
        List<RelGroupHeader> pageHeaders = hasMore ? headers.subList(0, safeLimit) : headers;

        List<CleaningDtos.RelationGroupItem> items = new ArrayList<>(pageHeaders.size());
        if (!pageHeaders.isEmpty()) {
            Long[] refIds = pageHeaders.stream().map(RelGroupHeader::refId).distinct().toArray(Long[]::new);
            Map<Long, CleaningDtos.FileItem> refById = new HashMap<>(refIds.length);
            jdbcTemplate.query(
                    "SELECT * FROM cleaning_files WHERE id = ANY(?)",
                    rs -> {
                        CleaningDtos.FileItem fi = mapFileRow(rs, folderById);
                        refById.put(fi.id(), fi);
                    }, (Object) refIds);

            Map<String, List<CleaningDtos.RelationMemberItem>> membersByKey = new HashMap<>(pageHeaders.size());
            jdbcTemplate.query("""
                    SELECT f.*, r.reference_file_id AS rel_ref_id, r.relation_type AS rel_type,
                           r.score AS rel_score, r.different_values AS rel_diff
                    FROM cleaning_relations r
                    JOIN cleaning_files f ON f.id = r.file_id
                    WHERE r.scan_id = ? AND r.reference_file_id = ANY(?)
                    ORDER BY r.different_values DESC, r.score DESC, f.id ASC
                    """, rs -> {
                long relRefId = rs.getLong("rel_ref_id");
                String relType = rs.getString("rel_type");
                CleaningDtos.RelationMemberItem member = new CleaningDtos.RelationMemberItem(
                        mapFileRow(rs, folderById),
                        relType,
                        rs.getDouble("rel_score"),
                        rs.getBoolean("rel_diff"));
                membersByKey.computeIfAbsent(relRefId + ":" + relType, k -> new ArrayList<>()).add(member);
            }, scanId, (Object) refIds);

            for (RelGroupHeader h : pageHeaders) {
                CleaningDtos.FileItem refFile = refById.get(h.refId());
                if (refFile == null) continue;
                List<CleaningDtos.RelationMemberItem> members = membersByKey.getOrDefault(h.refId() + ":" + h.relType(), List.of());
                items.add(new CleaningDtos.RelationGroupItem(
                        h.refId(), h.relType(), refFile, h.hasDiff(), h.maxScore(), members));
            }
        }

        String nextCursor = null;
        if (hasMore && !pageHeaders.isEmpty()) {
            RelGroupHeader last = pageHeaders.get(pageHeaders.size() - 1);
            nextCursor = encodeRelCursor(last.hasDiff() ? 1 : 0, last.maxScore(), last.refId(), last.relType());
        }
        return new CleaningDtos.CursorPage<>(items, nextCursor, null, totalCount);
    }

    public Map<Long, CleaningScanFolderEntity> loadFolderMap(String scanId) {
        Map<Long, CleaningScanFolderEntity> map = new LinkedHashMap<>();
        for (CleaningScanFolderEntity f : folderRepo.findByScanIdOrderByPositionAsc(scanId)) {
            map.put(f.getId(), f);
        }
        return map;
    }

    public CleaningDtos.FileItem mapFileRow(ResultSet rs, Map<Long, CleaningScanFolderEntity> folderById) throws SQLException {
        long folderId = rs.getLong("folder_id");
        CleaningScanFolderEntity folder = folderById.get(folderId);
        String folderLabel = folder != null && folder.getLabel() != null ? folder.getLabel() : "";
        String sourceType = folder != null ? folder.getSourceType().name() : "LOCAL";
        String relPath = rs.getString("relative_path");
        String realPath = rs.getString("real_path");
        String webUrl = rs.getString("web_url");
        String displayPath = "SHAREPOINT".equalsIgnoreCase(sourceType) && webUrl != null && !webUrl.isBlank()
                ? webUrl
                : localSource.locationOf(realPath, folderLabel, relPath);
        Timestamp modTs = rs.getTimestamp("modified_at");
        Instant modifiedAt = modTs != null ? modTs.toInstant() : null;
        long refIdRaw = rs.getLong("reference_file_id");
        Long refId = rs.wasNull() ? null : refIdRaw;
        int nvcRaw = rs.getInt("native_version_count");
        Integer nativeVersionCount = rs.wasNull() ? null : nvcRaw;
        long nvbRaw = rs.getLong("native_versions_bytes");
        Long nativeVersionsBytes = rs.wasNull() ? null : nvbRaw;
        int alertThreshold = properties.getSharepoint().getVersionAlertThreshold();
        boolean nativeVersionAlert = alertThreshold > 0 && nativeVersionCount != null && nativeVersionCount >= alertThreshold;

        return new CleaningDtos.FileItem(
                rs.getLong("id"),
                folderId,
                folderLabel,
                sourceType,
                relPath,
                displayPath,
                rs.getLong("size_bytes"),
                modifiedAt,
                rs.getString("extension"),
                rs.getString("sha256"),
                rs.getString("issue"),
                rs.getString("suggestion"),
                rs.getString("reason"),
                refId,
                rs.getString("choice_source"),
                rs.getBoolean("ged_known"),
                rs.getString("ged_lifecycle"),
                rs.getInt("group_size"),
                rs.getLong("reclaimable_bytes"),
                rs.getString("external_id"),
                webUrl,
                rs.getString("retention_label"),
                nativeVersionCount,
                rs.getString("decision_status"),
                rs.getString("decision_actor"),
                nativeVersionsBytes,
                nativeVersionAlert);
    }

    private record CursorKey(long numVal, String strVal, long id) {}

    private record RelCursorKey(int hasDiff, double maxScore, long refId, String relType) {}

    private static String encodeRelCursor(int hasDiff, double maxScore, long refId, String relType) {
        String raw = hasDiff + "\t" + Double.doubleToLongBits(maxScore) + "\t" + refId + "\t" + (relType != null ? relType : "");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static RelCursorKey decodeRelCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\t", 4);
            if (parts.length < 4) return null;
            return new RelCursorKey(
                    Integer.parseInt(parts[0]),
                    Double.longBitsToDouble(Long.parseLong(parts[1])),
                    Long.parseLong(parts[2]),
                    parts[3]);
        } catch (Exception e) {
            return null;
        }
    }

    private static String encodeCursor(long numVal, String strVal, long id) {
        String raw = numVal + "\t" + id + "\t" + (strVal != null ? strVal : "");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static CursorKey decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = raw.split("\t", 3);
            if (parts.length < 2) return null;
            return new CursorKey(Long.parseLong(parts[0]), parts.length == 3 ? parts[2] : "", Long.parseLong(parts[1]));
        } catch (Exception e) {
            return null;
        }
    }

    /** Fichiers lisibles non modifiés depuis {@code years} ans. Borne au jour : la liste et l'ajout en lot s'accordent. */
    static void appendNotModifiedSince(StringBuilder where, List<Object> params, int years) {
        if (years < 1 || years > 50) throw new IllegalArgumentException("L'ancienneté doit être comprise entre 1 et 50 ans.");
        where.append(" AND modified_at < ? AND size_bytes > 0 AND (issue IS NULL OR issue IN ('NO_TEXT', 'TEXT_TOO_SHORT')) ");
        params.add(Timestamp.from(LocalDate.now(ZoneOffset.UTC).minusYears(years).atStartOfDay().toInstant(ZoneOffset.UTC)));
    }

    static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
