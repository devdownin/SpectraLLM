package fr.spectra.sources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Déclenche automatiquement la synchronisation des sources Argos Architect dès qu'un événement
 * {@code argos.manifests.published} est reçu sur Kafka.
 *
 * <p>Protections intégrées :
 * <ul>
 *   <li><b>Opt-in</b> ({@code spectra.argos.manifest-sync.enabled=false} par défaut) ;</li>
 *   <li><b>Cooldown par source</b> ({@code cooldown-seconds}, défaut 15 s) pour absorber les
 *       rafales de commits sans saturer le pipeline d'embeddings ;</li>
 *   <li><b>Tolérance aux conflits</b> : si une synchronisation tourne déjà (409/429), l'événement
 *       est comptabilisé comme {@code coalesced} sans bloquer la partition Kafka.</li>
 * </ul>
 * </p>
 */
@Service
@ConditionalOnProperty(prefix = "spectra.argos.manifest-sync", name = "enabled", havingValue = "true")
public class ArgosManifestSyncListener {

    private static final Logger log = LoggerFactory.getLogger(ArgosManifestSyncListener.class);

    private final SourceInstanceRepository sourceInstances;
    private final SourceSyncService syncService;
    private final MeterRegistry meters;
    private final String targetCollection;
    private final Set<String> explicitSourceIds;
    private final Duration cooldown;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Instant> lastTriggeredBySource = new ConcurrentHashMap<>();

    @Autowired
    public ArgosManifestSyncListener(
            SourceInstanceRepository sourceInstances,
            SourceSyncService syncService,
            MeterRegistry meters,
            @Value("${spectra.argos.manifest-sync.collection:argos_architecture}") String targetCollection,
            @Value("${spectra.argos.manifest-sync.source-ids:}") String sourceIds,
            @Value("${spectra.argos.manifest-sync.cooldown-seconds:15}") long cooldownSeconds) {
        this(sourceInstances, syncService, meters, targetCollection, parseIds(sourceIds),
                Duration.ofSeconds(Math.max(0, cooldownSeconds)), Clock.systemUTC());
    }

    ArgosManifestSyncListener(
            SourceInstanceRepository sourceInstances,
            SourceSyncService syncService,
            MeterRegistry meters,
            String targetCollection,
            Set<String> explicitSourceIds,
            Duration cooldown,
            Clock clock) {
        this.sourceInstances = sourceInstances;
        this.syncService = syncService;
        this.meters = meters;
        this.targetCollection = targetCollection == null ? "" : targetCollection.trim();
        this.explicitSourceIds = explicitSourceIds;
        this.cooldown = cooldown;
        this.clock = clock;
    }

    @KafkaListener(
            topics = "${spectra.argos.manifest-sync.topic:argos.manifests.published}",
            groupId = "${spectra.argos.manifest-sync.group-id:spectra-argos-manifest-sync}",
            containerFactory = "argosManifestSyncKafkaListenerContainerFactory")
    public void onManifestPublished(ConsumerRecord<String, String> record, Acknowledgment ack) {
        try {
            handleEvent(record.key(), record.value());
        } finally {
            if (ack != null) {
                ack.acknowledge();
            }
        }
    }

    void handleEvent(String recordKey, String payload) {
        String componentId = recordKey != null && !recordKey.isBlank() ? recordKey.trim() : null;
        String commit = null;
        if (payload != null && !payload.isBlank()) {
            try {
                JsonNode node = json.readTree(payload);
                if (componentId == null && node.hasNonNull("component_id")) {
                    componentId = node.get("component_id").asText().trim();
                }
                if (node.hasNonNull("commit")) {
                    commit = node.get("commit").asText().trim();
                }
            } catch (Exception ignored) {
                // Un payload non-JSON déclenche tout de même la synchronisation des sources cibles.
            }
        }

        List<SourceInstance> targets = resolveTargetSources();
        if (targets.isEmpty()) {
            count("skipped");
            log.debug("Événement manifeste Argos (component={}, commit={}) : aucune source active pour collection='{}'",
                    componentId, commit, targetCollection);
            return;
        }

        Instant now = clock.instant();
        for (SourceInstance source : targets) {
            Instant previous = lastTriggeredBySource.get(source.id);
            if (previous != null && !cooldown.isZero() && Duration.between(previous, now).compareTo(cooldown) < 0) {
                count("coalesced");
                log.debug("Synchronisation Argos RAG en cooldown pour source='{}' (component={})", source.id, componentId);
                continue;
            }
            try {
                syncService.sync(source.id);
                lastTriggeredBySource.put(source.id, now);
                count("triggered");
                log.info("Synchronisation Argos RAG déclenchée pour source='{}' suite au manifeste component='{}' commit='{}'",
                        source.id, componentId, commit);
            } catch (ResponseStatusException e) {
                int code = e.getStatusCode().value();
                if (code == 409 || code == 429) {
                    count("coalesced");
                    log.debug("Source '{}' déjà en cours de synchronisation ({}) pour component='{}'", source.id, code, componentId);
                } else {
                    count("error");
                    log.warn("Échec du déclenchement de synchronisation pour source='{}' ({}): {}",
                            source.id, code, e.getReason());
                }
            } catch (RuntimeException e) {
                count("error");
                log.warn("Erreur inattendue lors du déclenchement de synchronisation pour source='{}': {}",
                        source.id, e.getMessage());
            }
        }
    }

    private List<SourceInstance> resolveTargetSources() {
        List<SourceInstance> all = sourceInstances.findAllByOrderByNameAsc();
        return all.stream()
                .filter(s -> s.enabled)
                .filter(s -> explicitSourceIds.isEmpty()
                        ? (!targetCollection.isEmpty() && targetCollection.equals(s.collection))
                        : explicitSourceIds.contains(s.id))
                .toList();
    }

    private void count(String result) {
        meters.counter("spectra.argos.manifest_sync.events", "result", result).increment();
    }

    private static Set<String> parseIds(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
