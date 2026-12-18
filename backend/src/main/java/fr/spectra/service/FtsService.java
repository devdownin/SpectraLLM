package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.model.TextChunk;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Full-Text Search service backed by in-memory BM25 indices (one per ChromaDB collection).
 *
 * <p>Index lifecycle:
 * <ul>
 *   <li>Rebuilt asynchronously from disk (or fallback to ChromaDB) at startup for the default collection.</li>
 *   <li>Kept in sync via {@link #indexChunks} (called by IngestionTaskExecutor) and
 *       {@link #removeBySource} (called by DocumentController).</li>
 * </ul>
 */
@Service
public class FtsService {

    private static final Logger log = LoggerFactory.getLogger(FtsService.class);
    private static final Path INDEX_DIR = Path.of("./data/fts-index");

    /**
     * Allowlist for deserializing a persisted BM25 index: only the index class itself
     * and JDK value types (the maps/sets/strings/numbers it is built from) may be
     * reconstructed; every other class is rejected. This closes the native-deserialization
     * gadget-chain surface — should a malicious {@code *.bin} ever land in {@link #INDEX_DIR},
     * it cannot instantiate arbitrary classes to trigger code execution.
     */
    private static final ObjectInputFilter FTS_INDEX_FILTER =
            ObjectInputFilter.Config.createFilter("fr.spectra.service.BM25Index;java.util.*;java.lang.*;!*");

    private final ChromaDbClient chromaDbClient;
    private final SpectraProperties props;

    private StreamVersionVisibility streamVersionVisibility;
    private CollectionMaintenanceGuard maintenanceGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollectionMaintenanceGuard(CollectionMaintenanceGuard guard) {
        this.maintenanceGuard = guard;
    }

    private CollectionMaintenanceGuard.Lease acquireCollection(String collectionName) {
        return maintenanceGuard != null ? maintenanceGuard.acquire(collectionName)
                : CollectionMaintenanceGuard.Lease.NONE;
    }


    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStreamVersionVisibility(StreamVersionVisibility visibility) {
        this.streamVersionVisibility = visibility;
    }

    /** One BM25 index per collection name. */
    private final Map<String, BM25Index> indices = new ConcurrentHashMap<>();

    /**
     * Collections dont l'index en mémoire a divergé du fichier {@code .bin}.
     * La persistance est différée ({@link #flushDirtyIndices}, toutes les 30 s) : sérialiser
     * l'index COMPLET à chaque lot de 10 chunks — qui plus est sous le verrou de la map —
     * rendait l'ingestion quadratique en I/O sur les grosses collections. La sérialisation
     * hors verrou est sûre : {@link BM25Index} se sérialise sous son verrou de lecture.
     * Fenêtre de perte max en cas d'arrêt brutal : 30 s (l'index se reconstruit de toute
     * façon depuis ChromaDB s'il est absent/périmé).
     */
    private final Set<String> dirtyIndices = ConcurrentHashMap.newKeySet();

    /**
     * Empêche deux rebuilds simultanés de la MÊME collection (PostConstruct + retry planifié)
     * de se concurrencer — par collection, pour ne pas bloquer le rebuild d'une autre
     * collection (ré-indexation) pendant celui de la collection par défaut.
     */
    private final Set<String> rebuilding = ConcurrentHashMap.newKeySet();

    /**
     * Collections dont un rebuild a ABOUTI (même vide). Le retry planifié ne concerne que les
     * rebuilds en échec (ChromaDB indisponible) : sans ce marqueur, une collection
     * légitimement vide déclenchait un rebuild + un log par minute, indéfiniment.
     */
    private final Set<String> rebuiltOnce = ConcurrentHashMap.newKeySet();

    /** Synchronizes publication and the live mutation journal per collection; never held during I/O. */
    private final Map<String, CollectionState> collectionStates = new ConcurrentHashMap<>();
    private static final int MAX_REBUILD_MUTATIONS = 100_000;

    private static final class CollectionState {
        java.util.List<java.util.function.Consumer<BM25Index>> journal;
        int mutationCount;
        boolean overflow;
        boolean deletionDuringRebuild;
        boolean paginated;
    }

    private CollectionState state(String collectionName) {
        return collectionStates.computeIfAbsent(collectionName, ignored -> new CollectionState());
    }

    public FtsService(ChromaDbClient chromaDbClient, SpectraProperties props) {
        this.chromaDbClient = chromaDbClient;
        this.props = props;
    }

    /** Événement publié quand le chargement initial de l'index par défaut est terminé (réussi ou non). */
    public record InitialLoadSettled(String collection, int chunks) {}

    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final java.util.concurrent.atomic.AtomicBoolean initialSettled = new java.util.concurrent.atomic.AtomicBoolean();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.eventPublisher = publisher;
    }

    /**
     * Vrai quand la recherche lexicale peut servir : la première charge ou reconstruction de l'index de la
     * collection par défaut est terminée (l'index est toujours tenu à jour, même si la recherche hybride est
     * désactivée par défaut : une requête peut l'activer). Tant que c'est faux, une
     * requête « hybride » est en réalité vectorielle seule (journal : {@code both=0}), sans aucune erreur.
     * Un échec de reconstruction (ChromaDB indisponible) compte aussi : la disponibilité ne doit pas rester
     * bloquée, le rattrapage planifié reprend ensuite.
     */
    public boolean isInitialLoadSettled() {
        return initialSettled.get();
    }

    private void settleInitialLoad() {
        if (initialSettled.compareAndSet(false, true) && eventPublisher != null) {
            eventPublisher.publishEvent(new InitialLoadSettled(defaultCollection(), indexedCount(defaultCollection())));
        }
    }

    @PostConstruct
    public void rebuildDefaultIndexAsync() {
        CompletableFuture.runAsync(() -> rebuildCollection(defaultCollection()))
                .exceptionally(e -> {
                    log.warn("FTS index rebuild failed for '{}': {}", defaultCollection(), e.getMessage());
                    return null;
                })
                .whenComplete((ignored, error) -> settleInitialLoad());
    }

    /**
     * Retry guard : si l'index de la collection par défaut est vide 90 secondes après le démarrage
     * (ChromaDB hors ligne au moment du @PostConstruct), relance le rebuild toutes les minutes
     * jusqu'à ce qu'il réussisse.
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void retryRebuildIfEmpty() {
        String coll = defaultCollection();
        if (indexedCount(coll) == 0 && !rebuiltOnce.contains(coll)) {
            log.info("FTS: index '{}' vide — tentative de rebuild (ChromaDB peut-être indisponible au démarrage)", coll);
            CompletableFuture.runAsync(() -> rebuildCollection(coll))
                    .exceptionally(e -> {
                        log.warn("FTS: retry rebuild '{}' échoué : {}", coll, e.getMessage());
                        return null;
                    });
        }
    }

    private String defaultCollection() {
        return props.chromadb() != null ? props.chromadb().effectiveCollection() : "spectra_documents";
    }

    private RagQueryCache ragQueryCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRagQueryCache(RagQueryCache ragQueryCache) {
        this.ragQueryCache = ragQueryCache;
    }

    /**
     * Rebuilds the BM25 index for a collection by fetching all chunks from ChromaDB.
     * Runs in the background; does not block startup.
     */
    public void rebuildCollection(String collectionName) {
        try (var lease = acquireCollection(collectionName)) {
            rebuildAvailableCollection(collectionName);
            if (ragQueryCache != null) ragQueryCache.invalidateCollection(collectionName);
        }
    }

    private void rebuildAvailableCollection(String collectionName) {
        if (!rebuilding.add(collectionName)) {
            log.debug("FTS: rebuild déjà en cours — '{}' ignoré", collectionName);
            return;
        }
        CollectionState state = state(collectionName);
        synchronized (state) {
            state.journal = new java.util.ArrayList<>();
            state.mutationCount = 0;
            state.overflow = false;
            state.deletionDuringRebuild = false;
            state.paginated = false;
        }
        log.info("FTS: rebuilding index for collection '{}'", collectionName);
        try {
            // Tentative de chargement depuis le disque d'abord — validée contre ChromaDB :
            // un index périmé (flush différé perdu, suppression non persistée, reset de
            // ChromaDB) servirait sinon des chunks fantômes ou en manque indéfiniment.
            BM25Index diskIndex = loadIndexFromDisk(collectionName);
            if (diskIndex != null && diskIndexMatchesChroma(collectionName, diskIndex)) {
                mergeRebuilt(collectionName, diskIndex);
                rebuiltOnce.add(collectionName);
                log.info("FTS: index '{}' loaded from disk ({} chunks)", collectionName, diskIndex.size());
                return;
            }

            // Read outside the mutation lock; replay the journal only after the final page.
            String collectionId = chromaDbClient.getOrCreateCollection(collectionName);
            BM25Index index = new BM25Index();

            int offset = 0;
            int limit = 500;
            int total = 0;

            while (true) {
                synchronized (state) {
                    if (offset > 0) state.paginated = true;
                    if (state.paginated && state.deletionDuringRebuild) {
                        throw new IllegalStateException("FTS paginated snapshot changed by deletion; live index retained");
                    }
                }
                Map<String, Object> page = chromaDbClient.getDocumentsPaged(collectionId, limit, offset);
                List<?> ids       = (List<?>) page.get("ids");
                List<?> documents = (List<?>) page.get("documents");
                List<?> metadatas = (List<?>) page.get("metadatas");

                if (ids == null || ids.isEmpty()) break;

                for (int i = 0; i < ids.size(); i++) {
                    String id         = (String) ids.get(i);
                    String text       = documents != null ? (String) documents.get(i) : "";
                    String sourceFile = "inconnu";
                    String sha256 = null;
                    String header = null;
                    if (metadatas != null) {
                        @SuppressWarnings("unchecked")
                        Map<String, String> meta = (Map<String, String>) metadatas.get(i);
                        if (meta != null) {
                            sourceFile = meta.getOrDefault("sourceFile", "inconnu");
                            sha256 = meta.get("sha256");
                            header = ContextualHeader.terms(meta);
                        }
                    }
                    index.add(id, text, sourceFile, sha256, header);
                    total++;
                }

                if (ids.size() < limit) break;
                offset += limit;
            }

            mergeRebuilt(collectionName, index);
            rebuiltOnce.add(collectionName);
            log.info("FTS: index '{}' rebuilt — {} chunks indexed", collectionName, total);
        } catch (Exception e) {
            log.warn("FTS: could not rebuild index for '{}': {}", collectionName, e.getMessage());
        } finally {
            synchronized (state) {
                state.journal = null;
            }
            rebuilding.remove(collectionName);
        }
    }

    /** Compare the persisted corpus with Chroma content, even after equal-sized replacements. */
    private boolean diskIndexMatchesChroma(String collectionName, BM25Index diskIndex) {
        if (!diskIndex.supportsDocumentIdentity() || !diskIndex.usesCurrentAnalyzer()) return false;
        try {
            return diskIndex.corpusFingerprint().equals(chromaFingerprint(collectionName));
        } catch (Exception e) {
            // Availability fallback only: this is explicitly not a freshness certificate.
            log.warn("FTS: fraîcheur '{}' invérifiable ({}) — snapshot disque dégradé", collectionName, e.getMessage());
            return true;
        }
    }

    /** Used by reconciliation: unavailable Chroma throws rather than reporting a false match. */
    public boolean matchesChroma(String collectionName) {
        try (var lease = acquireCollection(collectionName)) {
            BM25Index index = indices.get(collectionName);
            return index != null && index.corpusFingerprint().equals(chromaFingerprint(collectionName));
        }
    }

    private String chromaFingerprint(String collectionName) {
        String collectionId = chromaDbClient.getOrCreateCollection(collectionName);
        int expected = chromaDbClient.count(collectionId);
        CorpusFingerprint fingerprint = new CorpusFingerprint();
        int offset = 0;
        final int limit = 500;
        while (true) {
            Map<String, Object> page = chromaDbClient.getDocumentsPaged(collectionId, limit, offset);
            if (page == null || !(page.get("ids") instanceof List<?> ids)) {
                throw new IllegalStateException("Chroma fingerprint page missing ids");
            }
            List<?> texts = page.get("documents") instanceof List<?> values ? values : List.of();
            List<?> metas = page.get("metadatas") instanceof List<?> values ? values : List.of();
            if (texts.size() != ids.size() || metas.size() != ids.size()) {
                throw new IllegalStateException("Chroma fingerprint page misaligned");
            }
            for (int i = 0; i < ids.size(); i++) {
                if (!(ids.get(i) instanceof String id) || !(texts.get(i) instanceof String text)) {
                    throw new IllegalStateException("Chroma fingerprint document missing identity or text");
                }
                Map<?, ?> metadata = metas.get(i) instanceof Map<?, ?> m ? m : Map.of();
                Object source = metadata.get("sourceFile");
                Object sha = metadata.get("sha256");
                fingerprint.add(id, text, source instanceof String v ? v : "inconnu",
                        sha instanceof String v ? v : null, ContextualHeader.terms(stringMetadata(metadata)));
            }
            if (ids.size() < limit) break;
            offset += limit;
        }
        if (fingerprint.count() != expected || chromaDbClient.count(collectionId) != expected) {
            throw new IllegalStateException("Chroma changed during corpus fingerprint scan");
        }
        return fingerprint.value();
    }

    private static Map<String, String> stringMetadata(Map<?, ?> metadata) {
        Map<String, String> result = new java.util.HashMap<>();
        metadata.forEach((k, v) -> { if (k instanceof String key && v instanceof String value) result.put(key, value); });
        return result;
    }

    /** Publish only the authoritative snapshot plus mutations since this rebuild began. */
    private void mergeRebuilt(String collectionName, BM25Index rebuilt) {
        CollectionState state = state(collectionName);
        synchronized (state) {
            if (state.paginated && state.deletionDuringRebuild) {
                throw new IllegalStateException("FTS paginated snapshot changed by deletion; live index retained");
            }
            if (state.overflow) {
                throw new IllegalStateException("FTS rebuild mutation journal full; live index retained");
            }
            if (state.journal != null) state.journal.forEach(mutation -> mutation.accept(rebuilt));
            indices.put(collectionName, rebuilt);
            state.journal = null;
            dirtyIndices.add(collectionName);
        }
    }

    /** Index a batch of newly ingested chunks. */
    public void indexChunks(List<TextChunk> chunks, String collectionName) {
        if (chunks.isEmpty()) return;
        List<TextChunk> snapshot = chunks.stream().map(c -> new TextChunk(c.id(), c.text(), c.index(),
                c.sourceFile(), java.util.Collections.unmodifiableMap(new java.util.HashMap<>(c.metadata())))).toList();
        mutateIndex(collectionName, index -> {
            for (TextChunk chunk : snapshot) {
                index.add(chunk.id(), chunk.text(), chunk.sourceFile(), chunk.metadata().get("sha256"),
                        ContextualHeader.terms(chunk.metadata()));
            }
        }, true, snapshot.size());
    }

    public void removeBySource(String sourceFile, String collectionName) {
        mutateIndex(collectionName, index -> index.removeBySource(sourceFile), false, 1);
    }

    public void removeByDocument(String sha256, String collectionName) {
        mutateIndex(collectionName, index -> index.removeByDocument(sha256), false, 1);
    }

    public void removeLegacyBySource(String sourceFile, String collectionName) {
        mutateIndex(collectionName, index -> index.removeLegacyBySource(sourceFile), false, 1);
    }

    public void pruneStreamVersions(String sourceFile, String collectionName, String retainedIdentity) {
        mutateIndex(collectionName, index -> index.pruneStreamVersions(sourceFile, retainedIdentity), false, 1);
    }

    private void mutateIndex(String collectionName, java.util.function.Consumer<BM25Index> mutation,
                             boolean create, int weight) {
        try (var lease = acquireCollection(collectionName)) {
            CollectionState state = state(collectionName);
            synchronized (state) {
                BM25Index index = create ? indices.computeIfAbsent(collectionName, ignored -> new BM25Index())
                        : indices.get(collectionName);
                if (index != null) {
                    mutation.accept(index);
                    dirtyIndices.add(collectionName);
                }
                // Journal deletions even when no live index exists: the snapshot may contain the source.
                if (state.journal != null && !create) state.deletionDuringRebuild = true;
                if (state.journal != null && !state.overflow) {
                    if (weight > MAX_REBUILD_MUTATIONS - state.mutationCount) {
                        state.overflow = true;
                        state.journal.clear();
                    } else {
                        state.journal.add(mutation);
                        state.mutationCount += weight;
                    }
                }
            }
        }
        // Après la mutation : invalider avant laissait une requête remettre en cache l'ancien index.
        if (ragQueryCache != null) {
            ragQueryCache.invalidateCollection(collectionName);
        }
    }

    /**
     * Persiste les index modifiés depuis le dernier passage (voir {@link #dirtyIndices}).
     * Intervalle de 30 s : la sérialisation porte sur l'index COMPLET — à 5 s, une grosse
     * ingestion payait une réécriture intégrale quasi continue. Fenêtre de perte bornée à
     * 30 s (l'index se reconstruit de toute façon depuis ChromaDB s'il est absent/périmé),
     * et le {@code @PreDestroy} flushe à l'arrêt propre.
     */
    @Scheduled(fixedDelay = 30_000)
    public void flushDirtyIndices() {
        for (String collectionName : dirtyIndices) {
            if (dirtyIndices.remove(collectionName)) {
                BM25Index index = indices.get(collectionName);
                if (index != null) {
                    saveIndexToDisk(collectionName, index);
                }
            }
        }
    }

    @jakarta.annotation.PreDestroy
    void flushOnShutdown() {
        flushDirtyIndices();
    }

    private BM25Index loadIndexFromDisk(String collectionName) {
        Path file = INDEX_DIR.resolve(collectionName + ".bin");
        if (!Files.exists(file)) {
            return null;
        }
        try (ObjectInputStream ois = new ObjectInputStream(Files.newInputStream(file))) {
            ois.setObjectInputFilter(FTS_INDEX_FILTER);
            return (BM25Index) ois.readObject();
        } catch (Exception e) {
            log.warn("FTS: failed to deserialize index for '{}' from disk, rebuilding: {}", collectionName, e.getMessage());
            return null;
        }
    }

    private void saveIndexToDisk(String collectionName, BM25Index index) {
        try {
            writeAtomically(INDEX_DIR.resolve(collectionName + ".bin"), out -> {
                try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
                    oos.writeObject(index);
                }
            });
        } catch (Exception e) {
            log.warn("FTS: failed to serialize index for '{}' to disk: {}", collectionName, e.getMessage());
        }
    }

    /** Écriture d'un flux, qui peut lever {@link IOException}. */
    @FunctionalInterface
    interface StreamWriter {
        void write(java.io.OutputStream out) throws IOException;
    }

    /**
     * Écrit dans un fichier temporaire voisin puis le renomme sur la cible. Un arrêt brutal pendant
     * l'écriture laisse l'ancien fichier intact : écrit en place, il était tronqué, et le démarrage
     * suivant devait reconstruire tout l'index depuis ChromaDB. En cas d'échec, le temporaire est supprimé.
     */
    static void writeAtomically(Path target, StreamWriter writer) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, target.getFileName() + ".", ".tmp");
        try {
            try (java.io.OutputStream out = Files.newOutputStream(tmp)) {
                writer.write(out);
            }
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * BM25 search within a collection.
     *
     * @param query          the query text
     * @param collectionName the collection to search in
     * @param topN           maximum results to return
     * @return scored docs sorted by BM25 score descending; empty list if index absent or query fails
     */
    public List<BM25Index.ScoredDoc> search(String query, String collectionName, int topN) {
        return search(query, collectionName, topN, null);
    }

    /** Recherche BM25 restreinte aux documents acceptés (empreinte sha256 nullable, source). */
    public List<BM25Index.ScoredDoc> search(String query, String collectionName, int topN,
                                            java.util.function.BiPredicate<String, String> accept) {
        try (var lease = acquireCollection(collectionName)) {
            BM25Index index = indices.get(collectionName);
            if (index == null || index.size() == 0) {
                log.debug("FTS: no index for '{}', returning empty BM25 results", collectionName);
                return List.of();
            }
            java.util.function.BiPredicate<String, String> effective = accept;
            java.util.concurrent.atomic.AtomicInteger visibilityFilteredOut = new java.util.concurrent.atomic.AtomicInteger();
            if (streamVersionVisibility != null) {
                java.util.function.BiPredicate<String, String> snap = streamVersionVisibility.snapshot(collectionName);
                if (snap == null) snap = streamVersionVisibility.snapshot();
                if (snap != null) {
                    java.util.function.BiPredicate<String, String> published = snap;
                    effective = (sha, source) -> {
                        if (accept != null && !accept.test(sha, source)) return false;
                        boolean ok = published.test(sha, source);
                        if (!ok) visibilityFilteredOut.incrementAndGet();
                        return ok;
                    };
                }
            }
            List<BM25Index.ScoredDoc> results = index.search(query, topN, effective);
            if (results.size() < topN && visibilityFilteredOut.get() > 0) {
                log.warn("BM25 visibility/archive filter prevented reaching requested topN for '{}' ({}/{} returned, {} excluded)",
                        collectionName, results.size(), topN, visibilityFilteredOut.get());
            }
            return results;
        }
    }

    /** Returns the number of indexed documents for a collection (for diagnostics). */
    public int indexedCount(String collectionName) {
        BM25Index index = indices.get(collectionName);
        return index != null ? index.size() : 0;
    }

    /**
     * Returns the FTS status for the given collection.
     * Used by {@code GET /api/status/fts}.
     */
    public FtsStatus getStatus(String collectionName) {
        BM25Index index = indices.get(collectionName);
        int count = index != null ? index.size() : 0;
        return new FtsStatus(count > 0, count, collectionName);
    }

    /**
     * Returns an aggregate status across all indexed collections.
     * Used when no specific collection is requested.
     */
    public FtsStatus getAggregatedStatus() {
        int total = indices.values().stream().mapToInt(BM25Index::size).sum();
        String collections = String.join(", ", indices.keySet());
        return new FtsStatus(total > 0, total, collections.isBlank() ? "(none)" : collections);
    }

    /** FTS index status snapshot. */
    public record FtsStatus(boolean ready, int indexedChunks, String collections) {}
}
