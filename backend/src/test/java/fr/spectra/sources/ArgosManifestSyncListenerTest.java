package fr.spectra.sources;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ArgosManifestSyncListenerTest {

    private static SourceInstance source(String id, String collection, boolean enabled) {
        SourceInstance s = new SourceInstance();
        s.id = id;
        s.name = "Source " + id;
        s.collection = collection;
        s.enabled = enabled;
        return s;
    }

    @Test
    void triggersSyncForMatchingCollectionAndAppliesCooldown() {
        SourceInstanceRepository repo = mock(SourceInstanceRepository.class);
        SourceSyncService syncService = mock(SourceSyncService.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(
                source("src-arch", "argos_architecture", true),
                source("src-disabled", "argos_architecture", false),
                source("src-other", "spectra_documents", true)
        ));

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T12:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };

        ArgosManifestSyncListener listener = new ArgosManifestSyncListener(
                repo, syncService, meters, "argos_architecture", Set.of(), Duration.ofSeconds(15), clock);
        Acknowledgment ack = mock(Acknowledgment.class);

        listener.onManifestPublished(
                new ConsumerRecord<>("argos.manifests.published", 0, 0L, "order-service",
                        "{\"component_id\":\"order-service\",\"commit\":\"abc1234\"}"),
                ack);

        // Deuxième événement 5 s plus tard : absorbé par le cooldown.
        now.set(Instant.parse("2026-12-27T12:00:05Z"));
        listener.onManifestPublished(
                new ConsumerRecord<>("argos.manifests.published", 0, 1L, "order-service",
                        "{\"component_id\":\"order-service\",\"commit\":\"def5678\"}"),
                ack);

        // Troisième événement après expiration du cooldown : nouveau sync.
        now.set(Instant.parse("2026-12-27T12:00:20Z"));
        listener.onManifestPublished(
                new ConsumerRecord<>("argos.manifests.published", 0, 2L, "order-service",
                        "{\"component_id\":\"order-service\",\"commit\":\"ghi9012\"}"),
                ack);

        verify(syncService, times(2)).sync("src-arch");
        verify(ack, times(3)).acknowledge();
        assertThat(meters.counter("spectra.argos.manifest_sync.events", "result", "triggered").count()).isEqualTo(2.0);
        assertThat(meters.counter("spectra.argos.manifest_sync.events", "result", "coalesced").count()).isEqualTo(1.0);
    }

    @Test
    void coalescesConflictWhenSyncIsAlreadyRunning() {
        SourceInstanceRepository repo = mock(SourceInstanceRepository.class);
        SourceSyncService syncService = mock(SourceSyncService.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(source("src-arch", "argos_architecture", true)));
        when(syncService.sync("src-arch")).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "Already running"));

        ArgosManifestSyncListener listener = new ArgosManifestSyncListener(
                repo, syncService, meters, "argos_architecture", Set.of(), Duration.ZERO, Clock.systemUTC());

        listener.handleEvent("order-service", "{}");

        assertThat(meters.counter("spectra.argos.manifest_sync.events", "result", "coalesced").count()).isEqualTo(1.0);
    }

    @Test
    void skipsWhenNoEnabledSourceMatches() {
        SourceInstanceRepository repo = mock(SourceInstanceRepository.class);
        SourceSyncService syncService = mock(SourceSyncService.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        when(repo.findAllByOrderByNameAsc()).thenReturn(List.of(source("src-other", "other", true)));

        ArgosManifestSyncListener listener = new ArgosManifestSyncListener(
                repo, syncService, meters, "argos_architecture", Set.of(), Duration.ZERO, Clock.systemUTC());

        listener.handleEvent("order-service", "{}");

        verifyNoInteractions(syncService);
        assertThat(meters.counter("spectra.argos.manifest_sync.events", "result", "skipped").count()).isEqualTo(1.0);
    }
}
