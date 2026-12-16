package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.dto.IngestionTask;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.persistence.IngestionTaskRepository;
import fr.spectra.persistence.StreamSourceRepository;
import fr.spectra.service.extraction.DocumentExtractorFactory;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class IngestionServiceArchivedReimportTest {

    private static String sha256(String content) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static IngestionService newService(IngestedFileRepository fileRepo, IngestionTaskExecutor executor) {
        IngestionTaskRepository taskRepo = mock(IngestionTaskRepository.class);
        when(taskRepo.findAll()).thenReturn(List.of());
        SpectraProperties props = new SpectraProperties(null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null);
        return new IngestionService(
                mock(DocumentExtractorFactory.class),
                mock(TextCleanerService.class),
                mock(ChunkingService.class),
                mock(EmbeddingService.class),
                mock(ChromaDbClient.class),
                mock(FtsService.class),
                executor,
                fileRepo,
                mock(GedService.class),
                mock(StreamSourceRepository.class),
                taskRepo,
                props,
                0, 4, 0);
    }

    @Test
    void mixedBatch_distinguishesActiveDuplicatesArchivedDuplicatesAndNewFiles() throws Exception {
        IngestedFileRepository fileRepo = mock(IngestedFileRepository.class);
        IngestionTaskExecutor executor = mock(IngestionTaskExecutor.class);
        IngestionService service = newService(fileRepo, executor);

        String activeContent = "contenu actif deja present";
        String archivedContent = "contenu archive a reactiver";
        String newContent = "nouveau document jamais ingere";

        String activeHash = sha256(activeContent);
        String archivedHash = sha256(archivedContent);

        IngestedFileEntity activeEntity = new IngestedFileEntity(
                activeHash, "active.txt", "TXT", Instant.now(), 3, "spectra_documents", 0.8);
        activeEntity.setLifecycle(IngestedFileEntity.Lifecycle.INGESTED);

        IngestedFileEntity archivedEntity = new IngestedFileEntity(
                archivedHash, "archived.txt", "TXT", Instant.now(), 3, "spectra_documents", 0.8);
        archivedEntity.setLifecycle(IngestedFileEntity.Lifecycle.ARCHIVED);

        when(fileRepo.findAllById(any())).thenReturn(List.of(activeEntity, archivedEntity));

        String taskId = service.submit(List.of(
                new MockMultipartFile("files", "active.txt", "text/plain", activeContent.getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("files", "archived.txt", "text/plain", archivedContent.getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("files", "new.txt", "text/plain", newContent.getBytes(StandardCharsets.UTF_8))
        ), false);

        IngestionTask task = service.getTask(taskId);
        assertThat(task).isNotNull();
        assertThat(task.skippedAlreadyPresent()).containsExactly("active.txt");
        assertThat(task.skippedArchived()).containsExactly(new IngestionTask.ArchivedDuplicate("archived.txt", archivedHash));
        verify(executor).execute(eq(taskId), eq(List.of("new.txt")), anyList(), anyMap(), anyString(), anyMap(), any(), any());
    }

    @Test
    void reimportingOnlyArchivedFile_completesImmediatelyWithArchivedDuplicateInfo() throws Exception {
        IngestedFileRepository fileRepo = mock(IngestedFileRepository.class);
        IngestionTaskExecutor executor = mock(IngestionTaskExecutor.class);
        IngestionService service = newService(fileRepo, executor);

        String archivedContent = "document deja archive";
        String archivedHash = sha256(archivedContent);
        IngestedFileEntity archivedEntity = new IngestedFileEntity(
                archivedHash, "old.pdf", "PDF", Instant.now(), 4, "spectra_documents", 0.9);
        archivedEntity.setLifecycle(IngestedFileEntity.Lifecycle.ARCHIVED);
        when(fileRepo.findAllById(any())).thenReturn(List.of(archivedEntity));

        String taskId = service.submit(List.of(
                new MockMultipartFile("files", "old.pdf", "application/pdf", archivedContent.getBytes(StandardCharsets.UTF_8))
        ), false);

        IngestionTask task = service.getTask(taskId);
        assertThat(task).isNotNull();
        assertThat(task.status()).isEqualTo(IngestionTask.Status.COMPLETED);
        assertThat(task.skippedAlreadyPresent()).isEmpty();
        assertThat(task.skippedArchived()).containsExactly(new IngestionTask.ArchivedDuplicate("old.pdf", archivedHash));
        verify(executor, never()).execute(any(), any(), any(), any(), any(), any(), any());
    }
}
