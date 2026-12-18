package fr.spectra.cleaning;

import org.apache.poi.common.usermodel.HyperlinkType;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Génération en flux du fichier Excel « documents-a-archiver-AAAA-MM-JJ.xlsx » (L6-7 — §4.15.8).
 *
 * <ul>
 *   <li>Feuille « À archiver » : 16 colonnes exactes, valeurs texte explicites (zéro injection de formule),
 *       tailles numériques, vraies dates, contrôle en direct de chaque fichier avant export,
 *       en-tête figé, filtre automatique, mise en page paysage, multi-feuilles au-delà de 1 048 575 lignes.</li>
 *   <li>Feuille « À lire » : périmètre, totaux identiques à l'écran, familles en attente, avertissement
 *       display-path, mode d'emploi et rappels légaux/lecture seule.</li>
 * </ul>
 */
@Service
public class CleaningArchiveExportService {

    private static final int BATCH_SIZE = 1_000;
    private static final int MAX_ROWS_PER_SHEET = 1_048_575;
    private static final int MAX_HYPERLINKS_PER_SHEET = 65_530;
    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HUMAN_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    /** En-têtes relus par {@link CleaningArchiveImportService}. */
    static final String[] HEADERS = {
            "N°",
            "Nom du fichier",
            "Emplacement exact",
            "Dossier",
            "Source",
            "Lien",
            "Taille (Mo)",
            "Modifié le",
            "Raison",
            "Version à garder",
            "Emplacement de la version à garder",
            "Utilisé par SpectraLLM",
            "À vérifier",
            "Empreinte SHA-256",
            "Archivé le",
            "Nouvel emplacement"
    };

    private static final int[] COL_WIDTHS = {
            8, 34, 64, 44, 14, 16, 14, 20, 36, 32, 60, 22, 34, 68, 18, 32
    };

    private final CleaningScanRepository scanRepo;
    private final CleaningQueryService queryService;
    private final CleaningVersionService versionService;
    private final LocalCleaningSource localSource;
    private final JdbcTemplate jdbcTemplate;

    public CleaningArchiveExportService(CleaningScanRepository scanRepo,
                                        CleaningQueryService queryService,
                                        CleaningVersionService versionService,
                                        LocalCleaningSource localSource,
                                        JdbcTemplate jdbcTemplate) {
        this.scanRepo = scanRepo;
        this.queryService = queryService;
        this.versionService = versionService;
        this.localSource = localSource;
        this.jdbcTemplate = jdbcTemplate;
    }

    public String buildArchiveFileName() {
        return "documents-a-archiver-" + FILE_DATE.format(Instant.now()) + ".xlsx";
    }

    public void writeArchiveXlsx(String scanId, OutputStream out) throws IOException {
        writeArchiveXlsx(scanId, CleaningVersionService.ArchiveFilter.NONE, out);
    }

    /** Exporte ce que l'écran affiche : mêmes filtres, rappelés dans la feuille « À lire ». */
    public void writeArchiveXlsx(String scanId, CleaningVersionService.ArchiveFilter filter, OutputStream out)
            throws IOException {
        CleaningScanEntity scan = scanRepo.findById(scanId)
                .orElseThrow(() -> new NoSuchElementException("Analyse introuvable : " + scanId));
        if (scan.getStatus() != CleaningModels.ScanStatus.COMPLETED
                && scan.getStatus() != CleaningModels.ScanStatus.PARTIAL) {
            throw new IllegalStateException("L'export des documents à archiver n'est disponible que pour une analyse terminée ou partielle.");
        }

        Map<Long, CleaningScanFolderEntity> folderById = queryService.loadFolderMap(scanId);

        try (SXSSFWorkbook wb = new SXSSFWorkbook(200)) {
            wb.setCompressTempFiles(true);

            CellStyle headerStyle = wb.createCellStyle();
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            headerStyle.setFont(headerFont);

            CellStyle numStyle = wb.createCellStyle();
            numStyle.setDataFormat(wb.createDataFormat().getFormat("0.00"));

            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.createDataFormat().getFormat("yyyy-mm-dd hh:mm"));

            int sheetIndex = 1;
            Sheet currentSheet = createArchiveSheet(wb, "À archiver", headerStyle);
            int rowInSheet = 1;
            int hyperlinksInSheet = 0;
            long globalRowNum = 0L;
            long totalBytes = 0L;
            long modifiedOrMissingCount = 0L;

            StringBuilder where = new StringBuilder(" WHERE f.scan_id = ? AND f.suggestion = 'TO_ARCHIVE' ");
            List<Object> filterParams = new ArrayList<>();
            filterParams.add(scanId);
            filter.appendTo(where, filterParams);

            long lastId = 0L;
            while (true) {
                record RawArchiveRow(CleaningDtos.FileItem item, String realPath) {}
                List<Object> params = new ArrayList<>(filterParams);
                params.add(lastId);
                params.add(BATCH_SIZE);
                List<RawArchiveRow> batch = jdbcTemplate.query(
                        "SELECT f.* FROM cleaning_files f" + where + " AND f.id > ? ORDER BY f.id ASC LIMIT ?", (rs, i) -> new RawArchiveRow(
                        queryService.mapFileRow(rs, folderById),
                        rs.getString("real_path")),
                        params.toArray());
                if (batch.isEmpty()) break;

                List<CleaningDtos.FileItem> items = batch.stream().map(RawArchiveRow::item).toList();
                Map<Long, CleaningVersionService.CurrentVersionInfo> curByFile =
                        versionService.loadCurrentVersionInfoForFiles(scanId, items, folderById);
                Map<Long, String> evidenceByFile = loadEvidenceBatch(scanId, items);

                for (RawArchiveRow raw : batch) {
                    CleaningDtos.FileItem item = raw.item();
                    lastId = item.id();

                    if (rowInSheet >= MAX_ROWS_PER_SHEET) {
                        sheetIndex++;
                        currentSheet = createArchiveSheet(wb, "À archiver (" + sheetIndex + ")", headerStyle);
                        rowInSheet = 1;
                        hyperlinksInSheet = 0;
                    }

                    globalRowNum++;
                    totalBytes += item.sizeBytes();

                    String fileName = extractFileName(item.relativePath());
                    String parentFolder = extractParentFolder(item.displayPath(), fileName);
                    String sourceLabel = "SHAREPOINT".equalsIgnoreCase(item.sourceType()) ? "SharePoint" : "Serveur";
                    String reasonLabel = resolveReasonLabel(item.reason(), evidenceByFile.get(item.id()));
                    CleaningVersionService.CurrentVersionInfo cur = curByFile.get(item.id());
                    boolean gedActive = item.gedKnown() && (item.gedLifecycle() == null || !"ARCHIVED".equalsIgnoreCase(item.gedLifecycle()));

                    // Live pre-export check (§4.15.8) + SharePoint retention label (§4.16.6)
                    String verifyNote = "SHAREPOINT".equalsIgnoreCase(item.sourceType())
                            ? (item.retentionLabel() != null && !item.retentionLabel().isBlank()
                                ? "Étiquette de rétention : " + item.retentionLabel() : "")
                            : checkFileLiveStatus(raw.realPath(), item.sizeBytes(), item.modifiedAt());
                    if (!verifyNote.isEmpty()) modifiedOrMissingCount++;

                    Row row = currentSheet.createRow(rowInSheet++);
                    Cell numCell = row.createCell(0, CellType.NUMERIC);
                    numCell.setCellValue((double) globalRowNum);

                    setString(row, 1, fileName);
                    setString(row, 2, item.displayPath());
                    setString(row, 3, parentFolder);
                    setString(row, 4, sourceLabel);
                    if (item.webUrl() != null && !item.webUrl().isBlank()) {
                        Cell linkCell = row.createCell(5, CellType.STRING);
                        if (hyperlinksInSheet < MAX_HYPERLINKS_PER_SHEET) {
                            linkCell.setCellValue("Ouvrir");
                            Hyperlink link = wb.getCreationHelper().createHyperlink(HyperlinkType.URL);
                            link.setAddress(item.webUrl());
                            linkCell.setHyperlink(link);
                            hyperlinksInSheet++;
                        } else {
                            linkCell.setCellValue(item.webUrl());
                        }
                    } else {
                        setString(row, 5, "");
                    }

                    Cell mbCell = row.createCell(6, CellType.NUMERIC);
                    mbCell.setCellValue(item.sizeBytes() / (1024.0 * 1024.0));
                    mbCell.setCellStyle(numStyle);

                    if (item.modifiedAt() != null) {
                        Cell dtCell = row.createCell(7, CellType.NUMERIC);
                        dtCell.setCellValue(Date.from(item.modifiedAt()));
                        dtCell.setCellStyle(dateStyle);
                    } else {
                        setString(row, 7, "");
                    }

                    setString(row, 8, reasonLabel);
                    setString(row, 9, cur != null ? cur.currentName() : "");
                    setString(row, 10, cur != null ? cur.currentDisplayPath() : "");
                    setString(row, 11, gedActive ? "Oui" : "Non");
                    setString(row, 12, verifyNote);
                    setString(row, 13, item.sha256() != null ? item.sha256() : "");
                    setString(row, 14, ""); // Archivé le (à remplir par l'utilisateur)
                    setString(row, 15, ""); // Nouvel emplacement (à remplir par l'utilisateur)
                }
                if (batch.size() < BATCH_SIZE) break;
            }

            // Sheet 2: « À lire » (§4.15.8)
            Sheet readme = wb.createSheet("À lire");
            readme.setColumnWidth(0, 36 * 256);
            readme.setColumnWidth(1, 90 * 256);
            readme.getPrintSetup().setLandscape(true);

            Long pendingFamilies = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM cleaning_version_families
                    WHERE scan_id = ? AND user_status = 'PENDING'
                    """, Long.class, scanId);
            long pendingVal = pendingFamilies != null ? pendingFamilies : 0L;
            List<String> serverPathFolders = folderById.values().stream()
                    .filter(localSource::hasServerPathsOnly).map(CleaningScanFolderEntity::getLabel).toList();

            int r = 0;
            addInfoRow(readme, r++, "Analyse", scan.getLabel() != null ? scan.getLabel() : scan.getId(), headerStyle);
            addInfoRow(readme, r++, "Dossiers analysés",
                    String.join(", ", folderById.values().stream().map(CleaningScanFolderEntity::getLabel).toList()), headerStyle);
            addInfoRow(readme, r++, "Date de l'analyse (UTC)", HUMAN_DATE.format(scan.getCreatedAt()), headerStyle);
            addInfoRow(readme, r++, "Date de génération du fichier (UTC)", HUMAN_DATE.format(Instant.now()), headerStyle);
            addInfoRow(readme, r++, "État de l'analyse",
                    scan.getStatus() == CleaningModels.ScanStatus.PARTIAL
                            ? "PARTIELLE (certains dossiers ou fichiers n'ont pas pu être analysés en entier)"
                            : "COMPLÈTE", headerStyle);
            addInfoRow(readme, r++, "Nombre de documents à archiver", String.valueOf(globalRowNum), headerStyle);
            addInfoRow(readme, r++, "Volume total à archiver",
                    String.format(Locale.FRANCE, "%.2f Mo (%d octets)", totalBytes / (1024.0 * 1024.0), totalBytes), headerStyle);
            addInfoRow(readme, r++, "Familles d'anciennes versions encore en attente d'avis", String.valueOf(pendingVal), headerStyle);
            addInfoRow(readme, r++, "Fichiers modifiés ou introuvables au contrôle avant export", String.valueOf(modifiedOrMissingCount), headerStyle);
            CleaningDtos.ScanSummary sum = queryService.parseSummary(scan);
            if (sum != null && sum.sharePointVersionedFiles() > 0) {
                addInfoRow(readme, r++, "Anciennes versions natives SharePoint",
                        String.format(Locale.FRANCE,
                                "%d fichier(s) des familles analysées conservent des versions antérieures dans SharePoint : %.2f Mo (%d octets). "
                                        + "Ce volume n'est pas compris dans le volume à archiver ; il se gère dans l'historique des versions SharePoint "
                                        + "ou par la limite de versions de la bibliothèque. %d fichier(s) dépassent le seuil d'alerte.",
                                sum.sharePointVersionedFiles(), sum.sharePointOldVersionsBytes() / (1024.0 * 1024.0),
                                sum.sharePointOldVersionsBytes(), sum.sharePointVersionAlerts()), headerStyle);
            }
            if (filter.active()) {
                addInfoRow(readme, r++, "Liste filtrée",
                        "Ce fichier ne contient que les documents affichés à l'écran au moment de l'export, pas toute la liste à archiver.", headerStyle);
            }
            if (!serverPathFolders.isEmpty()) {
                addInfoRow(readme, r++, "Avertissement chemins",
                        "Les emplacements de ces dossiers sont des chemins du serveur, à ouvrir depuis le serveur et non depuis un poste : "
                                + String.join(", ", serverPathFolders)
                                + ". Un administrateur peut déclarer leur chemin réseau (display-path).", headerStyle);
            }
            addInfoRow(readme, r++, "Mode d'emploi",
                    "1. Ouvrez l'onglet « À archiver ». 2. Copiez l'emplacement exact dans l'explorateur de votre poste pour ouvrir ou déplacer chaque fichier. 3. Renseignez « Archivé le » et « Nouvel emplacement » au fur et à mesure. 4. Réimportez ce fichier dans Désherber pour que SpectraLLM cesse d'utiliser les documents archivés.", headerStyle);
            addInfoRow(readme, r++, "Qui archive ?",
                    "SpectraLLM produit cette liste mais n'archive, ne déplace et ne supprime aucun fichier. L'archivage est réalisé par vous avec vos outils habituels.", headerStyle);
            addInfoRow(readme, r++, "Avertissement légal",
                    "Cette liste ne tient pas compte des obligations légales ou contractuelles de conservation.", headerStyle);

            wb.write(out);
            wb.dispose();
        }
    }

    private static Sheet createArchiveSheet(SXSSFWorkbook wb, String title, CellStyle headerStyle) {
        Sheet sheet = wb.createSheet(title);
        sheet.createFreezePane(0, 1);
        sheet.setAutoFilter(new CellRangeAddress(0, 0, 0, HEADERS.length - 1));
        sheet.getPrintSetup().setLandscape(true);
        for (int c = 0; c < COL_WIDTHS.length; c++) {
            sheet.setColumnWidth(c, COL_WIDTHS[c] * 256);
        }
        Row hRow = sheet.createRow(0);
        for (int c = 0; c < HEADERS.length; c++) {
            Cell cell = hRow.createCell(c, CellType.STRING);
            cell.setCellValue(HEADERS[c]);
            cell.setCellStyle(headerStyle);
        }
        return sheet;
    }

    private Map<Long, String> loadEvidenceBatch(String scanId, List<CleaningDtos.FileItem> items) {
        if (items.isEmpty()) return Map.of();
        Long[] ids = items.stream().map(CleaningDtos.FileItem::id).toArray(Long[]::new);
        Map<Long, String> out = new HashMap<>();
        jdbcTemplate.query("""
                SELECT file_id, evidence_json
                FROM cleaning_version_members
                WHERE scan_id = ? AND file_id = ANY(?)
                """, rs -> {
            String ev = rs.getString(2);
            if (ev != null && !ev.isBlank()) out.putIfAbsent(rs.getLong(1), ev);
        }, scanId, (Object) ids);
        return out;
    }

    private static String checkFileLiveStatus(String realPath, long expectedSize, Instant expectedModified) {
        if (realPath == null || realPath.isBlank()) return "";
        try {
            Path p = Path.of(realPath);
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                return "Fichier introuvable depuis l'analyse";
            }
            BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.size() != expectedSize) {
                return "Fichier modifié depuis l'analyse (taille différente)";
            }
            if (expectedModified != null && attrs.lastModifiedTime() != null) {
                long diffSec = Math.abs(attrs.lastModifiedTime().toInstant().getEpochSecond() - expectedModified.getEpochSecond());
                if (diffSec > 2L) {
                    return "Fichier modifié depuis l'analyse (date différente)";
                }
            }
            return "";
        } catch (Exception e) {
            return "Fichier inaccessible lors du contrôle avant export";
        }
    }

    private static String resolveReasonLabel(String reason, String evidence) {
        if ("USER_ARCHIVE".equals(reason)) return "Ajouté par l'utilisateur";
        if (evidence != null && !evidence.isBlank()) return evidence;
        if ("OLD_VERSION_CONFIRMED".equals(reason)) return "Ancienne version confirmée";
        return reason != null ? reason : "";
    }

    private static String extractFileName(String relPath) {
        if (relPath == null) return "";
        int slash = relPath.lastIndexOf('/');
        return slash >= 0 ? relPath.substring(slash + 1) : relPath;
    }

    private static String extractParentFolder(String displayPath, String fileName) {
        if (displayPath == null || displayPath.isBlank()) return "";
        if (!fileName.isEmpty() && displayPath.endsWith(fileName)) {
            String trimmed = displayPath.substring(0, displayPath.length() - fileName.length());
            if (trimmed.endsWith("\\") || trimmed.endsWith("/")) {
                return trimmed.substring(0, trimmed.length() - 1);
            }
            return trimmed;
        }
        return displayPath;
    }

    private static void setString(Row row, int col, String val) {
        Cell cell = row.createCell(col, CellType.STRING);
        cell.setCellValue(val != null ? val : "");
    }

    private static void addInfoRow(Sheet sheet, int r, String label, String value, CellStyle labelStyle) {
        Row row = sheet.createRow(r);
        Cell c0 = row.createCell(0, CellType.STRING);
        c0.setCellValue(label);
        c0.setCellStyle(labelStyle);
        setString(row, 1, value);
    }
}
