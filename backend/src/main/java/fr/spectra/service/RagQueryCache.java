package fr.spectra.service;

import fr.spectra.util.AfterCommit;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Cache borné avec expiration (TTL + LRU) pour le pipeline de récupération RAG :
 * <ul>
 *   <li><b>Embeddings de requête</b> : indexés par {@code (modèle, texte normalisé)}, évitant
 *       de rappeler le serveur d'embedding sur des questions répétées ou des reformulations identiques.</li>
 *   <li><b>Résultats de récupération</b> : indexés par collection, génération de collection,
 *       question, mode hybride/natif, pondération BM25 et filtre résolu.</li>
 * </ul>
 *
 * <p><b>Invalidation sans course critique :</b> chaque collection possède un compteur de génération
 * ({@link AtomicLong}). Une requête capture la génération avant la recherche ; toute mutation du
 * corpus (ingestion, suppression, changement de cycle de vie ou de classement GED, ré-indexation)
 * incrémente ce compteur. Si une requête en vol se termine après une invalidation, son résultat
 * portant l'ancienne génération est ignoré et n'est jamais écrit en cache.</p>
 */
@Service
public class RagQueryCache {

    public record EmbeddingKey(String modelKey, String queryText) {}

    public record RetrievalKey(
            String collectionName,
            long generation,
            String normalizedQuestion,
            int retrieveCount,
            boolean useHybrid,
            boolean nativeHybrid,
            float bm25Weight,
            Set<String> filterSha256s,
            Set<String> filterSources
    ) {
        public RetrievalKey {
            filterSha256s = filterSha256s != null ? Set.copyOf(filterSha256s) : null;
            filterSources = filterSources != null ? Set.copyOf(filterSources) : null;
        }
    }

    public record CacheStats(
            boolean enabled,
            long embeddingHits,
            long embeddingMisses,
            int embeddingSize,
            long retrievalHits,
            long retrievalMisses,
            int retrievalSize,
            long invalidations
    ) {}

    private record CacheEntry<V>(V value, long expiresAtNanos) {
        boolean isExpired(long nowNanos) {
            return nowNanos >= expiresAtNanos;
        }
    }

    private final boolean enabled;
    private final int embeddingMaxEntries;
    private final long embeddingTtlNanos;
    private final int retrievalMaxEntries;
    private final long retrievalTtlNanos;
    private final LongSupplier nanoClock;
    private final MeterRegistry meterRegistry;

    private final Map<EmbeddingKey, CacheEntry<List<Float>>> embeddingCache;
    private final Map<RetrievalKey, CacheEntry<Object>> retrievalCache;
    private final ConcurrentHashMap<String, AtomicLong> generations = new ConcurrentHashMap<>();
    private final AtomicLong globalEpoch = new AtomicLong(0L);

    private final AtomicLong embeddingHits = new AtomicLong();
    private final AtomicLong embeddingMisses = new AtomicLong();
    private final AtomicLong retrievalHits = new AtomicLong();
    private final AtomicLong retrievalMisses = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();

    @Autowired
    public RagQueryCache(
            @Value("${spectra.rag.cache.enabled:true}") boolean enabled,
            @Value("${spectra.rag.cache.embedding-max-entries:1000}") int embeddingMaxEntries,
            @Value("${spectra.rag.cache.embedding-ttl-seconds:1800}") long embeddingTtlSeconds,
            @Value("${spectra.rag.cache.retrieval-max-entries:500}") int retrievalMaxEntries,
            @Value("${spectra.rag.cache.retrieval-ttl-seconds:300}") long retrievalTtlSeconds,
            @Autowired(required = false) MeterRegistry meterRegistry) {
        this(enabled, embeddingMaxEntries, embeddingTtlSeconds, retrievalMaxEntries, retrievalTtlSeconds,
                System::nanoTime, meterRegistry);
    }

    RagQueryCache(boolean enabled,
                  int embeddingMaxEntries, long embeddingTtlSeconds,
                  int retrievalMaxEntries, long retrievalTtlSeconds,
                  LongSupplier nanoClock, MeterRegistry meterRegistry) {
        this.enabled = enabled;
        this.embeddingMaxEntries = Math.max(1, embeddingMaxEntries);
        this.embeddingTtlNanos = Math.max(1L, embeddingTtlSeconds) * 1_000_000_000L;
        this.retrievalMaxEntries = Math.max(1, retrievalMaxEntries);
        this.retrievalTtlNanos = Math.max(1L, retrievalTtlSeconds) * 1_000_000_000L;
        this.nanoClock = nanoClock;
        this.meterRegistry = meterRegistry;
        this.embeddingCache = newLruMap(this.embeddingMaxEntries);
        this.retrievalCache = newLruMap(this.retrievalMaxEntries);
    }

    private static <K, V> Map<K, V> newLruMap(int maxEntries) {
        return new LinkedHashMap<>(Math.min(64, maxEntries), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maxEntries;
            }
        };
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Construit une clé de cache de récupération normalisée. */
    public static RetrievalKey retrievalKey(String collectionName,
                                            long generation,
                                            String question,
                                            int retrieveCount,
                                            boolean useHybrid,
                                            boolean nativeHybrid,
                                            float bm25Weight,
                                            RetrievalFilterResolver.ResolvedFilter filter) {
        String col = collectionName != null ? collectionName : "";
        String normQ = question != null ? question.strip().toLowerCase(Locale.ROOT) : "";
        Set<String> shas = (filter != null && filter.active()) ? filter.sha256s() : null;
        Set<String> sources = (filter != null && filter.active()) ? filter.sourceFiles() : null;
        return new RetrievalKey(col, generation, normQ, retrieveCount, useHybrid, nativeHybrid, bm25Weight, shas, sources);
    }

    /** Génération courante d'une collection (combinée à l'époque globale). */
    public long currentGeneration(String collectionName) {
        String col = collectionName != null ? collectionName : "";
        long colGen = generations.computeIfAbsent(col, k -> new AtomicLong(0L)).get();
        return (globalEpoch.get() << 32) ^ colGen;
    }

    public Optional<List<Float>> getEmbedding(String modelKey, String queryText) {
        if (!enabled || queryText == null || queryText.isBlank()) {
            return Optional.empty();
        }
        EmbeddingKey key = new EmbeddingKey(modelKey != null ? modelKey : "default", queryText);
        long now = nanoClock.getAsLong();
        CacheEntry<List<Float>> entry;
        synchronized (embeddingCache) {
            entry = embeddingCache.get(key);
            if (entry != null && entry.isExpired(now)) {
                embeddingCache.remove(key);
                entry = null;
            }
        }
        if (entry != null) {
            embeddingHits.incrementAndGet();
            recordMetric("embedding", "hit");
            return Optional.of(entry.value());
        }
        embeddingMisses.incrementAndGet();
        recordMetric("embedding", "miss");
        return Optional.empty();
    }

    public void putEmbedding(String modelKey, String queryText, List<Float> vector) {
        if (!enabled || queryText == null || queryText.isBlank() || vector == null || vector.isEmpty()) {
            return;
        }
        EmbeddingKey key = new EmbeddingKey(modelKey != null ? modelKey : "default", queryText);
        long expiresAt = nanoClock.getAsLong() + embeddingTtlNanos;
        List<Float> immutable = List.copyOf(vector);
        synchronized (embeddingCache) {
            embeddingCache.put(key, new CacheEntry<>(immutable, expiresAt));
        }
    }

    public <T> Optional<T> getRetrieval(RetrievalKey key, Class<T> type) {
        if (!enabled || key == null) {
            return Optional.empty();
        }
        long now = nanoClock.getAsLong();
        CacheEntry<Object> entry;
        synchronized (retrievalCache) {
            entry = retrievalCache.get(key);
            if (entry != null && entry.isExpired(now)) {
                retrievalCache.remove(key);
                entry = null;
            }
        }
        if (entry != null && type.isInstance(entry.value())) {
            retrievalHits.incrementAndGet();
            recordMetric("retrieval", "hit");
            return Optional.of(type.cast(entry.value()));
        }
        retrievalMisses.incrementAndGet();
        recordMetric("retrieval", "miss");
        return Optional.empty();
    }

    /**
     * Stocke un résultat de récupération uniquement si la génération de la collection n'a pas
     * avancé depuis le début de la requête (évite tout empoisonnement concurrent par une ingestion).
     */
    public void putRetrieval(RetrievalKey key, Object value) {
        if (!enabled || key == null || value == null) {
            return;
        }
        if (currentGeneration(key.collectionName()) != key.generation()) {
            return;
        }
        long expiresAt = nanoClock.getAsLong() + retrievalTtlNanos;
        synchronized (retrievalCache) {
            if (currentGeneration(key.collectionName()) != key.generation()) {
                return;
            }
            retrievalCache.put(key, new CacheEntry<>(value, expiresAt));
        }
    }

    /**
     * Invalide le cache de récupération pour une collection donnée (ingestion, suppression, GED).
     *
     * <p>Dans une transaction, l'invalidation est refaite après le commit : entre les deux, une requête
     * lit encore l'ancien état (un document pas encore ARCHIVED, par exemple) et le remettrait en cache
     * sous la nouvelle génération, pour toute la durée de vie de l'entrée.</p>
     */
    public void invalidateCollection(String collectionName) {
        if (collectionName == null || collectionName.isBlank()) {
            invalidateAll();
            return;
        }
        invalidateCollectionNow(collectionName);
        if (AfterCommit.inTransaction()) {
            AfterCommit.run(() -> invalidateCollectionNow(collectionName));
        }
    }

    private void invalidateCollectionNow(String collectionName) {
        generations.computeIfAbsent(collectionName, k -> new AtomicLong(0L)).incrementAndGet();
        synchronized (retrievalCache) {
            retrievalCache.keySet().removeIf(k -> collectionName.equals(k.collectionName()));
        }
        invalidations.incrementAndGet();
        if (meterRegistry != null) {
            meterRegistry.counter("spectra.rag.cache.invalidations", "scope", "collection").increment();
        }
    }

    /** Invalide intégralement les caches d'embeddings et de récupération (ex. ré-indexation / changement de modèle). */
    public void invalidateAll() {
        invalidateAllNow();
        if (AfterCommit.inTransaction()) {
            AfterCommit.run(this::invalidateAllNow);
        }
    }

    private void invalidateAllNow() {
        globalEpoch.incrementAndGet();
        synchronized (retrievalCache) {
            retrievalCache.clear();
        }
        synchronized (embeddingCache) {
            embeddingCache.clear();
        }
        invalidations.incrementAndGet();
        if (meterRegistry != null) {
            meterRegistry.counter("spectra.rag.cache.invalidations", "scope", "all").increment();
        }
    }

    public CacheStats stats() {
        int embSize;
        int retSize;
        synchronized (embeddingCache) {
            embSize = embeddingCache.size();
        }
        synchronized (retrievalCache) {
            retSize = retrievalCache.size();
        }
        return new CacheStats(
                enabled,
                embeddingHits.get(),
                embeddingMisses.get(),
                embSize,
                retrievalHits.get(),
                retrievalMisses.get(),
                retSize,
                invalidations.get());
    }

    private void recordMetric(String cache, String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("spectra.rag.cache.requests", "cache", cache, "outcome", outcome).increment();
        }
    }
}
