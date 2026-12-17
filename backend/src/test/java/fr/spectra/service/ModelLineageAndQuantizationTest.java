package fr.spectra.service;

import fr.spectra.controller.FineTuningController;
import fr.spectra.dto.FineTuningJob;
import fr.spectra.dto.FineTuningRequest;
import fr.spectra.dto.GgufQuantization;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.ModelLineageRepository;
import fr.spectra.service.training.ExportSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class ModelLineageAndQuantizationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:model_lineage_v4_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
    }

    @Autowired private ModelLineageService lineageService;
    @Autowired private ModelLineageRepository lineageRepo;
    @Autowired private FineTuningController fineTuningController;

    @BeforeEach
    void clean() {
        lineageRepo.deleteAll();
    }

    @Test
    void quantizationEnum_normalizesAliases_rejectsUnknown_andExposesComparisonCatalog() {
        assertThat(GgufQuantization.fromStringOrDefault(null)).isEqualTo(GgufQuantization.Q8_0);
        assertThat(GgufQuantization.fromStringOrDefault("")).isEqualTo(GgufQuantization.Q8_0);
        assertThat(GgufQuantization.fromStringOrDefault("q4")).isEqualTo(GgufQuantization.Q4_K_M);
        assertThat(GgufQuantization.fromStringOrDefault("Q4_K_M")).isEqualTo(GgufQuantization.Q4_K_M);
        assertThat(GgufQuantization.fromStringOrDefault("q5")).isEqualTo(GgufQuantization.Q5_K_M);
        assertThat(GgufQuantization.fromStringOrDefault("q8_0")).isEqualTo(GgufQuantization.Q8_0);

        assertThatThrownBy(() -> GgufQuantization.fromStringOrDefault("Q2_XXS"))
                .isInstanceOf(IllegalArgumentException.class);

        List<GgufQuantization.QuantizationOption> catalog = fineTuningController.listQuantizations();
        assertThat(catalog).hasSize(3);
        assertThat(catalog).extracting(GgufQuantization.QuantizationOption::id)
                .containsExactly("Q4_K_M", "Q5_K_M", "Q8_0");
        assertThat(catalog.get(0).estimatedSizeGb7B()).isLessThan(catalog.get(1).estimatedSizeGb7B());
        assertThat(catalog.get(1).estimatedSizeGb7B()).isLessThan(catalog.get(2).estimatedSizeGb7B());

        // ExportSpec & FineTuningRequest compatibility constructors default to Q8_0
        FineTuningRequest reqDefault = new FineTuningRequest(
                "m1", "phi3", 32, null, 3, 2e-4, 0.8, false, false, false, true, 0.1, false);
        assertThat(reqDefault.ggufQuantization()).isEqualTo("Q8_0");

        ExportSpec spec = new ExportSpec("j1", tempDir.resolve("a"), tempDir.resolve("o"), "m1", "org/base", "q4");
        assertThat(spec.quantization()).isEqualTo("Q4_K_M");
    }

    @Test
    void lineageService_versionsModels_writesSidecar_attachesEvaluation_andExposesEndpoints() throws Exception {
        Path gguf1 = tempDir.resolve("spectra-legal-v1.gguf");
        Path gguf2 = tempDir.resolve("spectra-legal-v2.gguf");
        Path dataset = tempDir.resolve("dataset.jsonl");
        Files.writeString(gguf1, "fake-gguf-v1-bytes");
        Files.writeString(gguf2, "fake-gguf-v2-bytes-longer");
        Files.writeString(dataset, "{\"prompt\":\"q\",\"completion\":\"a\"}\n");

        FineTuningRequest req1 = new FineTuningRequest(
                "spectra-legal", "qwen2.5-7b", 64, 128, 3, 2e-4, 0.8, false, false, false, true, 0.1, false, "Q4_K_M");
        FineTuningJob job1 = FineTuningJob.pending("job-1", req1).withDatasetSize(42);

        IngestedFileEntity docA = new IngestedFileEntity("sha-doc-a", "code-travail.pdf", "spectra_documents", java.time.Instant.now(), 10);
        IngestedFileEntity docB = new IngestedFileEntity("sha-doc-b", "reglement.docx", "spectra_documents", java.time.Instant.now(), 5);

        var v1 = lineageService.recordExportedModel(
                job1, "Qwen/Qwen2.5-7B-Instruct", gguf1, "Q4_K_M", dataset, List.of(docA, docB));

        assertThat(v1.version()).isEqualTo(1);
        assertThat(v1.quantization()).isEqualTo("Q4_K_M");
        assertThat(v1.ggufSha256()).isNotBlank().hasSize(64);
        assertThat(v1.ggufSizeBytes()).isEqualTo(Files.size(gguf1));
        assertThat(v1.datasetSha256()).isNotBlank().hasSize(64);
        assertThat(v1.datasetSize()).isEqualTo(42);
        assertThat(v1.corpusDocumentCount()).isEqualTo(2);
        assertThat(v1.corpusDocuments()).hasSize(2);
        assertThat(Files.exists(tempDir.resolve("spectra-legal-v1.gguf.lineage.json"))).isTrue();

        // Second export for same modelName increments version -> v2
        FineTuningRequest req2 = new FineTuningRequest(
                "spectra-legal", "qwen2.5-7b", 64, 128, 4, 1e-4, 0.85, false, false, false, true, 0.1, true, "Q5_K_M");
        FineTuningJob job2 = FineTuningJob.pending("job-2", req2).withDatasetSize(80);
        var v2 = lineageService.recordExportedModel(
                job2, "Qwen/Qwen2.5-7B-Instruct", gguf2, "Q5_K_M", dataset, List.of(docA, docB));
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.quantization()).isEqualTo("Q5_K_M");

        // Attach evaluation score to job-2
        var updated = lineageService.attachEvaluationResult(
                "job-2", "spectra-legal", "eval-99", 4.65, Map.of("factual", 4.8, "grounded", 4.5));
        assertThat(updated).isPresent();
        assertThat(updated.get().evaluationId()).isEqualTo("eval-99");
        assertThat(updated.get().evaluationScore()).isEqualTo(4.65);
        assertThat(updated.get().evaluationScoresByCategory()).containsEntry("factual", 4.8);

        // Verify controller endpoints
        var byModel = fineTuningController.getModelLineage("spectra-legal");
        assertThat(byModel).hasSize(2);
        assertThat(byModel.get(0).version()).isEqualTo(2);
        assertThat(byModel.get(0).evaluationScore()).isEqualTo(4.65);
        assertThat(byModel.get(1).version()).isEqualTo(1);

        var all = fineTuningController.listLineage(null);
        assertThat(all).hasSize(2);
    }
}
