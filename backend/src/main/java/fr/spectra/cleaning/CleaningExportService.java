package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PreDestroy;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

/**
 * Export en flux du plan de nettoyage (L2-9 — §4.8, §4.12.8, §4.12.13) :
 * - Excel (Apache POI SXSSFWorkbook, valeurs fichiers toujours écrites comme texte)
 * - CSV (UTF-8 avec BOM, séparateur au choix, neutralisation formules = + - @)
 * - JSON
 * - Préparation asynchrone en arrière-plan au-delà de 5 000 lignes, fichiers purgés après 24 h.
 */
@Service
public class CleaningExportService {

    private static final Logger log = LoggerFactory.getLogger(CleaningExportService.class);
    public static final int ASYNC_THRESHOLD_ROWS = 5_000;
    private static final int EXPORT_BATCH_SIZE = 1_000;

    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    public record ExportJob(
            String jobId,
            String scanId,
            String format,
            String scope,
            String status,
            long processedRows,
            long totalRows,
            String fileName,
            String error,
            Instant createdAt,
            Instant completedAt
    ) {}

    private static final class ExportJobState {
        final String jobId = UUID.randomUUID().toString();
        final String scanId;
        final String format;
        final String scope;
        final String fileName;
        final Path outputFile;
        final Instant createdAt = Instant.now();
        volatile String status = "PENDING";
        volatile long processedRows = 0;
        volatile long totalRows = 0;
        volatile String error;
        volatile Instant completedAt;

        ExportJobState(String scanId, String format, String scope, String fileName, Path outputFile) {
            this.scanId = scanId;
            this.format = format;
            this.scope = scope;
            this.fileName = fileName;
            this.outputFile = outputFile;
        }

        ExportJob snapshot() {
            return new ExportJob(jobId, scanId, format, scope, status, processedRows, totalRows,
                    fileName, error, createdAt, completedAt);
        }
    }

    private final CleaningScanRepository scanRepo;
    private final CleaningQueryService queryService;
    private final LocalCleaningSource localSource;
    private final JdbcTemplate jdbcTemplate;
    private final Path exportDir;
    private final ObjectMapper mapper;

    private final Map<String, ExportJobState> jobs = new ConcurrentHashMap<>();
    private final ExecutorService exportExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "cleaning-export");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        exportExecutor.shutdownNow();
    }

    public CleaningExportService(CleaningScanRepository scanRepo,
                                 CleaningQueryService queryService,
                                 LocalCleaningSource localSource,
                                 JdbcTemplate jdbcTemplate,
                                 @Value("${spectra.cleaning.export-dir:./data/cleaning-exports}") String exportDir) {
        this.scanRepo = scanRepo;
        this.queryService = queryService;
        this.localSource = localSource;
        this.jdbcTemplate = jdbcTemplate;
        this.exportDir = Path.of(exportDir);
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public CleaningScanEntity requireExportableScan(String scanId) {
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        if (scan.getStatus() != CleaningModels.ScanStatus.COMPLETED
                && scan.getStatus() != CleaningModels.ScanStatus.PARTIAL) {
            throw new IllegalStateException("L'export n'est disponible que pour une analyse terminée ou partielle (état actuel : " + scan.getStatus() + ").");
        }
        return scan;
    }

    public long countRowsForScope(String scanId, String scope) {
        String filter = scopeWhereClause(scope);
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cleaning_files WHERE scan_id = ?" + filter, Long.class, scanId);
        return count != null ? count : 0L;
    }

    public void streamExport(String scanId, String format, String scope, String separator, OutputStream out) throws IOException {
        CleaningScanEntity scan = requireExportableScan(scanId);
        writeExportToStream(scan, normalizeFormat(format), normalizeScope(scope), resolveSeparator(separator), out, n -> {});
    }

    public ExportJob startAsyncExport(String scanId, String format, String scope, String separator) throws IOException {
        CleaningScanEntity scan = requireExportableScan(scanId);
        String fmt = normalizeFormat(format);
        // Valide le format avant de lancer la tâche : une erreur de requête doit répondre 400,
        // pas produire une tâche « échouée » plus tard.
        if (!Set.of("xlsx", "csv", "json").contains(fmt)) {
            throw new IllegalArgumentException("Format d'export non pris en charge : " + format);
        }
        String sc = normalizeScope(scope);
        String sep = resolveSeparator(separator);
        Files.createDirectories(exportDir);
        String fileName = buildFileName(scan, fmt, sc);
        Path outFile = exportDir.resolve(UUID.randomUUID() + "." + fmt);
        ExportJobState state = new ExportJobState(scanId, fmt, sc, fileName, outFile);
        state.totalRows = countRowsForScope(scanId, sc);
        jobs.put(state.jobId, state);

        exportExecutor.submit(() -> {
            state.status = "RUNNING";
            try (var ignored = fr.spectra.util.TaskMdc.bind("cleaning-export", state.jobId);
                 OutputStream os = Files.newOutputStream(outFile)) {
                writeExportToStream(scan, fmt, sc, sep, os, n -> state.processedRows = n);
                state.status = "COMPLETED";
            } catch (Exception e) {
                state.status = "FAILED";
                state.error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                try { Files.deleteIfExists(outFile); } catch (IOException ignored) {}
            } finally {
                state.completedAt = Instant.now();
            }
        });
        return state.snapshot();
    }

    public Optional<ExportJob> getExportJob(String jobId) {
        ExportJobState s = jobs.get(jobId);
        return s != null ? Optional.of(s.snapshot()) : Optional.empty();
    }

    public Optional<Path> getCompletedExportFile(String jobId) {
        ExportJobState s = jobs.get(jobId);
        if (s == null || !"COMPLETED".equals(s.status) || !Files.exists(s.outputFile)) return Optional.empty();
        return Optional.of(s.outputFile);
    }

    @Scheduled(fixedDelay = 3_600_000L)
    public void cleanupExpiredExportFiles() {
        Instant cutoff = Instant.now().minus(24, ChronoUnit.HOURS);
        for (Iterator<Map.Entry<String, ExportJobState>> it = jobs.entrySet().iterator(); it.hasNext(); ) {
            ExportJobState s = it.next().getValue();
            if (s.completedAt != null && s.completedAt.isBefore(cutoff)) {
                try { Files.deleteIfExists(s.outputFile); } catch (IOException ignored) {}
                it.remove();
            }
        }
    }

    public String buildFileName(CleaningScanEntity scan, String format, String scope) {
        String date = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(Instant.now());
        if ("validated".equalsIgnoreCase(scope)) {
            return "plan-valide-" + date + "." + format;
        }
        return "plan-nettoyage-" + scope + "-" + date + "." + format;
    }

    private void writeExportToStream(CleaningScanEntity scan, String format, String scope, String sep,
                                     OutputStream out, java.util.function.LongConsumer onProgress) throws IOException {
        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scan.getId());
        switch (format) {
            case "xlsx" -> writeXlsx(scan, scope, folderById, out, onProgress);
            case "csv" -> writeCsv(scan, scope, sep, folderById, out, onProgress);
            case "json" -> writeJson(scan, scope, folderById, out, onProgress);
            default -> throw new IllegalArgumentException("Format d'export non pris en charge : " + format);
        }
    }

    private void writeXlsx(CleaningScanEntity scan, String scope, Map<Long, CleaningScanFolderEntity> folderById,
                           OutputStream out, java.util.function.LongConsumer onProgress) throws IOException {
        try (SXSSFWorkbook wb = new SXSSFWorkbook(200)) {
            wb.setCompressTempFiles(true);
            Sheet planSheet = wb.createSheet("Plan de nettoyage");
            planSheet.createFreezePane(0, 1);

            CellStyle headerStyle = wb.createCellStyle();
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            headerStyle.setFont(headerFont);

            String[] headers = {
                    "Dossier", "Source", "Emplacement exact", "Chemin relatif", "Lien web", "ID externe",
                    "Taille (octets)", "Modifié le (UTC)",
                    "SHA-256", "Problème", "Suggestion", "Raison", "Origine du choix",
                    "Type de relation", "Score estimé", "Alerte valeurs", "Étiquette de rétention",
                    "Dans SpectraLLM", "Statut GED", "Statut décision", "Acteur (indicatif)",
                    "Versions SharePoint", "Volume anciennes versions SharePoint (octets)", "Alerte versions"
            };
            Row hRow = planSheet.createRow(0);
            for (int c = 0; c < headers.length; c++) {
                Cell cell = hRow.createCell(c, CellType.STRING);
                cell.setCellValue(headers[c]);
                cell.setCellStyle(headerStyle);
            }

            long[] rowIdx = {1};
            streamRowsWithRelations(scan.getId(), scope, folderById, (item, rel) -> {
                Row row = planSheet.createRow((int) rowIdx[0]++);
                setString(row, 0, item.folderLabel());
                setString(row, 1, "SHAREPOINT".equalsIgnoreCase(item.sourceType()) ? "SharePoint" : "Serveur");
                setString(row, 2, item.displayPath());
                setString(row, 3, item.relativePath());
                setString(row, 4, item.webUrl() != null ? item.webUrl() : "");
                setString(row, 5, item.externalId() != null ? item.externalId() : "");
                Cell sizeCell = row.createCell(6, CellType.NUMERIC);
                sizeCell.setCellValue((double) item.sizeBytes());
                setString(row, 7, item.modifiedAt() != null ? ISO_DATE.format(item.modifiedAt()) : "");
                setString(row, 8, item.sha256() != null ? item.sha256() : "");
                setString(row, 9, item.issue() != null ? item.issue() : "");
                setString(row, 10, item.suggestion() != null ? item.suggestion() : "");
                setString(row, 11, item.reason() != null ? item.reason() : "");
                setString(row, 12, item.choiceSource() != null ? item.choiceSource() : "");
                setString(row, 13, rel != null ? rel.relationType() : "");
                setString(row, 14, rel != null ? String.format(Locale.ROOT, "%.0f%%", rel.score() * 100.0) : "");
                setString(row, 15, rel != null && rel.differentValues() ? "DIFFERENT_VALUES" : "");
                setString(row, 16, item.retentionLabel() != null ? item.retentionLabel() : "");
                setString(row, 17, item.gedKnown() ? "Oui" : "Non");
                setString(row, 18, item.gedLifecycle() != null ? item.gedLifecycle() : "");
                setString(row, 19, item.decisionStatus() != null ? item.decisionStatus() : "");
                setString(row, 20, item.decisionActor() != null ? item.decisionActor() : "");
                if (item.nativeVersionCount() != null) {
                    row.createCell(21, CellType.NUMERIC).setCellValue(item.nativeVersionCount());
                } else {
                    setString(row, 21, "");
                }
                if (item.nativeVersionsBytes() != null) {
                    row.createCell(22, CellType.NUMERIC).setCellValue((double) item.nativeVersionsBytes());
                } else {
                    setString(row, 22, "");
                }
                setString(row, 23, item.nativeVersionAlert() ? "TROP_DE_VERSIONS" : "");
                onProgress.accept(rowIdx[0] - 1);
            });

            Sheet summarySheet = wb.createSheet("Résumé");
            int sr = 0;
            addSummaryRow(summarySheet, sr++, "Type de plan", "validated".equals(scope) ? "Plan validé (décisions humaines)" : "Plan proposé");
            addSummaryRow(summarySheet, sr++, "Analyse", scan.getLabel() != null ? scan.getLabel() : scan.getId());
            addSummaryRow(summarySheet, sr++, "État", scan.getStatus().name());
            if (scan.getStatus() == CleaningModels.ScanStatus.PARTIAL) {
                addSummaryRow(summarySheet, sr++, "Avertissement", "ANALYSE PARTIELLE : certains dossiers ou fichiers n'ont pas pu être parcourus en entier.");
            }
            CleaningDtos.ScanSummary sum = queryService.parseSummary(scan);
            if (sum != null) {
                addSummaryRow(summarySheet, sr++, "Volume récupérable (copies exactes uniquement)", String.valueOf(sum.reclaimableBytes()));
                addSummaryRow(summarySheet, sr++, "Fichiers comparés par le texte", String.valueOf(sum.textComparedFiles()));
                addSummaryRow(summarySheet, sr++, "Groupes même texte (hors volume récupérable)", String.valueOf(sum.sameTextGroups()));
                addSummaryRow(summarySheet, sr++, "Groupes copies proches (hors volume récupérable)", String.valueOf(sum.nearCopyGroups()));
                addSummaryRow(summarySheet, sr++, "Alertes valeurs différentes", String.valueOf(sum.differentValuesAlerts()));
                addSummaryRow(summarySheet, sr++, "Fichiers SharePoint avec anciennes versions natives (familles analysées)", String.valueOf(sum.sharePointVersionedFiles()));
                addSummaryRow(summarySheet, sr++, "Volume des anciennes versions natives SharePoint (octets, hors volume récupérable)", String.valueOf(sum.sharePointOldVersionsBytes()));
                addSummaryRow(summarySheet, sr++, "Fichiers SharePoint au-delà du seuil de versions", String.valueOf(sum.sharePointVersionAlerts()));
            }
            addSummaryRow(summarySheet, sr++, "Date de l'analyse (UTC)", ISO_DATE.format(scan.getCreatedAt()));
            addSummaryRow(summarySheet, sr++, "Périmètre exporté", scope);
            addSummaryRow(summarySheet, sr++, "Lignes exportées", String.valueOf(rowIdx[0] - 1));
            addSummaryRow(summarySheet, sr++, "Avertissement légal", "Ce plan ne tient pas compte des obligations légales ou contractuelles de conservation. SpectraLLM ne modifie aucun fichier.");
            addSummaryRow(summarySheet, sr++, "Traçabilité acteur", "Sans authentification par utilisateur, l'acteur est indicatif. Le plan validé aide au travail ; il ne constitue pas une approbation probante.");

            wb.write(out);
            wb.dispose();
        }
    }

    private void writeCsv(CleaningScanEntity scan, String scope, String sep, Map<Long, CleaningScanFolderEntity> folderById,
                          OutputStream out, java.util.function.LongConsumer onProgress) throws IOException {
        // UTF-8 BOM for Excel French accents compatibility
        out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        if (scan.getStatus() == CleaningModels.ScanStatus.PARTIAL) {
            w.write("# ATTENTION : ANALYSE PARTIELLE — certains dossiers ou fichiers n'ont pas ete analyses en entier.\r\n");
        }
        w.write(String.join(sep,
                "Dossier", "Source", "Emplacement exact", "Chemin relatif", "Lien web", "ID externe",
                "Taille (octets)", "Modifie le (UTC)",
                "SHA-256", "Probleme", "Suggestion", "Raison", "Origine",
                "Type relation", "Score estime", "Alerte valeurs", "Etiquette retention", "Dans SpectraLLM", "Statut GED",
                "Statut decision", "Acteur (indicatif)",
                "Versions SharePoint", "Volume anciennes versions SharePoint (octets)", "Alerte versions"));
        w.write("\r\n");

        long[] count = {0};
        IOException[] ioErr = {null};
        streamRowsWithRelations(scan.getId(), scope, folderById, (item, rel) -> {
            if (ioErr[0] != null) return;
            try {
                w.write(String.join(sep,
                        csvCell(item.folderLabel(), sep),
                        csvCell("SHAREPOINT".equalsIgnoreCase(item.sourceType()) ? "SharePoint" : "Serveur", sep),
                        csvCell(item.displayPath(), sep),
                        csvCell(item.relativePath(), sep),
                        csvCell(item.webUrl(), sep),
                        csvCell(item.externalId(), sep),
                        String.valueOf(item.sizeBytes()),
                        csvCell(item.modifiedAt() != null ? ISO_DATE.format(item.modifiedAt()) : "", sep),
                        csvCell(item.sha256(), sep),
                        csvCell(item.issue(), sep),
                        csvCell(item.suggestion(), sep),
                        csvCell(item.reason(), sep),
                        csvCell(item.choiceSource(), sep),
                        csvCell(rel != null ? rel.relationType() : "", sep),
                        csvCell(rel != null ? String.format(Locale.ROOT, "%.0f%%", rel.score() * 100.0) : "", sep),
                        csvCell(rel != null && rel.differentValues() ? "DIFFERENT_VALUES" : "", sep),
                        csvCell(item.retentionLabel(), sep),
                        item.gedKnown() ? "Oui" : "Non",
                        csvCell(item.gedLifecycle(), sep),
                        csvCell(item.decisionStatus(), sep),
                        csvCell(item.decisionActor(), sep),
                        item.nativeVersionCount() != null ? String.valueOf(item.nativeVersionCount()) : "",
                        item.nativeVersionsBytes() != null ? String.valueOf(item.nativeVersionsBytes()) : "",
                        item.nativeVersionAlert() ? "TROP_DE_VERSIONS" : ""));
                w.write("\r\n");
                onProgress.accept(++count[0]);
            } catch (IOException e) {
                ioErr[0] = e;
            }
        });
        if (ioErr[0] != null) throw ioErr[0];
        w.flush();
    }

    private void writeJson(CleaningScanEntity scan, String scope, Map<Long, CleaningScanFolderEntity> folderById,
                           OutputStream out, java.util.function.LongConsumer onProgress) throws IOException {
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        w.write("{\"scanId\":");
        w.write(mapper.writeValueAsString(scan.getId()));
        w.write(",\"status\":");
        w.write(mapper.writeValueAsString(scan.getStatus().name()));
        w.write(",\"partial\":");
        w.write(String.valueOf(scan.getStatus() == CleaningModels.ScanStatus.PARTIAL));
        w.write(",\"planType\":");
        w.write(mapper.writeValueAsString("validated".equals(scope) ? "VALIDATED" : "PROPOSED"));
        w.write(",\"disclaimer\":\"Ce plan ne tient pas compte des obligations légales ou contractuelles de conservation.\",\"actorNotice\":\"Sans authentification par utilisateur, l'acteur est indicatif. Le plan validé aide au travail ; il ne constitue pas une approbation probante.\",\"items\":[");

        long[] count = {0};
        IOException[] ioErr = {null};
        streamRows(scan.getId(), scope, folderById, item -> {
            if (ioErr[0] != null) return;
            try {
                if (count[0] > 0) w.write(',');
                w.write(mapper.writeValueAsString(item));
                onProgress.accept(++count[0]);
            } catch (IOException e) {
                ioErr[0] = e;
            }
        });
        if (ioErr[0] != null) throw ioErr[0];
        w.write("]}");
        w.flush();
    }

    private record RelationExportInfo(String relationType, double score, boolean differentValues) {}

    private void streamRowsWithRelations(String scanId, String scope, Map<Long, CleaningScanFolderEntity> folderById,
                                         java.util.function.BiConsumer<CleaningDtos.FileItem, RelationExportInfo> consumer) {
        String filter = scopeWhereClause(scope);
        long lastId = 0L;
        while (true) {
            List<CleaningDtos.FileItem> batch = jdbcTemplate.query(
                    "SELECT * FROM cleaning_files WHERE scan_id = ? AND id > ?" + filter + " ORDER BY id ASC LIMIT ?",
                    (rs, i) -> queryService.mapFileRow(rs, folderById),
                    scanId, lastId, EXPORT_BATCH_SIZE);
            if (batch.isEmpty()) break;
            Long[] ids = batch.stream().map(CleaningDtos.FileItem::id).toArray(Long[]::new);
            Map<Long, RelationExportInfo> relByFileId = new HashMap<>();
            jdbcTemplate.query("""
                    SELECT file_id, relation_type, score, different_values
                    FROM cleaning_relations
                    WHERE scan_id = ? AND file_id = ANY(?)
                    """, rs -> {
                relByFileId.putIfAbsent(rs.getLong(1),
                        new RelationExportInfo(rs.getString(2), rs.getDouble(3), rs.getBoolean(4)));
            }, scanId, (Object) ids);
            for (CleaningDtos.FileItem item : batch) {
                consumer.accept(item, relByFileId.get(item.id()));
                lastId = item.id();
            }
            if (batch.size() < EXPORT_BATCH_SIZE) break;
        }
    }

    private void streamRows(String scanId, String scope, Map<Long, CleaningScanFolderEntity> folderById,
                            java.util.function.Consumer<CleaningDtos.FileItem> consumer) {
        streamRowsWithRelations(scanId, scope, folderById, (item, rel) -> consumer.accept(item));
    }

    private static String scopeWhereClause(String scope) {
        return switch (normalizeScope(scope)) {
            case "removable" -> " AND suggestion = 'REMOVE_CANDIDATE' ";
            case "to-archive" -> " AND suggestion = 'TO_ARCHIVE' ";
            case "validated" -> " AND (choice_source = 'USER' OR decision_status IN ('CARRIED_OVER', 'VALIDATED')) ";
            default -> "";
        };
    }

    private static void setString(Row row, int col, String val) {
        Cell cell = row.createCell(col, CellType.STRING);
        cell.setCellValue(val != null ? val : "");
    }

    private static void addSummaryRow(Sheet sheet, int r, String key, String val) {
        Row row = sheet.createRow(r);
        setString(row, 0, key);
        setString(row, 1, val);
    }

    /** Neutralise l'injection de formules tableur (=, +, -, @, TAB, CR) et applique le guillemetage CSV. */
    public static String csvCell(String raw, String sep) {
        if (raw == null || raw.isEmpty()) return "";
        String safe = raw;
        char first = safe.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            safe = "'" + safe;
        }
        if (safe.contains(sep) || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    private static String normalizeFormat(String format) {
        if (format == null || format.isBlank()) return "xlsx";
        return format.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) return "removable";
        return scope.trim().toLowerCase(Locale.ROOT);
    }

    private static String resolveSeparator(String sep) {
        return ",".equals(sep) ? "," : ";";
    }
}
