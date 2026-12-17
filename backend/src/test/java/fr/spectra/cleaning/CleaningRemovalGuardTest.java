package fr.spectra.cleaning;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CleaningRemovalGuardTest {

    private static final long LOCAL = 1L;
    private static final long SP = 2L;

    private static Map<Long, CleaningScanFolderEntity> folders() {
        CleaningScanFolderEntity local = mock(CleaningScanFolderEntity.class);
        when(local.getSourceType()).thenReturn(CleaningModels.SourceType.LOCAL);
        CleaningScanFolderEntity sp = mock(CleaningScanFolderEntity.class);
        when(sp.getSourceType()).thenReturn(CleaningModels.SourceType.SHAREPOINT);
        when(sp.getConnectionId()).thenReturn("conn");
        return Map.of(LOCAL, local, SP, sp);
    }

    @Test
    void prefetchReadsEachLabelOnceInParallel_thenBlockingReasonNeedsNoGraphCall() throws Exception {
        SharePointCleaningSource source = mock(SharePointCleaningSource.class);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        when(source.fetchRetentionLabel(eq("conn"), anyString(), anyString())).thenAnswer(inv -> {
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            Thread.sleep(50);
            inFlight.decrementAndGet();
            return "it-3".equals(inv.getArgument(2)) ? "Contrat 10 ans" : null;
        });
        CleaningRemovalGuard guard = new CleaningRemovalGuard(folders(), Set.of(), source);

        List<CleaningRemovalGuard.LabelRequest> requests = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            assertThat(guard.needsLabelLookup(LOCAL, i, SP, null)).isTrue();
            requests.add(new CleaningRemovalGuard.LabelRequest(i, SP, "drive:it-" + i));
        }
        requests.add(new CleaningRemovalGuard.LabelRequest(1, SP, "drive:it-1")); // doublon ignoré
        List<Long> progress = new ArrayList<>();
        guard.prefetchLabels(requests, 4, () -> false, done -> { synchronized (progress) { progress.add(done); } });

        verify(source, times(4)).fetchRetentionLabel(eq("conn"), anyString(), anyString());
        assertThat(maxInFlight.get()).isGreaterThan(1);
        assertThat(progress).hasSize(4);
        assertThat(guard.needsLabelLookup(LOCAL, 1, SP, null)).isFalse();

        assertThat(guard.blockingReason(LOCAL, 3, SP, "drive:it-3", null)).isEqualTo(CleaningRemovalGuard.REASON_RETENTION);
        assertThat(guard.blockingReason(LOCAL, 2, SP, "drive:it-2", null)).isNull();
        verifyNoMoreInteractions(source);
    }

    @Test
    void syncedPairsAndLocalCopiesNeedNoLookup() {
        CleaningRemovalGuard guard = new CleaningRemovalGuard(
                folders(), Set.of(CleaningRemovalGuard.pairKey(LOCAL, SP)), mock(SharePointCleaningSource.class));
        assertThat(guard.needsLabelLookup(LOCAL, 7, SP, null)).isFalse();
        assertThat(guard.needsLabelLookup(SP, 8, LOCAL, null)).isFalse();
        assertThat(guard.needsLabelLookup(SP, 9, SP, "")).isFalse();
    }

    @Test
    void cancelledPrefetchStopsBeforeCallingGraph() {
        SharePointCleaningSource source = mock(SharePointCleaningSource.class);
        CleaningRemovalGuard guard = new CleaningRemovalGuard(folders(), Set.of(), source);
        guard.prefetchLabels(List.of(new CleaningRemovalGuard.LabelRequest(1, SP, "drive:it-1")),
                2, () -> true, done -> {});
        verifyNoInteractions(source);
    }
}
