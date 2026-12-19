package fr.spectra.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import fr.spectra.dto.FineTuningJob;
import fr.spectra.dto.GgufQuantization;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.ModelLineageEntity;
import fr.spectra.persistence.ModelLineageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Service de lignage versionné des modèles GGUF produits par fine-tuning :
 * enregistre corpus, dataset, hyperparamètres, quantification, empreinte GGUF et scores d'évaluation,
 * en base SQL et sous forme de manifeste compagnon {@code <model>.gguf.lineage.json}.
 */
@Service
public class ModelLineageService {

    private static final Logger log = LoggerFactory.getLogger(ModelLineageService.class);
    private static final int MAX_CORPUS_REFS = 200;
    private static final int HASH_BUFFER = 64 * 1024;

    public record CorpusDocRef(String sha256, String fileName, Integer version) {}

    public record ModelLineageDto(
            String id,
            String modelName,
            int version,
            String jobId,
            String baseModel,
            String baseHfRepo,
            String ggufPath,
            String ggufSha256,
            Long ggufSizeBytes,
            String quantization,
            String datasetSha256,
            int datasetSize,
            int corpusDocumentCount,
            List<CorpusDocRef> corpusDocuments,
            Map<String, Object> hyperparameters,
            Double trainingLoss,
            Double evalLoss,
            String evaluationId,
            Double evaluationScore,
            Map<String, Double> evaluationScoresByCategory,
            Instant createdAt
    ) {}

    private final ModelLineageRepository repository;
    private final ObjectMapper mapper;

    public ModelLineageService(ModelLineageRepository repository) {
        this.repository = repository;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public synchronized ModelLineageDto recordExportedModel(
            FineTuningJob job,
            String baseHfRepo,
            Path ggufPath,
            String quantization,
            Path datasetPath,
            List<IngestedFileEntity> corpusDocs) {
        String modelName = job.modelName();
        int nextVersion = repository.findTopByModelNameOrderByVersionDesc(modelName)
                .map(e -> e.getVersion() + 1)
                .orElse(1);

        String normQuant = GgufQuantization.fromStringOrDefault(quantization).name();
        String ggufAbs = ggufPath != null ? ggufPath.toAbsolutePath().normalize().toString() : null;
        String ggufSha = sha256IfExists(ggufPath);
        Long ggufSize = sizeIfExists(ggufPath);

        String dsAbs = datasetPath != null ? datasetPath.toAbsolutePath().normalize().toString() : null;
        String dsSha = sha256IfExists(datasetPath);

        List<IngestedFileEntity> safeDocs = corpusDocs != null ? corpusDocs : List.of();
        java.util.Set<String> datasetSources = extractDatasetSources(datasetPath, mapper);
        List<CorpusDocRef> allRefs;
        if (!datasetSources.isEmpty()) {
            // Rattache le lignage aux documents effectivement présents dans le dataset d'entraînement.
            Map<String, IngestedFileEntity> byFileName = new java.util.LinkedHashMap<>();
            for (IngestedFileEntity d : safeDocs) {
                if (d.getFileName() != null) byFileName.putIfAbsent(d.getFileName(), d);
            }
            allRefs = datasetSources.stream()
                    .map(src -> {
                        IngestedFileEntity match = byFileName.get(src);
                        return match != null
                                ? new CorpusDocRef(match.getSha256(), match.getFileName(), match.getVersion())
                                : new CorpusDocRef(null, src, null);
                    })
                    .toList();
        } else {
            allRefs = safeDocs.stream()
                    .map(d -> new CorpusDocRef(d.getSha256(), d.getFileName(), d.getVersion()))
                    .toList();
        }
        List<CorpusDocRef> refs = allRefs.stream().limit(MAX_CORPUS_REFS).toList();

        String corpusJson = toJsonQuiet(refs, "[]");
        String hyperJson = toJsonQuiet(job.parameters(), "{}");

        ModelLineageEntity entity = new ModelLineageEntity(
                UUID.randomUUID().toString(),
                modelName,
                nextVersion,
                job.jobId(),
                job.baseModel(),
                baseHfRepo,
                ggufAbs,
                ggufSha,
                ggufSize,
                normQuant,
                dsAbs,
                dsSha,
                job.datasetSize(),
                allRefs.size(),
                corpusJson,
                hyperJson,
                job.loss(),
                job.evalLoss(),
                Instant.now());

        ModelLineageEntity saved = repository.save(entity);
        ModelLineageDto dto = toDto(saved);
        writeSidecarQuiet(ggufPath, dto);
        log.info("Lignage enregistré : {} v{} (quant={}, corpus={} doc(s), dataset={} paires)",
                modelName, nextVersion, normQuant, allRefs.size(), job.datasetSize());
        return dto;
    }

    /**
     * Extrait les noms de documents sources distincts ({@code metadata.source}) d'un dataset JSONL.
     */
    static java.util.Set<String> extractDatasetSources(Path datasetPath, ObjectMapper mapper) {
        if (datasetPath == null || !Files.isRegularFile(datasetPath)) {
            return java.util.Set.of();
        }
        java.util.Set<String> sources = new java.util.LinkedHashSet<>();
        try (var lines = Files.lines(datasetPath)) {
            lines.forEach(line -> {
                if (line == null || line.isBlank()) return;
                try {
                    var node = mapper.readTree(line);
                    var srcNode = node.path("metadata").path("source");
                    if (srcNode.isTextual()) {
                        String src = srcNode.asText().trim();
                        if (!src.isEmpty() && !"inconnu".equalsIgnoreCase(src)) {
                            sources.add(src);
                        }
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception e) {
            log.warn("Impossible d'extraire les sources du dataset {}: {}", datasetPath, e.getMessage());
        }
        return sources;
    }

    public synchronized Optional<ModelLineageDto> attachEvaluationResult(
            String jobId,
            String modelName,
            String evaluationId,
            double averageScore,
            Map<String, Double> scoresByCategory) {
        Optional<ModelLineageEntity> target = Optional.empty();
        if (jobId != null && !jobId.isBlank()) {
            target = repository.findByJobId(jobId);
        }
        if (target.isEmpty() && modelName != null && !modelName.isBlank()) {
            target = repository.findTopByModelNameOrderByVersionDesc(modelName);
        }
        if (target.isEmpty()) {
            return Optional.empty();
        }
        ModelLineageEntity entity = target.get();
        entity.setEvaluationId(evaluationId);
        entity.setEvaluationScore(averageScore);
        entity.setEvaluationScoresJson(toJsonQuiet(scoresByCategory != null ? scoresByCategory : Map.of(), "{}"));
        ModelLineageEntity saved = repository.save(entity);
        ModelLineageDto dto = toDto(saved);
        if (saved.getGgufPath() != null && !saved.getGgufPath().isBlank()) {
            writeSidecarQuiet(Path.of(saved.getGgufPath()), dto);
        }
        log.info("Score d'évaluation {} ({}) rattaché au lignage {} v{}",
                evaluationId, averageScore, saved.getModelName(), saved.getVersion());
        return Optional.of(dto);
    }

    public List<ModelLineageDto> listAll(String modelName) {
        List<ModelLineageEntity> rows = (modelName != null && !modelName.isBlank())
                ? repository.findByModelNameOrderByVersionDesc(modelName.trim())
                : repository.findAllByOrderByCreatedAtDesc();
        return rows.stream().map(this::toDto).toList();
    }

    public List<ModelLineageDto> getByModelName(String modelName) {
        return repository.findByModelNameOrderByVersionDesc(modelName).stream().map(this::toDto).toList();
    }

    public Optional<ModelLineageDto> getByJobId(String jobId) {
        return repository.findByJobId(jobId).map(this::toDto);
    }

    private ModelLineageDto toDto(ModelLineageEntity e) {
        List<CorpusDocRef> corpus = parseJsonQuiet(
                e.getCorpusDocumentsJson(), new TypeReference<>() {}, List.of());
        Map<String, Object> hyper = parseJsonQuiet(
                e.getHyperparametersJson(), new TypeReference<>() {}, Map.of());
        Map<String, Double> evalScores = parseJsonQuiet(
                e.getEvaluationScoresJson(), new TypeReference<>() {}, Map.of());
        return new ModelLineageDto(
                e.getId(), e.getModelName(), e.getVersion(), e.getJobId(),
                e.getBaseModel(), e.getBaseHfRepo(), e.getGgufPath(),
                e.getGgufSha256(), e.getGgufSizeBytes(), e.getQuantization(),
                e.getDatasetSha256(), e.getDatasetSize(), e.getCorpusDocumentCount(),
                corpus, hyper, e.getTrainingLoss(), e.getEvalLoss(),
                e.getEvaluationId(), e.getEvaluationScore(), evalScores, e.getCreatedAt());
    }

    private String toJsonQuiet(Object value, String fallback) {
        if (value == null) return fallback;
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private <T> T parseJsonQuiet(String json, TypeReference<T> type, T fallback) {
        if (json == null || json.isBlank()) return fallback;
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void writeSidecarQuiet(Path ggufPath, ModelLineageDto dto) {
        if (ggufPath == null || ggufPath.getParent() == null || !Files.isDirectory(ggufPath.getParent())) {
            return;
        }
        try {
            Path sidecar = ggufPath.resolveSibling(ggufPath.getFileName().toString() + ".lineage.json");
            mapper.writerWithDefaultPrettyPrinter().writeValue(sidecar.toFile(), dto);
        } catch (Exception e) {
            log.debug("Impossible d'écrire le manifeste compagnon de lignage : {}", e.getMessage());
        }
    }

    private static String sha256IfExists(Path path) {
        if (path == null || !Files.isRegularFile(path)) return null;
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[HASH_BUFFER];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return null;
        }
    }

    private static Long sizeIfExists(Path path) {
        if (path == null || !Files.isRegularFile(path)) return null;
        try {
            return Files.size(path);
        } catch (Exception e) {
            return null;
        }
    }
}
