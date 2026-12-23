package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.dto.FineTuningJob;
import fr.spectra.dto.FineTuningRequest;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.ModelLineageEntity;
import fr.spectra.persistence.ModelLineageRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelLineageDatasetBindingTest {

    @Test
    void recordExportedModelBindsCorpusToActualDatasetSources(@TempDir Path tempDir) throws Exception {
        ModelLineageRepository repo = mock(ModelLineageRepository.class);
        when(repo.findTopByModelNameOrderByVersionDesc("spectra-v1")).thenReturn(Optional.empty());
        when(repo.save(any(ModelLineageEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        Path dataset = tempDir.resolve("dataset.jsonl");
        Files.writeString(dataset, """
                {"conversations":[],"metadata":{"source":"proc-a.pdf","category":"qa","type":"sft","confidence":0.9}}
                {"conversations":[],"metadata":{"source":"external-notes.md","category":"qa","type":"sft","confidence":0.9}}
                """);
        Path gguf = tempDir.resolve("model.gguf");
        Files.writeString(gguf, "fake-gguf");

        IngestedFileEntity used = new IngestedFileEntity("sha-a", "proc-a.pdf", "pdf", Instant.now(), 5, "docs", null);
        IngestedFileEntity unused = new IngestedFileEntity("sha-b", "unrelated.pdf", "pdf", Instant.now(), 3, "docs", null);

        FineTuningJob job = FineTuningJob.pending("job-1", new FineTuningRequest(
                "spectra-v1", "phi3", 8, 16, 1, 2e-4, 0.7, false, false, false, true, 0.1, false, "Q8_0"));

        ModelLineageService service = new ModelLineageService(repo);
        ModelLineageService.ModelLineageDto dto = service.recordExportedModel(
                job, "microsoft/Phi-3-mini-4k-instruct", gguf, "Q8_0", dataset, List.of(used, unused));

        assertThat(dto.corpusDocumentCount()).isEqualTo(2);
        assertThat(dto.corpusDocuments())
                .extracting(ModelLineageService.CorpusDocRef::fileName)
                .containsExactly("proc-a.pdf", "external-notes.md");
        assertThat(dto.corpusDocuments().getFirst().sha256()).isEqualTo("sha-a");
        assertThat(dto.corpusDocuments().get(1).sha256()).isNull();
    }

    @Test
    void extractDatasetSourcesSkipsUnusableLinesAndKeepsEachSourceOnce(@TempDir Path tempDir) throws Exception {
        Path dataset = tempDir.resolve("dataset.jsonl");
        Files.writeString(dataset, """
                {"metadata":{"source":" a.pdf "}}

                pas du json
                {"metadata":{"source":"inconnu"}}
                {"metadata":{"source":""}}
                {"metadata":{"source":42}}
                {"metadata":{"source":"b.pdf"}}
                {"metadata":{"source":"a.pdf"}}
                """);

        assertThat(ModelLineageService.extractDatasetSources(dataset, new ObjectMapper()))
                .containsExactly("a.pdf", "b.pdf");
        assertThat(ModelLineageService.extractDatasetSources(null, new ObjectMapper())).isEmpty();
        assertThat(ModelLineageService.extractDatasetSources(tempDir, new ObjectMapper())).isEmpty();
    }
}
