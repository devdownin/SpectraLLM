package fr.spectra.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Lignage versionné d'un modèle GGUF produit par fine-tuning :
 * relie chaque version ({@code v1}, {@code v2}…) à son corpus, son jeu de données,
 * ses hyperparamètres, sa quantification, l'empreinte du fichier GGUF et ses scores d'évaluation.
 */
@Entity
@Table(name = "model_lineage", indexes = {
        @Index(name = "idx_model_lineage_name_ver", columnList = "model_name, version"),
        @Index(name = "idx_model_lineage_job", columnList = "job_id")
})
public class ModelLineageEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "model_name", nullable = false, length = 255)
    private String modelName;

    @Column(nullable = false)
    private int version;

    @Column(name = "job_id", length = 64)
    private String jobId;

    @Column(name = "base_model", length = 255)
    private String baseModel;

    @Column(name = "base_hf_repo", length = 255)
    private String baseHfRepo;

    @Column(name = "gguf_path", length = 1024)
    private String ggufPath;

    @Column(name = "gguf_sha256", length = 64)
    private String ggufSha256;

    @Column(name = "gguf_size_bytes")
    private Long ggufSizeBytes;

    @Column(length = 32)
    private String quantization;

    @Column(name = "dataset_path", length = 1024)
    private String datasetPath;

    @Column(name = "dataset_sha256", length = 64)
    private String datasetSha256;

    @Column(name = "dataset_size", nullable = false)
    private int datasetSize;

    @Column(name = "corpus_document_count", nullable = false)
    private int corpusDocumentCount;

    @Column(name = "corpus_documents_json", columnDefinition = "TEXT")
    private String corpusDocumentsJson;

    @Column(name = "hyperparameters_json", columnDefinition = "TEXT")
    private String hyperparametersJson;

    @Column(name = "training_loss")
    private Double trainingLoss;

    @Column(name = "eval_loss")
    private Double evalLoss;

    @Column(name = "evaluation_id", length = 64)
    private String evaluationId;

    @Column(name = "evaluation_score")
    private Double evaluationScore;

    @Column(name = "evaluation_scores_json", columnDefinition = "TEXT")
    private String evaluationScoresJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ModelLineageEntity() {}

    public ModelLineageEntity(String id, String modelName, int version, String jobId,
                              String baseModel, String baseHfRepo, String ggufPath,
                              String ggufSha256, Long ggufSizeBytes, String quantization,
                              String datasetPath, String datasetSha256, int datasetSize,
                              int corpusDocumentCount, String corpusDocumentsJson,
                              String hyperparametersJson, Double trainingLoss, Double evalLoss,
                              Instant createdAt) {
        this.id = id;
        this.modelName = modelName;
        this.version = version;
        this.jobId = jobId;
        this.baseModel = baseModel;
        this.baseHfRepo = baseHfRepo;
        this.ggufPath = ggufPath;
        this.ggufSha256 = ggufSha256;
        this.ggufSizeBytes = ggufSizeBytes;
        this.quantization = quantization;
        this.datasetPath = datasetPath;
        this.datasetSha256 = datasetSha256;
        this.datasetSize = datasetSize;
        this.corpusDocumentCount = corpusDocumentCount;
        this.corpusDocumentsJson = corpusDocumentsJson;
        this.hyperparametersJson = hyperparametersJson;
        this.trainingLoss = trainingLoss;
        this.evalLoss = evalLoss;
        this.createdAt = createdAt != null ? createdAt : Instant.now();
    }

    public String getId() { return id; }
    public String getModelName() { return modelName; }
    public int getVersion() { return version; }
    public String getJobId() { return jobId; }
    public String getBaseModel() { return baseModel; }
    public String getBaseHfRepo() { return baseHfRepo; }
    public String getGgufPath() { return ggufPath; }
    public String getGgufSha256() { return ggufSha256; }
    public Long getGgufSizeBytes() { return ggufSizeBytes; }
    public String getQuantization() { return quantization; }
    public String getDatasetPath() { return datasetPath; }
    public String getDatasetSha256() { return datasetSha256; }
    public int getDatasetSize() { return datasetSize; }
    public int getCorpusDocumentCount() { return corpusDocumentCount; }
    public String getCorpusDocumentsJson() { return corpusDocumentsJson; }
    public String getHyperparametersJson() { return hyperparametersJson; }
    public Double getTrainingLoss() { return trainingLoss; }
    public Double getEvalLoss() { return evalLoss; }
    public String getEvaluationId() { return evaluationId; }
    public void setEvaluationId(String evaluationId) { this.evaluationId = evaluationId; }
    public Double getEvaluationScore() { return evaluationScore; }
    public void setEvaluationScore(Double evaluationScore) { this.evaluationScore = evaluationScore; }
    public String getEvaluationScoresJson() { return evaluationScoresJson; }
    public void setEvaluationScoresJson(String evaluationScoresJson) { this.evaluationScoresJson = evaluationScoresJson; }
    public Instant getCreatedAt() { return createdAt; }
}
