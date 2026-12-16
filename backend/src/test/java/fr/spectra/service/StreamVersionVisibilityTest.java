package fr.spectra.service;

import fr.spectra.persistence.StreamSourceEntity;
import fr.spectra.persistence.StreamSourceRepository;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StreamVersionVisibilityTest {
    @Test
    void connectorSourcesAlsoHideStagedObsoleteAndMissingPublications() {
        var repository = mock(StreamSourceRepository.class);
        String key = "source://instance/document";
        var source = new StreamSourceEntity(key, "spectra_documents");
        source.setContentHash("published"); source.setVersionedPublication(true);
        when(repository.findById(key)).thenReturn(Optional.of(source));
        var visibility = new StreamVersionVisibility(repository);
        assertThat(visibility.accepts("published", key)).isTrue();
        assertThat(visibility.accepts("staged", key)).isFalse();
        assertThat(visibility.accepts(null, key)).isFalse();
        assertThat(visibility.accepts("v", "source://instance/missing")).isFalse();
        source.setContentHash(null);
        assertThat(visibility.accepts("published", key)).isFalse();
    }
    @Test
    void onlyPublishedRevisionIsVisibleAndDeletionIntentHidesAllRevisions() {
        var repository = mock(StreamSourceRepository.class);
        var source = new StreamSourceEntity("kafka://t/key", "stream");
        source.setContentHash("published");
        when(repository.findById("kafka://t/key")).thenReturn(Optional.of(source));
        var visibility = new StreamVersionVisibility(repository);
        assertThat(visibility.accepts("staged", "kafka://t/key")).isFalse();
        assertThat(visibility.accepts("published", "kafka://t/key")).isTrue();
        assertThat(visibility.accepts(null, "kafka://t/key")).isTrue();
        source.setVersionedPublication(true);
        assertThat(visibility.accepts(null, "kafka://t/key")).isFalse();
        assertThat(visibility.accepts("published", "kafka://t/key")).isTrue();
        source.setContentHash(null);
        assertThat(visibility.accepts("published", "kafka://t/key")).isFalse();
        assertThat(visibility.accepts(null, "kafka://t/key")).isFalse();
        assertThat(visibility.accepts("any", "document.pdf")).isTrue();
    }

    @Test
    void unknownKafkaSourceFailsClosed() {
        var repository = mock(StreamSourceRepository.class);
        when(repository.findById("kafka://t/missing")).thenReturn(Optional.empty());
        assertThat(new StreamVersionVisibility(repository).accepts("v", "kafka://t/missing")).isFalse();
    }

    @Test
    void archivedGedDocumentIsExcludedBySha256AndVisibleAgainWhenUnarchived() {
        var streamRepo = mock(StreamSourceRepository.class);
        var fileRepo = mock(fr.spectra.persistence.IngestedFileRepository.class);
        when(fileRepo.findSha256ByLifecycleAndCollectionName(
                fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED, "colA"))
                .thenReturn(java.util.Set.of("sha-archived"));

        var visibility = new StreamVersionVisibility(streamRepo, fileRepo);
        var snap = visibility.snapshot("colA");

        assertThat(snap.test("sha-archived", "doc1.pdf")).isFalse();
        assertThat(snap.test("sha-active", "doc2.pdf")).isTrue();
        // Only ONE SQL query for the entire snapshot across multiple chunk checks
        for (int i = 0; i < 1000; i++) {
            assertThat(snap.test("sha-active-" + i, "doc.pdf")).isTrue();
        }
        verify(fileRepo, times(1)).findSha256ByLifecycleAndCollectionName(
                fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED, "colA");

        // Unarchived: new snapshot immediately sees it again without reingestion
        when(fileRepo.findSha256ByLifecycleAndCollectionName(
                fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED, "colA"))
                .thenReturn(java.util.Set.of());
        assertThat(visibility.snapshot("colA").test("sha-archived", "doc1.pdf")).isTrue();
    }

    @Test
    void legacyChunkWithoutSha256_excludedOnlyWhenAllHomonymsArchived_mixedKeptAndCounted() {
        var streamRepo = mock(StreamSourceRepository.class);
        var fileRepo = mock(fr.spectra.persistence.IngestedFileRepository.class);
        when(fileRepo.findSha256ByLifecycleAndCollectionName(any(), eq("colA")))
                .thenReturn(java.util.Set.of());
        when(fileRepo.findLifecyclesByFileNameAndCollectionName("all-archived.pdf", "colA"))
                .thenReturn(java.util.List.of(
                        fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED,
                        fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED));
        when(fileRepo.findLifecyclesByFileNameAndCollectionName("mixed.pdf", "colA"))
                .thenReturn(java.util.List.of(
                        fr.spectra.persistence.IngestedFileEntity.Lifecycle.ARCHIVED,
                        fr.spectra.persistence.IngestedFileEntity.Lifecycle.INGESTED));
        when(fileRepo.findLifecyclesByFileNameAndCollectionName("unknown.pdf", "colA"))
                .thenReturn(java.util.List.of());

        var visibility = new StreamVersionVisibility(streamRepo, fileRepo);
        var snap = visibility.snapshot("colA");

        assertThat(snap.test(null, "all-archived.pdf")).isFalse();
        assertThat(snap.test(null, "mixed.pdf")).isTrue();
        assertThat(snap.test(null, "unknown.pdf")).isTrue();
        assertThat(visibility.getLegacyAmbiguousKeptCount()).isEqualTo(1L);
        // Cached within the snapshot: second check for mixed.pdf does not re-query SQL
        assertThat(snap.test(null, "mixed.pdf")).isTrue();
        verify(fileRepo, times(1)).findLifecyclesByFileNameAndCollectionName("mixed.pdf", "colA");
    }
}
