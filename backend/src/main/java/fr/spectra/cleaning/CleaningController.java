package fr.spectra.cleaning;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * API REST du module Désherber (/api/ged/cleaning — §4.11, Lot 2).
 */
@RestController
@RequestMapping("/api/ged/cleaning")
@Tag(name = "Désherber (Cleaning)", description = "Analyse de doublons et plan de nettoyage en lecture seule")
public class CleaningController {

    private final CleaningProperties properties;
    private final LocalCleaningSource localSource;
    private final SharePointCleaningSource sharePointSource;
    private final CleaningScanService scanService;
    private final CleaningQueryService queryService;
    private final CleaningExportService exportService;
    private final CleaningCorrectionService correctionService;
    private final CleaningVersionService versionService;
    private final CleaningArchiveExportService archiveExportService;
    private final CleaningDecisionService decisionService;
    private final CleaningDiffService diffService;
    private final CleaningLlmAssistService llmAssistService;
    private final CleaningArchiveImportService archiveImportService;

    public CleaningController(CleaningProperties properties,
                              LocalCleaningSource localSource,
                              SharePointCleaningSource sharePointSource,
                              CleaningScanService scanService,
                              CleaningQueryService queryService,
                              CleaningExportService exportService,
                              CleaningCorrectionService correctionService,
                              CleaningVersionService versionService,
                              CleaningArchiveExportService archiveExportService,
                              CleaningDecisionService decisionService,
                              CleaningDiffService diffService,
                              CleaningLlmAssistService llmAssistService,
                              CleaningArchiveImportService archiveImportService) {
        this.properties = properties;
        this.localSource = localSource;
        this.sharePointSource = sharePointSource;
        this.scanService = scanService;
        this.queryService = queryService;
        this.exportService = exportService;
        this.correctionService = correctionService;
        this.versionService = versionService;
        this.archiveExportService = archiveExportService;
        this.decisionService = decisionService;
        this.diffService = diffService;
        this.llmAssistService = llmAssistService;
        this.archiveImportService = archiveImportService;
    }

    @GetMapping("/capabilities")
    @Operation(summary = "Capacités du module Désherber (répond même si désactivé)")
    public Map<String, Object> capabilities() {
        List<Map<String, Object>> roots = localSource.listRoots().stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("label", r.label());
            m.put("displayPath", r.displayPath());
            m.put("hasDisplayPath", r.hasDisplayPath());
            m.put("available", r.available());
            return m;
        }).toList();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("enabled", properties.isEnabled());
        resp.put("activeScanId", scanService.getActiveScanId());
        resp.put("roots", roots);
        resp.put("limits", Map.of(
                "maxFolders", properties.getMaxFolders(),
                "maxFiles", properties.getMaxFiles(),
                "concurrency", properties.getConcurrency(),
                "maxSubfoldersPerLevel", LocalCleaningSource.MAX_SUBFOLDERS_PER_LEVEL,
                "asyncExportThreshold", CleaningExportService.ASYNC_THRESHOLD_ROWS,
                "similarityThreshold", properties.getSimilarityThreshold()
        ));
        List<Map<String, Object>> spConnections = properties.getSharepoint().getConnections().stream().map(c -> {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", c.getId());
            cm.put("label", c.getLabel() != null && !c.getLabel().isBlank() ? c.getLabel() : c.getId());
            // NEVER expose secretEnv / certificateEnv / tenantId / clientId secrets here!
            cm.put("sites", c.getSites().stream().map(s -> Map.of(
                    "url", s.getUrl() != null ? s.getUrl() : "",
                    "label", s.getLabel() != null && !s.getLabel().isBlank() ? s.getLabel() : (s.getUrl() != null ? s.getUrl() : "")
            )).toList());
            return cm;
        }).toList();

        resp.put("sources", Map.of(
                "local", Map.of("enabled", properties.isEnabled(), "available", roots.stream().anyMatch(r -> Boolean.TRUE.equals(r.get("available")))),
                "sharepoint", Map.of(
                        "enabled", properties.getSharepoint().isEnabled(),
                        "configured", sharePointSource.isEnabledAndConfigured(),
                        "connections", spConnections)
        ));
        resp.put("p2Enabled", true);
        resp.put("llmAssist", llmAssistService.capabilities());
        return resp;
    }

    @PostMapping("/sharepoint/test-connection")
    @Operation(summary = "Teste la connexion lecture seule à un site SharePoint autorisé (L3-2)")
    public ResponseEntity<Map<String, Object>> testSharePointConnection(@RequestBody Map<String, String> body) {
        String connectionId = body != null ? body.get("connectionId") : null;
        String siteUrl = body != null ? body.get("siteUrl") : null;
        try {
            SharePointCleaningSource.ConnectionTestResult res = sharePointSource.testConnection(connectionId, siteUrl);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", res.status());
            out.put("message", res.message());
            out.put("siteId", res.siteId());
            out.put("driveCount", res.driveCount());
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("status", "INVALID_REQUEST", "message", e.getMessage()));
        }
    }

    @GetMapping("/folders")
    @Operation(summary = "Sous-dossiers directs d'un dossier autorisé (LOCAL ou SHAREPOINT, max 100)")
    public ResponseEntity<Map<String, Object>> listFolders(
            @RequestParam(defaultValue = "LOCAL") String source,
            @RequestParam(required = false) String connectionId,
            @RequestParam(required = false) String parent,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "100") int limit) {
        try {
            CleaningSource.FolderListResult res;
            if ("SHAREPOINT".equalsIgnoreCase(source)) {
                res = sharePointSource.listNodes(connectionId, parent, q, limit);
            } else if ("LOCAL".equalsIgnoreCase(source)) {
                res = localSource.listSubfolders(parent, q, limit);
            } else {
                return ResponseEntity.badRequest().body(Map.of("error", "Source non prise en charge : " + source));
            }
            return ResponseEntity.ok(Map.of(
                    "folders", res.folders(),
                    "truncated", res.truncated(),
                    "totalDirectChildren", res.totalDirectChildren()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/scans")
    @Operation(summary = "Lance une analyse en lecture seule (202 Accepted, 409 si déjà actif)")
    public ResponseEntity<Map<String, Object>> startScan(@RequestBody CleaningDtos.ScanRequest request) {
        try {
            CleaningScanService.LaunchResult launched = scanService.startScan(request);
            Map<String, Object> body = toScanPayload(launched.scan(), false);
            body.put("absorbedFolders", launched.absorbedFolders());
            return ResponseEntity.accepted().body(body);
        } catch (CleaningScanService.ModuleDisabledException e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
        } catch (CleaningScanService.ScanConflictException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage(),
                    "activeScanId", Objects.requireNonNullElse(scanService.getActiveScanId(), "")));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans")
    @Operation(summary = "Liste paginée des analyses")
    public Map<String, Object> listScans(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<CleaningScanEntity> p = scanService.listScans(page, size);
        return Map.of(
                "content", p.getContent().stream().map(s -> toScanPayload(s, false)).toList(),
                "page", p.getNumber(),
                "size", p.getSize(),
                "totalElements", p.getTotalElements(),
                "totalPages", p.getTotalPages()
        );
    }

    @GetMapping("/scans/{id}")
    @Operation(summary = "État, phase, progression et résumé d'une analyse")
    public ResponseEntity<Map<String, Object>> getScan(@PathVariable String id) {
        return scanService.getScan(id)
                .map(s -> ResponseEntity.ok(toScanPayload(s, true)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/scans/{id}/cancel")
    @Operation(summary = "Demande l'annulation d'une analyse en cours")
    public ResponseEntity<Map<String, Object>> cancelScan(@PathVariable String id) {
        if (scanService.getScan(id).isEmpty()) return ResponseEntity.notFound().build();
        boolean cancelled = scanService.cancelScan(id);
        return ResponseEntity.ok(Map.of("id", id, "cancelRequested", cancelled));
    }

    @DeleteMapping("/scans/{id}")
    @Operation(summary = "Supprime les résultats d'une analyse (sans toucher aux fichiers ni à la GED)")
    public ResponseEntity<Map<String, Object>> deleteScan(@PathVariable String id) {
        try {
            scanService.deleteScan(id);
            return ResponseEntity.ok(Map.of("id", id, "deleted", true));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (CleaningScanService.ScanConflictException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/groups")
    @Operation(summary = "Groupes paginés par curseur (copies exactes ou ressemblances SAME_TEXT/NEAR_COPY/REVIEW)")
    public ResponseEntity<?> listGroups(
            @PathVariable String id,
            @RequestParam(defaultValue = "EXACT") String type,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) Boolean across,
            @RequestParam(defaultValue = "reclaimable") String sort,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            if ("EXACT".equalsIgnoreCase(type)) {
                return ResponseEntity.ok(queryService.listExactGroups(id, folderId, across, sort, q, cursor, limit));
            }
            return ResponseEntity.ok(queryService.listRelationGroups(id, type, folderId, across, q, cursor, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/scans/{id}/groups/{sha256}/files")
    @Operation(summary = "Membres paginés d'un groupe exact")
    public ResponseEntity<?> listGroupFiles(
            @PathVariable String id,
            @PathVariable String sha256,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        try {
            return ResponseEntity.ok(queryService.listGroupFiles(id, sha256, cursor, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/scans/{id}/files")
    @Operation(summary = "Liste paginée par curseur des fichiers d'une analyse")
    public ResponseEntity<?> listFiles(
            @PathVariable String id,
            @RequestParam(required = false) String issue,
            @RequestParam(required = false) String suggestion,
            @RequestParam(required = false) String reason,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer olderThanYears,
            @RequestParam(defaultValue = "id") String sort,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            return ResponseEntity.ok(queryService.listFiles(
                    id, issue, suggestion, reason, folderId, q, olderThanYears, sort, cursor, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/folder-overlaps")
    @Operation(summary = "Dossiers partageant le plus de copies exactes")
    public ResponseEntity<?> folderOverlaps(@PathVariable String id) {
        try {
            return ResponseEntity.ok(queryService.getFolderOverlaps(id));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    // ── Lot 4: Corrections, preferred folders, bulk actions & atomic undo ────

    @PatchMapping("/scans/{id}/groups/{sha256}")
    @Operation(summary = "Corrige un groupe exact (changer la référence, tout garder, revenir à la règle)")
    public ResponseEntity<?> patchGroup(
            @PathVariable String id,
            @PathVariable String sha256,
            @RequestParam(defaultValue = "api") String actor,
            @RequestBody CleaningDtos.GroupPatchRequest request) {
        try {
            return ResponseEntity.ok(correctionService.patchGroup(id, sha256, request, actor));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/scans/{id}/preferred-folders")
    @Operation(summary = "Met à jour les dossiers privilégiés et recalcule les références non manuelles")
    public ResponseEntity<?> updatePreferredFolders(
            @PathVariable String id,
            @RequestBody CleaningDtos.PreferredFoldersRequest request) {
        try {
            return ResponseEntity.ok(correctionService.updatePreferredFolders(id, request));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/scans/{id}/bulk")
    @Operation(summary = "Action en masse par critère (synchrone <= 1 000, asynchrone > 1 000)")
    public ResponseEntity<?> executeBulk(
            @PathVariable String id,
            @RequestBody CleaningDtos.BulkActionRequest request) {
        try {
            CleaningCorrectionService.BulkDispatchResult res = correctionService.executeBulk(id, request);
            if (res.async()) {
                return ResponseEntity.accepted().body(res.asyncJob());
            }
            return ResponseEntity.ok(res.syncResult());
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (CleaningCorrectionService.CountMismatchException e) {
            return ResponseEntity.status(409).body(Map.of(
                    "error", e.getMessage(),
                    "actualCount", e.getActualCount(),
                    "expectedCount", e.getExpectedCount(),
                    "requiresConfirmation", true));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/bulk-jobs/{jobId}")
    @Operation(summary = "Progression d'une action en masse asynchrone")
    public ResponseEntity<?> getBulkJob(@PathVariable String jobId) {
        return correctionService.getBulkJob(jobId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/scans/{id}/undo/{undoToken}")
    @Operation(summary = "Annule atomiquement une correction unitaire ou en masse")
    public ResponseEntity<?> undo(
            @PathVariable String id,
            @PathVariable String undoToken) {
        try {
            return ResponseEntity.ok(correctionService.undo(id, undoToken));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/export")
    @Operation(summary = "Exporte le plan de nettoyage en flux (xlsx, csv ou json)")
    public ResponseEntity<StreamingResponseBody> exportPlan(
            @PathVariable String id,
            @RequestParam(defaultValue = "xlsx") String format,
            @RequestParam(defaultValue = "removable") String scope,
            @RequestParam(defaultValue = ";") String separator) {
        try {
            CleaningScanEntity scan = exportService.requireExportableScan(id);
            String fmt = format.trim().toLowerCase(Locale.ROOT);
            String fileName = exportService.buildFileName(scan, fmt, scope.trim().toLowerCase(Locale.ROOT));
            MediaType mediaType = switch (fmt) {
                case "xlsx" -> MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                case "csv" -> MediaType.parseMediaType("text/csv;charset=UTF-8");
                case "json" -> MediaType.APPLICATION_JSON;
                default -> throw new IllegalArgumentException("Format non pris en charge : " + format);
            };
            StreamingResponseBody body = outputStream -> exportService.streamExport(id, fmt, scope, separator, outputStream);
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(fileName, StandardCharsets.UTF_8).build().toString())
                    .body(body);
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @PostMapping("/scans/{id}/export-jobs")
    @Operation(summary = "Lance la préparation asynchrone d'un export volumineux (> 5 000 lignes)")
    public ResponseEntity<?> startExportJob(
            @PathVariable String id,
            @RequestParam(defaultValue = "xlsx") String format,
            @RequestParam(defaultValue = "removable") String scope,
            @RequestParam(defaultValue = ";") String separator) {
        try {
            return ResponseEntity.accepted().body(exportService.startAsyncExport(id, format, scope, separator));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/export-jobs/{jobId}")
    public ResponseEntity<?> getExportJob(@PathVariable String jobId) {
        return exportService.getExportJob(jobId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/export-jobs/{jobId}/download")
    public ResponseEntity<StreamingResponseBody> downloadExportJob(@PathVariable String jobId) {
        Optional<CleaningExportService.ExportJob> jobOpt = exportService.getExportJob(jobId);
        Optional<Path> fileOpt = exportService.getCompletedExportFile(jobId);
        if (jobOpt.isEmpty() || fileOpt.isEmpty()) return ResponseEntity.notFound().build();
        CleaningExportService.ExportJob job = jobOpt.get();
        Path file = fileOpt.get();
        MediaType mediaType = switch (job.format()) {
            case "xlsx" -> MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            case "csv" -> MediaType.parseMediaType("text/csv;charset=UTF-8");
            default -> MediaType.APPLICATION_JSON;
        };
        StreamingResponseBody body = out -> Files.copy(file, out);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(job.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(body);
    }

    // ── Lot 6: Version families, Archive synthesis & archive.xlsx ────────────

    @GetMapping("/scans/{id}/version-families")
    @Operation(summary = "Familles d'anciennes versions paginées (GED en tête, puis établi/probable/inconnu)")
    public ResponseEntity<?> listVersionFamilies(
            @PathVariable String id,
            @RequestParam(required = false) String order,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            return ResponseEntity.ok(versionService.listFamilies(id, order, status, folderId, q, cursor, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @PatchMapping("/scans/{id}/version-families/{familyId}")
    @Operation(summary = "Décide sur une famille (CONFIRM, REJECT, SET_CURRENT, REORDER, REMOVE_MEMBER)")
    public ResponseEntity<?> patchVersionFamily(
            @PathVariable String id,
            @PathVariable long familyId,
            @RequestParam(defaultValue = "api") String actor,
            @RequestBody CleaningDtos.FamilyPatchRequest request) {
        try {
            return ResponseEntity.ok(versionService.patchFamily(id, familyId, request, actor));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/scans/{id}/version-families/confirm")
    @Operation(summary = "Confirme en lot uniquement les familles à l'ordre ESTABLISHED")
    public ResponseEntity<?> confirmEstablishedFamilies(@PathVariable String id) {
        try {
            return ResponseEntity.ok(versionService.confirmEstablishedBatch(id));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/archive")
    @Operation(summary = "Synthèse des documents à archiver (anciennes versions confirmées + ajouts manuels)")
    public ResponseEntity<?> listArchive(
            @PathVariable String id,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String origin,
            @RequestParam(required = false) Boolean ged,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "folder") String sort,
            @RequestParam(required = false) String dir,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            return ResponseEntity.ok(versionService.listArchive(id,
                    new CleaningVersionService.ArchiveFilter(folderId, origin, ged, q), sort, dir, cursor, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping("/scans/{id}/archive/bulk")
    @Operation(summary = "Ajoute ou retire plusieurs documents de la liste À archiver (sélection ou critères)")
    public ResponseEntity<?> bulkArchive(@PathVariable String id, @RequestBody CleaningDtos.ArchiveBulkRequest request) {
        try {
            return ResponseEntity.ok(versionService.bulkArchive(id, request));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping(value = "/archive-import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Relit un archive.xlsx complété ; avec apply=true, passe les documents archivés en ARCHIVED dans la GED")
    public ResponseEntity<?> importArchive(
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "false") boolean apply,
            @RequestParam(defaultValue = "api") String actor) {
        if (!properties.isEnabled()) {
            return ResponseEntity.status(409).body(Map.of("error", "Le module Désherber est désactivé."));
        }
        if (file.getSize() > CleaningArchiveImportService.MAX_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("error", "Fichier trop volumineux (20 Mo au plus)."));
        }
        try (var in = file.getInputStream()) {
            return ResponseEntity.ok(archiveImportService.importWorkbook(in, apply, actor));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Fichier Excel illisible."));
        }
    }

    @PutMapping("/scans/{id}/archive/{fileId}")
    @Operation(summary = "Ajoute manuellement un document à la liste À archiver (refuse les copies exactes en trop)")
    public ResponseEntity<?> addManualArchive(@PathVariable String id, @PathVariable long fileId) {
        try {
            return ResponseEntity.ok(versionService.addManualArchive(id, fileId));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (CleaningVersionService.ExactCopyArchiveConflictException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", e.getMessage());
            body.put("referenceFileId", e.getReferenceFileId());
            return ResponseEntity.status(409).body(body);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/scans/{id}/archive/{fileId}")
    @Operation(summary = "Retire un document de la liste À archiver sans défaire sa famille")
    public ResponseEntity<?> removeFromArchive(@PathVariable String id, @PathVariable long fileId) {
        try {
            return ResponseEntity.ok(versionService.removeFromArchive(id, fileId));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/archive.xlsx")
    @Operation(summary = "Télécharge documents-a-archiver-AAAA-MM-JJ.xlsx en flux (feuilles À archiver + À lire)")
    public ResponseEntity<StreamingResponseBody> downloadArchiveXlsx(
            @PathVariable String id,
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String origin,
            @RequestParam(required = false) Boolean ged,
            @RequestParam(required = false) String q) {
        try {
            exportService.requireExportableScan(id);
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).build();
        }
        String fileName = archiveExportService.buildArchiveFileName();
        var filter = new CleaningVersionService.ArchiveFilter(folderId, origin, ged, q);
        StreamingResponseBody body = out -> archiveExportService.writeArchiveXlsx(id, filter, out);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(fileName, StandardCharsets.UTF_8).build().toString())
                .body(body);
    }

    // ── P2 (§6): Human decisions, on-demand text compare & optional LLM assist ──

    @GetMapping("/decisions")
    @Operation(summary = "Liste paginée des décisions humaines conservées d'un scan à l'autre")
    public Map<String, Object> listDecisions(
            @RequestParam(required = false) String decision,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return decisionService.listDecisions(decision, q, page, size);
    }

    @PostMapping("/scans/{id}/decisions")
    @Operation(summary = "Enregistre une décision humaine persistante (KEEP, REMOVE_PLANNED, IGNORE_GROUP, VERSION_OF, NOT_A_VERSION)")
    public ResponseEntity<?> recordDecision(
            @PathVariable String id,
            @RequestParam(defaultValue = "api") String actor,
            @RequestBody CleaningDtos.DecisionRequest request) {
        try {
            return ResponseEntity.ok(decisionService.recordExplicitDecision(id, request, actor));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/decisions/{decisionId}")
    @Operation(summary = "Supprime une décision humaine enregistrée")
    public ResponseEntity<?> deleteDecision(@PathVariable long decisionId) {
        if (!decisionService.deleteDecision(decisionId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("id", decisionId, "deleted", true));
    }

    @GetMapping("/scans/{id}/compare")
    @Operation(summary = "Compare à la demande le texte de deux fichiers (non stocké)")
    public ResponseEntity<?> compareText(
            @PathVariable String id,
            @RequestParam long leftFileId,
            @RequestParam long rightFileId) {
        try {
            return ResponseEntity.ok(diffService.compareFiles(id, leftFileId, rightFileId));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/scans/{id}/llm-assist/queue")
    @Operation(summary = "Liste des cas ambigus éligibles à l'aide facultative du modèle (hors familles établies)")
    public ResponseEntity<?> llmAssistQueue(
            @PathVariable String id,
            @RequestParam(defaultValue = "50") int limit) {
        if (scanService.getScan(id).isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(llmAssistService.listAmbiguousQueue(id, limit));
    }

    @PostMapping("/scans/{id}/llm-assist/pair")
    @Operation(summary = "Demande une suggestion facultative du modèle sur une paire ambiguë (sans modifier les statuts)")
    public ResponseEntity<?> llmAssistPair(
            @PathVariable String id,
            @RequestBody CleaningDtos.LlmAssistRequest request) {
        try {
            return ResponseEntity.ok(llmAssistService.assistPair(id, request));
        } catch (CleaningLlmAssistService.LlmAssistDisabledException | CleaningLlmAssistService.LlmAssistUnavailableException e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    private Map<String, Object> toScanPayload(CleaningScanEntity s, boolean includeDetails) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("label", s.getLabel());
        m.put("status", s.getStatus().name());
        m.put("phase", s.getPhase() != null ? s.getPhase().name() : null);
        m.put("filesSeen", s.getFilesSeen());
        m.put("filesFailed", s.getFilesFailed());
        m.put("bytesSeen", s.getBytesSeen());
        m.put("phaseDone", s.getPhaseDone());
        m.put("phaseTotal", s.getPhaseTotal());
        m.put("algorithmVersion", s.getAlgorithmVersion());
        m.put("error", s.getError());
        m.put("createdAt", s.getCreatedAt() != null ? s.getCreatedAt().toString() : null);
        m.put("completedAt", s.getCompletedAt() != null ? s.getCompletedAt().toString() : null);
        CleaningDtos.ScanSummary summary = queryService.parseSummary(s);
        if (summary != null) {
            m.put("summary", summary);
        }
        if (includeDetails) {
            m.put("configJson", s.getConfigJson());
            m.put("folders", scanService.getScanFolders(s.getId()).stream().map(f -> {
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("id", f.getId());
                fm.put("sourceType", f.getSourceType().name());
                fm.put("label", f.getLabel());
                fm.put("position", f.getPosition());
                fm.put("preferredRank", f.getPreferredRank());
                fm.put("status", f.getStatus().name());
                fm.put("error", f.getError());
                fm.put("filesSeen", f.getFilesSeen());
                fm.put("bytesSeen", f.getBytesSeen());
                fm.put("serverPathsOnly", localSource.hasServerPathsOnly(f));
                return fm;
            }).toList());
        }
        return m;
    }
}
