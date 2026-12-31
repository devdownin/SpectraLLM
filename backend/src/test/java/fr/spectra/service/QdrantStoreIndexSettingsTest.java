package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Graphe HNSW des nouvelles collections : défauts inchangés et réglages de l'audit du retrieval. */
class QdrantStoreIndexSettingsTest {

    private final QdrantStore store = new QdrantStore(null, "http://qdrant:6333", new ObjectMapper(),
            new SimpleMeterRegistry());

    @Test
    void parDefautSeulEfConstructEstFixeEtMResteAQdrant() {
        assertThat(store.hnswConfig()).isEqualTo(Map.of("ef_construct", 200));
    }

    @Test
    void mEtEfConstructConfiguresSontTransmis() {
        store.configureIndex(32, 400);
        assertThat(store.hnswConfig()).isEqualTo(Map.of("ef_construct", 400, "m", 32));
    }

    @Test
    void reglagesHorsBornesRefuses() {
        assertThatThrownBy(() -> store.configureIndex(-1, 200)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.configureIndex(65, 200)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.configureIndex(16, 3)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void effortDIndexationInconnuRefuse() {
        store.configureIndexingEffort(" XHigh ");
        assertThatThrownBy(() -> store.configureIndexingEffort("max")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.configureIndexingEffort("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void comparaisonDeVersionPourLaRechercheDeSousChaine() {
        assertThat(QdrantStore.atLeast("1.20.3", 1, 20)).isTrue();
        assertThat(QdrantStore.atLeast("1.21.0-rc1", 1, 20)).isTrue();
        assertThat(QdrantStore.atLeast("2.0.0", 1, 20)).isTrue();
        assertThat(QdrantStore.atLeast("1.19.2", 1, 20)).isFalse();
        assertThat(QdrantStore.atLeast("1.16.3", 1, 20)).isFalse();
        assertThat(QdrantStore.atLeast("", 1, 20)).isFalse();
        assertThat(QdrantStore.atLeast("null", 1, 20)).isFalse();
    }

    @Test
    void quantificationDesNouvellesCollections() {
        var vectors = new java.util.LinkedHashMap<String, Object>();
        store.configureStorage(false, false, "", 2);
        assertThat(store.quantizationConfig(vectors)).isNull();
        assertThat(vectors).isEmpty();

        store.configureStorage(false, true, "", 2);
        assertThat(store.quantizationConfig(vectors))
                .isEqualTo(Map.of("scalar", Map.of("type", "int8", "always_ram", true)));
        assertThat(vectors).containsEntry("on_disk", true);

        vectors.clear();
        store.configureStorage(false, true, "turbo4", 2);
        assertThat(store.quantizationConfig(vectors))
                .isEqualTo(Map.of("turbo", Map.of("bits", "bits4", "memory", "pinned")));
        assertThat(vectors).containsEntry("memory", "cold").doesNotContainKey("on_disk");

        assertThatThrownBy(() -> store.configureStorage(false, false, "bits4", 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void poidsRrfOptionnels() {
        store.configureHybrid("rrf", 60, 0);
        store.configureRrfWeights("");
        assertThat(store.rrfQuery()).isEqualTo(Map.of("rrf", Map.of("k", 60)));
        store.configureRrfWeights(" 2 , 1 ");
        assertThat(store.rrfQuery()).isEqualTo(Map.of("rrf", Map.of("k", 60, "weights", java.util.List.of(2.0, 1.0))));
        assertThatThrownBy(() -> store.configureRrfWeights("2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.configureRrfWeights("2,0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.configureRrfWeights("a,b")).isInstanceOf(IllegalArgumentException.class);
    }
}
