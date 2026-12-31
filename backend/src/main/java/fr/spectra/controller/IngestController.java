package fr.spectra.controller;

import fr.spectra.dto.IngestionTask;
import fr.spectra.dto.UrlIngestionRequest;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.service.IngestionService;
import fr.spectra.service.UrlIngestionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.data.domain.Page;
import org.springframework.validation.annotation.Validated;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@Validated
@RestController
@RequestMapping(value = "/api/ingest", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Ingestion", description = "Upload et traitement de documents")
public class IngestController {

    private final IngestionService ingestionService;
    private final UrlIngestionService urlIngestionService;

    public IngestController(IngestionService ingestionService, UrlIngestionService urlIngestionService) {
        this.ingestionService = ingestionService;
        this.urlIngestionService = urlIngestionService;
    }

    @GetMapping
    @Operation(summary = "Lister toutes les tâches d'ingestion actives en mémoire")
    public List<IngestionTask> getAllTasks() {
        return ingestionService.getAllTasks();
    }

    @GetMapping("/files")
    @Operation(summary = "Historique paginé des fichiers ingérés (page, size, q)")
    public Page<IngestedFileEntity> getHistory(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int size,
            @RequestParam(required = false) String q) {
        return ingestionService.getHistory(page, size, q);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload et ingestion de documents (PDF, DOCX, JSON, XML, ZIP)")
    public Map<String, String> ingest(@RequestParam("files") List<MultipartFile> files,
                                     @RequestParam(defaultValue = "false") boolean force,
                                     @RequestParam(required = false) String collection) {
        if (files.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Aucun fichier fourni");
        }

        // Collection cible optionnelle : vide ou absente, l'ingestion vise la collection par défaut
        // (rétro-compatible). Nommée, elle permet à un client d'aligner ce qu'il écrit sur ce qu'il
        // interroge — c'est ce dont la boucle d'audit d'Argos Explorer a besoin.
        String taskId = ingestionService.submit(files, force, collection);
        return Map.of("taskId", taskId, "status", "PENDING");
    }

    @PostMapping("/url")
    @Operation(summary = "Ingestion asynchrone d'une liste d'URLs (HTML, PDF, TXT)")
    public Map<String, String> ingestUrls(@Valid @RequestBody UrlIngestionRequest request) {
        if (request.urls() == null || request.urls().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Aucune URL fournie");
        }
        IngestionTask task = urlIngestionService.submit(request.urls());
        return Map.of("taskId", task.taskId(), "status", task.status().name());
    }

    @GetMapping("/{taskId}")
    @Operation(summary = "Suivi de l'avancement d'une ingestion")
    public IngestionTask getTaskStatus(@PathVariable String taskId) {
        IngestionTask task = ingestionService.getTask(taskId);
        if (task == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Tâche inconnue: " + taskId);
        }
        return task;
    }

    @DeleteMapping("/{taskId}")
    @Operation(summary = "Annuler une ingestion en cours ou en attente")
    public Map<String, String> cancelTask(@PathVariable String taskId) {
        boolean cancelled = ingestionService.cancelTask(taskId);
        if (!cancelled) {
            IngestionTask task = ingestionService.getTask(taskId);
            if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Tâche inconnue: " + taskId);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Impossible d'annuler une tâche déjà terminée (status=" + task.status() + ")");
        }
        return Map.of("taskId", taskId, "status", "CANCELLED");
    }
}

