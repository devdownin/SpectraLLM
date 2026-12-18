package fr.spectra.service;

import fr.spectra.cleaning.CleaningFileRepository;
import fr.spectra.cleaning.CleaningVersionFamilyRepository;
import fr.spectra.cleaning.CleaningVersionMemberRepository;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class QdrantFormulaRankingTest {

    @Test
    @SuppressWarnings("unchecked")
    void buildRankingFormulaQueryBuildsCalibratedFormulaAndDefaults() {
        var prefetch = new LinkedHashMap<String, Object>();
        prefetch.put("query", List.of(0.1f, 0.2f));
        prefetch.put("limit", 10);
        prefetch.put("with_payload", true);

        Map<String, Object> nativeFilter = Map.of("must", List.of(Map.of("key", "metadata.domain", "match", Map.of("value", "ops"))));
        long nowEpoch = 1_750_000_000L;

        Map<String, Object> result = QdrantStore.buildRankingFormulaQuery(
                prefetch, 10, nativeFilter, 0.25, 0.10, 0.10, 365.0, nowEpoch);

        // Caller prefetch map must not be mutated.
        assertThat(prefetch.get("limit")).isEqualTo(10);
        assertThat(prefetch).containsKey("with_payload");

        assertThat(result.get("limit")).isEqualTo(10);
        assertThat(result.get("with_payload")).isEqualTo(true);
        assertThat(result.get("filter")).isEqualTo(nativeFilter);

        var innerPrefetch = (Map<String, Object>) result.get("prefetch");
        assertThat(innerPrefetch.get("limit")).isEqualTo(20);
        assertThat(innerPrefetch).doesNotContainKey("with_payload");

        var query = (Map<String, Object>) result.get("query");
        var defaults = (Map<String, Object>) query.get("defaults");
        assertThat(defaults)
                .containsEntry("ged_current_version", false)
                .containsEntry("ged_approval_status", "NONE")
                .containsEntry("ged_effective_epoch", 0L);

        var formula = (Map<String, Object>) query.get("formula");
        var mult = (List<Object>) formula.get("mult");
        assertThat(mult.get(0)).isEqualTo("$score");
        var sumMap = (Map<String, Object>) mult.get(1);
        var sumTerms = (List<Object>) sumMap.get("sum");
        // 1.0 + current + approved + freshness = 4 terms
        assertThat(sumTerms).hasSize(4);
        assertThat(sumTerms.get(0)).isEqualTo(1.0);
        // Une date d'effet à venir n'apporte pas de bonus de fraîcheur (exp_decay est symétrique).
        var freshness = (List<Object>) ((Map<String, Object>) sumTerms.get(3)).get("mult");
        assertThat(freshness.get(2)).isEqualTo(Map.of("key", "ged_effective_epoch", "range", Map.of("lte", nowEpoch)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildRankingFormulaQueryOmitsZeroWeightTerms() {
        var prefetch = Map.<String, Object>of("query", List.of(0.5f), "limit", 5);

        Map<String, Object> result = QdrantStore.buildRankingFormulaQuery(
                prefetch, 5, null, 0.0, 0.15, 0.0, 365.0, 1_750_000_000L);

        assertThat(result).doesNotContainKey("filter");
        var query = (Map<String, Object>) result.get("query");
        var formula = (Map<String, Object>) query.get("formula");
        var mult = (List<Object>) formula.get("mult");
        var sumMap = (Map<String, Object>) mult.get(1);
        var sumTerms = (List<Object>) sumMap.get("sum");
        // Only 1.0 and approvedWeight term remain.
        assertThat(sumTerms).hasSize(2);
    }

    @Test
    void gedRankingUpdateSyncsPayloadToChromaDbClientAndSurvivesErrors() {
        IngestedFileRepository documents = mock(IngestedFileRepository.class);
        GedService ged = mock(GedService.class);
        ChromaDbClient chroma = mock(ChromaDbClient.class);

        GedRankingService service = new GedRankingService(
                documents,
                ged,
                mock(CleaningVersionFamilyRepository.class),
                mock(CleaningVersionMemberRepository.class),
                mock(CleaningFileRepository.class));
        service.setChromaDbClient(chroma);

        IngestedFileEntity entity = new IngestedFileEntity(
                "sha-123", "proc.pdf", "pdf", Instant.now(), 2, "docs", null);
        when(documents.findById("sha-123")).thenReturn(Optional.of(entity));

        LocalDate eff = LocalDate.of(2026, 5, 1);
        service.update(
                "sha-123",
                new GedRankingService.RankingUpdate(true, eff, IngestedFileEntity.ApprovalStatus.APPROVED),
                "alice");

        verify(chroma).syncRankingPayload("docs", "sha-123", true, "APPROVED", eff);

        // Even if Qdrant/Chroma sync throws, GED update still succeeds.
        doThrow(new RuntimeException("Qdrant offline"))
                .when(chroma).syncRankingPayload(any(), any(), any(), any(), any());

        IngestedFileEntity updated = service.update(
                "sha-123",
                new GedRankingService.RankingUpdate(false, eff, IngestedFileEntity.ApprovalStatus.DRAFT),
                "alice");
        assertThat(updated.getCurrentVersion()).isFalse();
        assertThat(updated.getApprovalStatus()).isEqualTo(IngestedFileEntity.ApprovalStatus.DRAFT);
    }

    @Test
    void javaBonusIsSkippedOnlyWhenQdrantDecidesTheFinalOrder() {
        RagService rag = mock(RagService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        GedRankingService gedRanking = mock(GedRankingService.class);
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        HybridSearchService hybrid = mock(HybridSearchService.class);
        ReflectionTestUtils.setField(rag, "gedRanking", gedRanking);
        ReflectionTestUtils.setField(rag, "chromaDbClient", chroma);
        ReflectionTestUtils.setField(rag, "hybridSearchService", Optional.of(hybrid));

        // Formule désactivée : le réglage historique décide.
        when(gedRanking.enabled()).thenReturn(true);
        assertThat(javaBonus(rag, false, false, false)).isTrue();
        when(gedRanking.enabled()).thenReturn(false);
        assertThat(javaBonus(rag, true, true, false)).isFalse();

        when(chroma.qdrantFormulaRankingEnabled()).thenReturn(true);
        assertThat(javaBonus(rag, false, false, false)).as("dense seul").isFalse();
        assertThat(javaBonus(rag, true, false, false)).as("reranker").isTrue();
        assertThat(javaBonus(rag, false, true, false)).as("fusion BM25 applicative").isTrue();
        when(hybrid.nativeFusionEnabled()).thenReturn(true);
        assertThat(javaBonus(rag, false, true, false)).as("hybride natif").isFalse();
        assertThat(javaBonus(rag, true, true, false)).as("hybride natif puis reranker").isTrue();
        when(chroma.supportsNativeBatch()).thenReturn(true);
        assertThat(javaBonus(rag, false, false, true)).as("lot dense, sans formule").isTrue();
    }

    private static boolean javaBonus(RagService rag, boolean reranked, boolean hybrid, boolean multiQuery) {
        return Boolean.TRUE.equals(ReflectionTestUtils.<Boolean>invokeMethod(
                rag, "javaGedRanking", reranked, hybrid, multiQuery));
    }

    @Test
    void applicationFusionAsksForTheUnrankedDenseBranch() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.queryPilot(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenReturn(Optional.empty());
        when(chroma.qdrantFormulaRankingEnabled()).thenReturn(true);
        var none = RetrievalFilterResolver.ResolvedFilter.NONE;

        FilteredVectorSearch.query(chroma, "c", List.of(1f), 3, none, false);
        verify(chroma).queryUnranked("c", List.of(1f), 3, null);
        FilteredVectorSearch.query(chroma, "c", List.of(1f), 3, none);
        verify(chroma).query("c", List.of(1f), 3);
    }
}
