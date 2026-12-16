package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.model.TextChunk;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.persistence.StreamSourceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * L1-4 — Vérifie que les documents ARCHIVED sont exclus de BM25, de getAllDocuments
 * (long contexte / datasets) et de BenchmarkDraftService, tout en étant préservés lors
 * d'une reconstruction BM25 (getDocumentsPaged non filtré) et immédiatement visibles
 * après désarchivage sans réingestion.
 */
class ArchivedVisibilityIntegrationTest {

    @Test
    void ftsSearchExcludesArchived_rebuildPreservesArchived_unarchiveRestoresVisibility() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        SpectraProperties props = new SpectraProperties(null, new SpectraProperties.ChromaDbProperties("http://localhost:8000", "col1"),
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        FtsService fts = new FtsService(chroma, props);

        StreamSourceRepository streamRepo = mock(StreamSourceRepository.class);
        IngestedFileRepository fileRepo = mock(IngestedFileRepository.class);
        AtomicBoolean archived = new AtomicBoolean(true);
        when(fileRepo.findSha256ByLifecycleAndCollectionName(IngestedFileEntity.Lifecycle.ARCHIVED, "col1"))
                .thenAnswer(inv -> archived.get() ? Set.of("sha-arch") : Set.of());
        StreamVersionVisibility visibility = new StreamVersionVisibility(streamRepo, fileRepo);
        fts.setStreamVersionVisibility(visibility);

        // Simulate Chroma getDocumentsPaged returning BOTH archived and active chunks (unfiltered for maintenance!)
        when(chroma.getOrCreateCollection("col1")).thenReturn("col1-id");
        when(chroma.getDocumentsPaged(eq("col1-id"), anyInt(), eq(0))).thenReturn(Map.of(
                "ids", List.of("id-arch", "id-active"),
                "documents", List.of("procedure securite nucleaire alpha", "procedure securite nucleaire beta"),
                "metadatas", List.of(
                        Map.of("sha256", "sha-arch", "sourceFile", "arch.pdf"),
                        Map.of("sha256", "sha-active", "sourceFile", "active.pdf"))
        ));

        // Rebuild FTS while sha-arch is ARCHIVED
        fts.rebuildCollection("col1");
        assertThat(fts.indexedCount("col1")).isEqualTo(2);

        // While ARCHIVED: BM25 search only returns active doc
        var resultsWhileArchived = fts.search("procedure securite nucleaire", "col1", 5);
        assertThat(resultsWhileArchived).extracting(BM25Index.ScoredDoc::id).containsExactly("id-active");

        // Unarchive (ARCHIVED -> INGESTED) without re-ingestion: immediately visible again!
        archived.set(false);
        var resultsAfterUnarchive = fts.search("procedure securite nucleaire", "col1", 5);
        assertThat(resultsAfterUnarchive).extracting(BM25Index.ScoredDoc::id)
                .containsExactlyInAnyOrder("id-active", "id-arch");
    }

    @Test
    void benchmarkDraftServiceExcludesArchivedDocuments(@TempDir Path tempDir) throws Exception {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        LlmChatClient llm = mock(LlmChatClient.class);
        IngestedFileRepository fileRepo = mock(IngestedFileRepository.class);
        StreamSourceRepository streamRepo = mock(StreamSourceRepository.class);
        SpectraProperties props = new SpectraProperties(null, new SpectraProperties.ChromaDbProperties("http://localhost:8000", "col1"),
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);

        when(chroma.getOrCreateCollection("col1")).thenReturn("col1-id");
        String longTextArchived = "Texte archive suffisamment long pour depasser le seuil de deux cents caracteres. ".repeat(5);
        String longTextActive = "Texte actif suffisamment long pour depasser le seuil de deux cents caracteres. ".repeat(5);
        when(chroma.getDocumentsPaged(eq("col1-id"), anyInt(), eq(0))).thenReturn(Map.of(
                "ids", List.of("c1", "c2"),
                "documents", List.of(longTextArchived, longTextActive),
                "metadatas", List.of(
                        Map.of("sha256", "sha-arch", "sourceFile", "archived.pdf"),
                        Map.of("sha256", "sha-active", "sourceFile", "active.pdf"))
        ));
        when(fileRepo.findAllByOrderByIngestedAtDesc()).thenReturn(List.of());
        when(fileRepo.findSha256ByLifecycleAndCollectionName(IngestedFileEntity.Lifecycle.ARCHIVED, "col1"))
                .thenReturn(Set.of("sha-arch"));
        when(llm.chatJson(anyString(), anyString(), any(float.class), any(float.class)))
                .thenReturn("{\"question\":\"Question test ?\",\"reference\":\"Reponse test.\"}");

        BenchmarkDraftService draftService = new BenchmarkDraftService(chroma, llm, fileRepo, props, tempDir.toString());
        draftService.setStreamVersionVisibility(new StreamVersionVisibility(streamRepo, fileRepo));

        var result = draftService.draft("col1", 5);

        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).expectedSources()).containsExactly("active.pdf");
    }
}
