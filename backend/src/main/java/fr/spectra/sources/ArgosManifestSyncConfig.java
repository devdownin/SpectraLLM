package fr.spectra.sources;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * Configuration Kafka dédiée à la synchronisation événementielle des sources Argos Architect
 * sur le topic {@code argos.manifests.published}.
 *
 * <p>Indépendante de {@code spectra.kafka.enabled} (ingestion streaming brute) et <b>désactivée
 * par défaut</b> : sans {@code SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED=true}, aucun consommateur
 * Kafka n'est démarré.</p>
 */
@Configuration
@EnableKafka
@ConditionalOnProperty(prefix = "spectra.argos.manifest-sync", name = "enabled", havingValue = "true")
public class ArgosManifestSyncConfig {

    private static final Logger log = LoggerFactory.getLogger(ArgosManifestSyncConfig.class);

    @Bean
    public ConsumerFactory<String, String> argosManifestSyncConsumerFactory(
            @Value("${spectra.argos.manifest-sync.bootstrap-servers:kafka:29092}") String bootstrapServers,
            @Value("${spectra.argos.manifest-sync.group-id:spectra-argos-manifest-sync}") String groupId,
            @Value("${spectra.argos.manifest-sync.security-protocol:PLAINTEXT}") String securityProtocol,
            @Value("${spectra.argos.manifest-sync.sasl-mechanism:}") String saslMechanism,
            @Value("${spectra.argos.manifest-sync.sasl-jaas-config:}") String saslJaasConfig) {
        log.info("Argos manifest sync ACTIVÉ — brokers={}, group={}", bootstrapServers, groupId);
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 10);
        props.put("security.protocol", securityProtocol);
        if (saslMechanism != null && !saslMechanism.isBlank()) {
            props.put("sasl.mechanism", saslMechanism);
        }
        if (saslJaasConfig != null && !saslJaasConfig.isBlank()) {
            props.put("sasl.jaas.config", saslJaasConfig);
        }
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> argosManifestSyncKafkaListenerContainerFactory(
            ConsumerFactory<String, String> argosManifestSyncConsumerFactory) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(argosManifestSyncConsumerFactory);
        factory.setConcurrency(1);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL);
        return factory;
    }
}
