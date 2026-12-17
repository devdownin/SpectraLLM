package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.config.SpectraProperties;
import fr.spectra.dto.QueryRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagQueryCacheTest {

    @Test
    void embeddingCache_hitMiss_modelIsolation_ttlExpiry_andLruEviction() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RagQueryCache cache = new RagQueryCache(true, 2, 10, 10, 10, clock::get, meters);

        assertThat(cache.getEmbedding("nomic", "hello")).isEmpty();
        cache.putEmbedding("nomic", "hello", List.of(0.1f, 0.2f));
        assertThat(cache.getEmbedding("nomic", "hello")).contains(List.of(0.1f, 0.2f));
        // Different model does not hit
        assertThat(cache.getEmbedding("qwen3-embed", "hello")).isEmpty();

        // LRU eviction (max 2 entries): add two more -> "hello" (oldest unused) evicted
        cache.putEmbedding("nomic", "q2", List.of(0.3f));
        cache.putEmbedding("nomic", "q3", List.of(0.4f));
        assertThat(cache.getEmbedding("nomic", "hello")).isEmpty();
        assertThat(cache.getEmbedding("nomic", "q2")).contains(List.of(0.3f));

        // TTL expiry after 11 seconds
        clock.addAndGet(11_000_000_000L);
        assertThat(cache.getEmbedding("nomic", "q2")).isEmpty();
    }

    @Test
    void retrievalCache_invalidationByCollection_andRaceFreeGenerationGuard() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        RagQueryCache cache = new RagQueryCache(true, 100, 60, 100, 60, clock::get, new SimpleMeterRegistry());

        long genA = cache.currentGeneration("colA");
        long genB = cache.currentGeneration("colB");
        var keyA = RagQueryCache.retrievalKey("colA", genA, "Question ?", 5, true, false, 1.0f, null);
        var keyB = RagQueryCache.retrievalKey("colB", genB, "Question ?", 5, true, false, 1.0f, null);
        var keyAFiltered = RagQueryCache.retrievalKey("colA", genA, "Question ?", 5, true, false, 1.0f,
                new RetrievalFilterResolver.ResolvedFilter(Set.of("sha1"), null));

        cache.putRetrieval(keyA, "res-A");
        cache.putRetrieval(keyB, "res-B");
        cache.putRetrieval(keyAFiltered, "res-A-filtered");

        assertThat(cache.getRetrieval(keyA, String.class)).contains("res-A");
        assertThat(cache.getRetrieval(keyAFiltered, String.class)).contains("res-A-filtered");

        // Invalidate only colA -> colB remains cached
        cache.invalidateCollection("colA");
        assertThat(cache.getRetrieval(keyA, String.class)).isEmpty();
        assertThat(cache.getRetrieval(keyB, String.class)).contains("res-B");

        // Race-free guard: putting a result computed with stale genA is silently discarded
        cache.putRetrieval(keyA, "stale-inflight-result");
        assertThat(cache.getRetrieval(keyA, String.class)).isEmpty();
        assertThat(cache.currentGeneration("colA")).isNotEqualTo(genA);

        // invalidateAll clears both embedding and retrieval caches
        cache.putEmbedding("m", "q", List.of(1.0f));
        cache.invalidateAll();
        assertThat(cache.getRetrieval(keyB, String.class)).isEmpty();
        assertThat(cache.getEmbedding("m", "q")).isEmpty();
    }

    @Test
    void ragService_usesQueryCache_invalidatesOnCorpusChange_andSkipsCachingDegradedFallback() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        EmbeddingService embedding = mock(EmbeddingService.class);
        LlmChatClient llm = mock(LlmChatClient.class);
        HybridSearchService hybrid = mock(HybridSearchService.class);
        ActiveModelProfileService profile = mock(ActiveModelProfileService.class);

        when(chroma.getOrCreateCollection("spectra_documents")).thenReturn("col-1");
        when(chroma.embeddingContract("spectra_documents")).thenReturn(null);
        when(chroma.nativeHybridEnabled()).thenReturn(false);
        when(embedding.embed(anyString())).thenReturn(List.of(0.5f, 0.5f));
        when(hybrid.search(anyString(), any(), eq("col-1"), eq("spectra_documents"), anyInt(), any()))
                .thenReturn(List.of(new HybridSearchService.HybridChunk(
                        "c1", "Passage pertinent", "doc.pdf", 0.12, 5.0f, 0.03)));

        SpectraProperties props = mock(SpectraProperties.class);
        when(props.hybridSearch()).thenReturn(new SpectraProperties.HybridSearchProperties(true, 20, 1.0f));
        when(props.llm()).thenReturn(null);
        when(props.chromadb()).thenReturn(null);
        when(props.rag()).thenReturn(null);
        when(props.longContextRag()).thenReturn(null);

        RagService ragService = new RagService(
                chroma, embedding, llm, Optional.empty(), Optional.of(hybrid),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), profile, props, new ObjectMapper(), new SimpleMeterRegistry());

        RagQueryCache cache = new RagQueryCache(true, 100, 60, 100, 60, System::nanoTime, new SimpleMeterRegistry());
        ragService.setRagQueryCache(cache);

        QueryRequest req = new QueryRequest("Quelle est la politique ?", 5, 20, "spectra_documents", null, null, null, true);

        // 1st call -> cache miss, invokes embed + hybrid.search
        var ctx1 = ragService.retrieveContext(req);
        assertThat(ctx1.contextChunks()).containsExactly("Passage pertinent");

        // 2nd identical call -> cache hit, ZERO extra embed or hybrid.search calls
        var ctx2 = ragService.retrieveContext(req);
        assertThat(ctx2.contextChunks()).containsExactly("Passage pertinent");
        verify(embedding, times(1)).embed(anyString());
        verify(hybrid, times(1)).search(anyString(), any(), eq("col-1"), eq("spectra_documents"), anyInt(), any());

        // Invalidate collection -> 3rd call hits hybrid.search again (embedding still cached!)
        cache.invalidateCollection("spectra_documents");
        ragService.retrieveContext(req);
        verify(embedding, times(1)).embed(anyString());
        verify(hybrid, times(2)).search(anyString(), any(), eq("col-1"), eq("spectra_documents"), anyInt(), any());

        // Degraded BM25-only fallback (when embed throws) must NEVER be cached
        cache.invalidateAll();
        when(embedding.embed(anyString())).thenThrow(new RuntimeException("embed down"));
        when(hybrid.searchLexical(anyString(), eq("spectra_documents"), anyInt(), any()))
                .thenReturn(List.of(new HybridSearchService.HybridChunk(
                        "c2", "Fallback BM25", "doc.pdf", 1.0, 4.0f, 0.01)));
        ragService.retrieveContext(req);
        ragService.retrieveContext(req);
        verify(hybrid, times(2)).searchLexical(anyString(), eq("spectra_documents"), anyInt(), any());
    }
}
