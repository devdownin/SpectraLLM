package fr.spectra.service;

import fr.spectra.persistence.IngestedFileEntity.ApprovalStatus;
import fr.spectra.persistence.IngestedFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GedRankingPayloadSyncTest {

    private static final QdrantStore.RankingSignals NONE = QdrantStore.RankingSignals.of(null, null, null);

    private final IngestedFileRepository documents = mock(IngestedFileRepository.class);
    private final ChromaDbClient store = mock(ChromaDbClient.class);
    private final GedRankingPayloadSync sync = new GedRankingPayloadSync(documents, store);

    private record Row(String getSha256, String getCollectionName, Boolean getCurrentVersion,
                       ApprovalStatus getApprovalStatus, LocalDate getEffectiveDate)
            implements IngestedFileRepository.RankingRow {}

    @BeforeEach
    void setUp() {
        when(store.qdrantFormulaRankingEnabled()).thenReturn(true);
        when(documents.findRankingRows()).thenReturn(List.of(
                new Row("a", "docs", true, ApprovalStatus.APPROVED, null),
                new Row("b", "docs", null, null, null),
                new Row("c", "docs", null, null, null)));
    }

    @Test
    void documentsWithTheSameSignals_areWrittenTogether_clearedOnesIncluded() {
        sync.requestResync();
        sync.retryPending();

        verify(store).syncRankingPayload("docs", List.of("a"), QdrantStore.RankingSignals.of(true, "APPROVED", null));
        verify(store).syncRankingPayload("docs", List.of("b", "c"), NONE);
        assertThat(sync.isPending()).isFalse();
    }

    @Test
    void failure_isRetriedOnTheNextPass() {
        doThrow(new IllegalStateException("Qdrant offline")).doNothing()
                .when(store).syncRankingPayload(any(), anyList(), any());
        sync.requestResync();
        sync.retryPending();
        assertThat(sync.isPending()).isTrue();

        sync.retryPending();
        assertThat(sync.isPending()).isFalse();
    }

    @Test
    void signalChangedDuringThePass_triggersAnother() {
        doAnswer(call -> {
            sync.signalsChanged();
            return null;
        }).when(store).syncRankingPayload(any(), anyList(), any());
        sync.requestResync();
        sync.retryPending();
        assertThat(sync.isPending()).isTrue();

        doNothing().when(store).syncRankingPayload(any(), anyList(), any());
        sync.retryPending();
        assertThat(sync.isPending()).isFalse();
    }

    @Test
    void formulaDisabled_writesNothing() {
        when(store.qdrantFormulaRankingEnabled()).thenReturn(false);
        sync.requestResync();
        sync.onReady();
        sync.retryPending();
        verify(store, never()).syncRankingPayload(any(), anyList(), any());
    }
}
