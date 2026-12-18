package fr.spectra.cleaning;

import fr.spectra.persistence.AuditLogEntity;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.service.GedService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.*;

/**
 * Relit un {@code documents-a-archiver-*.xlsx} complété par l'utilisateur (« Archivé le », « Nouvel emplacement »)
 * et passe les documents correspondants en ARCHIVED dans la GED.
 *
 * <p>Ne touche à aucun fichier. Rien n'est conservé entre l'aperçu et l'application : le fichier est relu et
 * revérifié, l'état de la GED ayant pu changer. Le lien se fait par l'empreinte SHA-256, pas par le chemin.</p>
 */
@Service
public class CleaningArchiveImportService {

    /** Sort d'une ligne dont « Archivé le » est rempli. */
    public enum RowStatus {
        /** Utilisé par SpectraLLM : sera archivé. */
        READY,
        ARCHIVED,
        ALREADY_ARCHIVED,
        /** Inconnu de la GED : rien à faire. */
        NOT_IN_GED,
        /** Le même contenu figure ailleurs dans le fichier, sans date d'archivage. */
        COPY_PENDING,
        INVALID_DATE,
        NO_FINGERPRINT,
        FAILED
    }

    public static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final int MAX_RETURNED_ROWS = 500;
    private static final int IN_CHUNK = 500;
    private static final int MAX_LOCATION = 2_000;
    private static final Logger log = LoggerFactory.getLogger(CleaningArchiveImportService.class);

    private static final String COL_NAME = CleaningArchiveExportService.HEADERS[1];
    private static final String COL_LOCATION = CleaningArchiveExportService.HEADERS[2];
    private static final String COL_SHA = CleaningArchiveExportService.HEADERS[13];
    private static final String COL_ARCHIVED_ON = CleaningArchiveExportService.HEADERS[14];
    private static final String COL_NEW_LOCATION = CleaningArchiveExportService.HEADERS[15];

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("uuuu-M-d").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("d/M/uuuu").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("d-M-uuuu").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("d.M.uuuu").withResolverStyle(ResolverStyle.STRICT));

    private final GedService gedService;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;

    public CleaningArchiveImportService(GedService gedService, JdbcTemplate jdbcTemplate,
                                        PlatformTransactionManager txManager) {
        this.gedService = gedService;
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    private record ParsedRow(int row, String fileName, String location, String sha256,
                             String rawDate, LocalDate archivedOn, String newLocation) {
        boolean filled() { return !rawDate.isEmpty(); }
    }

    public CleaningDtos.ArchiveImportResult importWorkbook(InputStream in, boolean apply, String actor) throws IOException {
        List<ParsedRow> parsed = parse(in);

        Set<String> stillInPlace = new HashSet<>();
        for (ParsedRow r : parsed) if (!r.filled() && !r.sha256().isEmpty()) stillInPlace.add(r.sha256());
        List<ParsedRow> filled = parsed.stream().filter(ParsedRow::filled).toList();
        Map<String, String> lifecycles = loadLifecycles(filled);

        String safeActor = CleaningDecisionService.normalizeActor(actor);
        Map<RowStatus, Integer> counts = new EnumMap<>(RowStatus.class);
        List<CleaningDtos.ArchiveImportRow> rows = new ArrayList<>();
        Map<String, RowStatus> doneBySha = new HashMap<>();
        List<String> archivedNow = new ArrayList<>();
        for (ParsedRow r : filled) {
            RowStatus status = classify(r, stillInPlace, lifecycles);
            String detail = null;
            if (status == RowStatus.READY) {
                RowStatus previous = doneBySha.get(r.sha256());
                if (previous != null) {
                    status = previous == RowStatus.FAILED ? RowStatus.FAILED : RowStatus.ALREADY_ARCHIVED;
                } else if (apply) {
                    try {
                        archive(r, safeActor);
                        status = RowStatus.ARCHIVED;
                        archivedNow.add(r.sha256());
                    } catch (RuntimeException e) {
                        log.warn("Réimport d'archivage : document {} non archivé ({})", r.sha256(), e.getMessage());
                        status = RowStatus.FAILED;
                        detail = e.getMessage();
                    }
                    doneBySha.put(r.sha256(), status);
                } else {
                    doneBySha.put(r.sha256(), RowStatus.READY);
                }
            }
            counts.merge(status, 1, Integer::sum);
            if (rows.size() < MAX_RETURNED_ROWS) {
                rows.add(new CleaningDtos.ArchiveImportRow(r.row(), r.fileName(), r.location(),
                        r.archivedOn() != null ? r.archivedOn().toString() : r.rawDate(),
                        r.newLocation(), status.name(), detail));
            }
        }
        refreshScans(archivedNow);

        Map<String, Integer> named = new LinkedHashMap<>();
        counts.forEach((k, v) -> named.put(k.name(), v));
        return new CleaningDtos.ArchiveImportResult(apply, filled.size(), named, rows, filled.size() > rows.size());
    }

    private static RowStatus classify(ParsedRow r, Set<String> stillInPlace, Map<String, String> lifecycles) {
        // Demain toléré : le poste peut être en avance sur le serveur (fuseaux horaires).
        if (r.archivedOn() == null || r.archivedOn().isAfter(LocalDate.now(ZoneOffset.UTC).plusDays(1))) {
            return RowStatus.INVALID_DATE;
        }
        if (r.sha256().isEmpty()) return RowStatus.NO_FINGERPRINT;
        String lifecycle = lifecycles.get(r.sha256());
        if (lifecycle == null) return RowStatus.NOT_IN_GED;
        if (IngestedFileEntity.Lifecycle.ARCHIVED.name().equals(lifecycle)) return RowStatus.ALREADY_ARCHIVED;
        return stillInPlace.contains(r.sha256()) ? RowStatus.COPY_PENDING : RowStatus.READY;
    }

    private void archive(ParsedRow r, String actor) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("source", "desherber");
        details.put("archivedOn", r.archivedOn().toString());
        details.put("previousLocation", r.location());
        if (!r.newLocation().isEmpty()) details.put("newLocation", r.newLocation());
        try (var ignored = gedService.lockDocument(r.sha256())) {
            txTemplate.executeWithoutResult(st -> {
                gedService.transitionLifecycle(r.sha256(), IngestedFileEntity.Lifecycle.ARCHIVED, actor);
                gedService.audit(r.sha256(), AuditLogEntity.Action.ARCHIVED, actor, details);
            });
        }
    }

    private Map<String, String> loadLifecycles(List<ParsedRow> rows) {
        Map<String, String> out = new HashMap<>();
        for (List<String> chunk : chunks(rows.stream().map(ParsedRow::sha256).filter(s -> !s.isEmpty()).distinct().toList())) {
            jdbcTemplate.query("SELECT sha256, lifecycle FROM ingested_files WHERE sha256 IN (" + marks(chunk) + ")",
                    rs -> { out.put(rs.getString(1), rs.getString(2)); }, chunk.toArray());
        }
        return out;
    }

    /** Les analyses déjà faites affichent l'usage dans SpectraLLM : le tenir à jour. */
    private void refreshScans(List<String> shas) {
        for (List<String> chunk : chunks(shas)) {
            jdbcTemplate.update("UPDATE cleaning_files SET ged_lifecycle = 'ARCHIVED' WHERE ged_known = TRUE AND sha256 IN ("
                    + marks(chunk) + ")", chunk.toArray());
        }
    }

    private static List<List<String>> chunks(List<String> all) {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i += IN_CHUNK) out.add(all.subList(i, Math.min(all.size(), i + IN_CHUNK)));
        return out;
    }

    private static String marks(List<String> chunk) {
        return String.join(", ", Collections.nCopies(chunk.size(), "?"));
    }

    // ── Lecture du classeur ──────────────────────────────────────────────────

    private static List<ParsedRow> parse(InputStream in) throws IOException {
        List<ParsedRow> out = new ArrayList<>();
        boolean recognized = false;
        try (XSSFWorkbook wb = new XSSFWorkbook(in)) {
            DataFormatter fmt = new DataFormatter(Locale.FRANCE);
            fmt.setUseCachedValuesForFormulaCells(true);
            for (Sheet sheet : wb) {
                Map<String, Integer> cols = headerColumns(sheet.getRow(sheet.getFirstRowNum()), fmt);
                if (!cols.keySet().containsAll(List.of(COL_SHA, COL_ARCHIVED_ON))) continue;
                recognized = true;
                for (Row row : sheet) {
                    if (row.getRowNum() == sheet.getFirstRowNum()) continue;
                    String sha = text(row, cols.get(COL_SHA), fmt).toLowerCase(Locale.ROOT);
                    Cell dateCell = row.getCell(cols.get(COL_ARCHIVED_ON));
                    String rawDate = text(row, cols.get(COL_ARCHIVED_ON), fmt);
                    if (sha.isEmpty() && rawDate.isEmpty()) continue;
                    String newLocation = text(row, cols.get(COL_NEW_LOCATION), fmt);
                    out.add(new ParsedRow(row.getRowNum() + 1,
                            text(row, cols.get(COL_NAME), fmt), text(row, cols.get(COL_LOCATION), fmt),
                            sha.matches("[0-9a-f]{64}") ? sha : "",
                            rawDate, rawDate.isEmpty() ? null : date(dateCell, rawDate),
                            newLocation.length() > MAX_LOCATION ? newLocation.substring(0, MAX_LOCATION) : newLocation));
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            // POI signale un classeur invalide (ancien .xls, archive corrompue, bombe zip) par diverses exceptions.
            throw new IllegalArgumentException("Ce fichier n'est pas un classeur Excel (.xlsx) lisible.", e);
        }
        if (!recognized) {
            throw new IllegalArgumentException("Colonnes « " + COL_SHA + " » et « " + COL_ARCHIVED_ON
                    + " » introuvables : importez le fichier téléchargé depuis l'onglet « À archiver ».");
        }
        return out;
    }

    private static Map<String, Integer> headerColumns(Row header, DataFormatter fmt) {
        Map<String, Integer> cols = new HashMap<>();
        if (header == null) return cols;
        for (Cell c : header) cols.putIfAbsent(fmt.formatCellValue(c).trim(), c.getColumnIndex());
        return cols;
    }

    private static String text(Row row, Integer col, DataFormatter fmt) {
        Cell c = col != null ? row.getCell(col) : null;
        return c != null ? fmt.formatCellValue(c).trim() : "";
    }

    private static LocalDate date(Cell cell, String raw) {
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (type == CellType.NUMERIC) {
            return DateUtil.isCellDateFormatted(cell) ? cell.getLocalDateTimeCellValue().toLocalDate() : null;
        }
        for (DateTimeFormatter f : DATE_FORMATS) {
            try { return LocalDate.parse(raw, f); } catch (DateTimeParseException ignored) { /* format suivant */ }
        }
        return null;
    }
}
