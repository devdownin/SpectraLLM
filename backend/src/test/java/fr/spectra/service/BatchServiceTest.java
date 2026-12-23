package fr.spectra.service;

import fr.spectra.service.dataset.DatasetGeneratorService;
import fr.spectra.util.TaskMdc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Les journaux d'un batch portent son identifiant, et le fil d'exécution est rendu propre. */
class BatchServiceTest {

    @Test
    void runsUnderABatchIdentifierAndCleansItUp(@TempDir Path source) throws Exception {
        Files.writeString(source.resolve("doc.txt"), "contenu");
        IngestionService ingestion = mock(IngestionService.class);
        DatasetGeneratorService dataset = mock(DatasetGeneratorService.class);
        String[] seen = new String[2];
        when(ingestion.ingestLocalFiles(anyList())).thenAnswer(inv -> {
            seen[0] = MDC.get(TaskMdc.KEY_TASK_KIND);
            seen[1] = MDC.get(TaskMdc.KEY_TASK_ID);
            return 0;
        });
        BatchService batch = new BatchService(ingestion, dataset, mock(FineTuningService.class));
        ReflectionTestUtils.setField(batch, "sourceDir", source.toString());

        batch.runBatchProcess();

        assertThat(seen[0]).isEqualTo("batch");
        assertThat(seen[1]).isNotBlank();
        assertThat(MDC.get(TaskMdc.KEY_TASK_KIND)).isNull();
        assertThat(MDC.get(TaskMdc.KEY_TASK_ID)).isNull();
        verifyNoInteractions(dataset);   // aucun chunk : le batch s'arrête là
    }
}
