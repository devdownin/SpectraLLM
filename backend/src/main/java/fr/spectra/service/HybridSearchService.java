package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Hybrid search: combines dense vector search with BM25 full-text search
 * via Reciprocal Rank Fusion (RRF).
 *
 * <p>RRF formula (k=60): score(d) = w_v / (k + rank_v) + w_bm25 / (k + rank_bm25)
 * <p>Active only when {@code spectra.hybrid-search.enabled=true}.
 */
@Service
@ConditionalOnProperty(prefix = "spectra.hybrid-search", name = "enabled", havingValue = "true")
public class HybridSearchService {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchService.class);
    private static final int RRF_K = 60;

    private final ChromaDbClient chromaDbClient;
    private final FtsService ftsService;
    private final SpectraProperties props;

    // Pool dédié (démon, borné) : les tâches font des appels bloquants (.block()) ; les
    // exécuter sur le ForkJoinPool.commonPool() le saturerait et gèlerait tout le JVM.
    private final java.util.concurrent.ExecutorService searchExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(
                    Math.max(2, Runtime.getRuntime().availableProcessors()),
                    r -> {
                        Thread t = new Thread(r, "hybrid-search");
                        t.setDaemon(true);
                        return t;
                    });

    @PreDestroy
    void shutdown() {
        searchExecutor.shutdownNow();
    }

    private MeterRegistry retrievalMeters;

    @Autowired(required = false)
    void setRetrievalMeters(MeterRegistry registry) {
        this.retrievalMeters = registry;
    }

    public HybridSearchService(ChromaDbClient chromaDbClient,
                                FtsService ftsService,
                                SpectraProperties props) {
        this.chromaDbClient = chromaDbClient;
        this.ftsService = ftsService;
        this.props = props;
    }

    /**
     * A document candidate after RRF fusion.
     */
    public record HybridChunk(
            String id,
            String text,
            String sourceFile,
            double vectorDistance,  // cosine distance from ChromaDB (1.0 if BM25-only)
            float  bm25Score,       // raw BM25 score (0f if vector-only)
            double rrfScore,        // combined RRF score (higher = more relevant)
            Map<String, String> metadata  // métadonnées ChromaDB complètes (chunkIndex, sha256, title…)
    ) {
        public HybridChunk(String id, String text, String sourceFile, double vectorDistance,
                           float bm25Score, double rrfScore) {
            this(id, text, sourceFile, vectorDistance, bm25Score, rrfScore, Map.of("sourceFile", sourceFile));
        }
    }

    /** BM25-only retrieval when query embeddings are unavailable; no vector request is made. */
    public List<HybridChunk> searchLexical(String question, String collectionName, int topCandidates) {
        return searchLexical(question, collectionName, topCandidates, RetrievalFilterResolver.ResolvedFilter.NONE);
    }

    public List<HybridChunk> searchLexical(String question, String collectionName, int topCandidates,
                                           RetrievalFilterResolver.ResolvedFilter filter) {
        return search(question, null, null, collectionName, topCandidates, filter);
    }

    /**
     * Run hybrid search and return up to {@code topCandidates} results sorted by RRF score desc.
     *
     * @param question       user query text
     * @param queryEmbedding query vector (for ChromaDB)
     * @param collectionId   ChromaDB collection ID
     * @param collectionName ChromaDB collection name (for FTS index lookup)
     * @param topCandidates  max results to return
     */
    public List<HybridChunk> search(String question,
                                    List<Float> queryEmbedding,
                                    String collectionId,
                                    String collectionName,
                                    int topCandidates) {
        return search(question, queryEmbedding, collectionId, collectionName, topCandidates,
                RetrievalFilterResolver.ResolvedFilter.NONE);
    }

    /** Recherche hybride restreinte par un filtre de documents, appliqué des deux côtés avant la fusion. */
    @SuppressWarnings("unchecked")
    public List<HybridChunk> search(String question,
                                    List<Float> queryEmbedding,
                                    String collectionId,
                                    String collectionName,
                                    int topCandidates,
                                    RetrievalFilterResolver.ResolvedFilter filter) {
        RetrievalFilterResolver.ResolvedFilter docs = filter != null ? filter : RetrievalFilterResolver.ResolvedFilter.NONE;
        boolean nativeFusion = queryEmbedding != null && nativeFusionEnabled();
        if (nativeFusion) {
            var nativeResult = chromaDbClient.queryNativeHybrid(collectionId, question, queryEmbedding, topCandidates, docs);
            if (retrievalMeters != null) {
                retrievalMeters.counter("spectra.retrieval.qdrant.hybrid", "outcome",
                        nativeResult.isPresent() ? "used" : "fallback").increment();
            }
            if (nativeResult.isPresent()) return nativeResult.get();
        }
        // --- Run both searches in parallel, chaque source dégradant indépendamment ---
        // Si le vector store échoue, on garde les résultats BM25 (et inversement) plutôt
        // que de tout perdre — c'est précisément l'intérêt d'une recherche hybride.
        CompletableFuture<Map<String, Object>> vectorFuture = queryEmbedding == null
                ? CompletableFuture.completedFuture(null) : CompletableFuture
                .supplyAsync(() -> FilteredVectorSearch.query(chromaDbClient, collectionId,
                        queryEmbedding, topCandidates, docs, nativeFusion), searchExecutor)
                .exceptionally(ex -> {
                    log.warn("Hybrid search: requête vectorielle échouée, dégradation BM25-only: {}", ex.getMessage());
                    return null;
                });

        return fuse(question, collectionId, collectionName, topCandidates, docs, vectorFuture, queryEmbedding == null);
    }

    /** La fusion (et donc le bonus GED natif, s'il est activé) est confiée à Qdrant. */
    boolean nativeFusionEnabled() {
        return chromaDbClient.nativeHybridEnabled()
                && (props.hybridSearch() == null || props.hybridSearch().effectiveBm25Weight() == 1f);
    }

    List<HybridChunk> searchWithDenseResult(String question, String collectionId, String collectionName,
                                           int topCandidates, RetrievalFilterResolver.ResolvedFilter filter,
                                           Map<String, Object> vectorResult) {
        return fuse(question, collectionId, collectionName, topCandidates, filter,
                CompletableFuture.completedFuture(vectorResult), false);
    }

    private List<HybridChunk> fuse(String question, String collectionId, String collectionName, int topCandidates,
                                   RetrievalFilterResolver.ResolvedFilter docs,
                                   CompletableFuture<Map<String, Object>> vectorFuture, boolean missingEmbedding) {
        SpectraProperties.HybridSearchProperties hybridProps =
                props.hybridSearch() != null ? props.hybridSearch()
                        : new SpectraProperties.HybridSearchProperties(true, 20, 1.0f);

        // La profondeur lexicale suit le nombre de candidats demandés : avec top-bm25 fixe (20), une
        // requête à 50 candidats n'élargissait que la branche vectorielle, et la fusion RRF comparait
        // 50 rangs denses à 20 rangs lexicaux. Sans effet aux réglages par défaut (20 candidats).
        int topBm25 = Math.max(hybridProps.effectiveTopBm25(), topCandidates);
        float bm25Weight = hybridProps.effectiveBm25Weight();
        float vecWeight = 1.0f;  // vector weight always 1

        CompletableFuture<List<BM25Index.ScoredDoc>> bm25Future = CompletableFuture
                .supplyAsync(() -> docs.active()
                        ? ftsService.search(question, collectionName, topBm25, docs::accepts)
                        : ftsService.search(question, collectionName, topBm25), searchExecutor)
                .exceptionally(ex -> {
                    log.warn("Hybrid search: requête BM25 échouée, dégradation vector-only: {}", ex.getMessage());
                    return List.of();
                });

        Map<String, Object> vectorResult;
        List<BM25Index.ScoredDoc> bm25Results;
        try {
            vectorResult = vectorFuture.get();
            bm25Results  = bm25Future.get();
        } catch (Exception e) {
            log.warn("Hybrid search interrompue: {}", e.getMessage());
            vectorResult = null;
            bm25Results  = List.of();
        }
        if (bm25Results  == null) bm25Results  = List.of();

        // Normalize optional fields together before ranking, preserving document alignment.
        ChromaQueryResult vector = ChromaQueryResult.from(vectorResult);
        List<String> vecDocs = vector.documents();
        if (retrievalMeters != null && vecDocs.isEmpty() && !bm25Results.isEmpty()) {
            String reason = missingEmbedding ? "no_embedding" : vectorResult == null ? "dense_error" : "dense_empty";
            retrievalMeters.counter("spectra.retrieval.bm25.only", "reason", reason).increment();
        }
        List<Map<String, String>> vecMetas = vector.metadatas();
        List<Double> vecDists = vector.distances();
        List<String> vecIds = vector.ids();

        // Build map: chunkId → vector rank (1-indexed)
        Map<String, Integer>  vecRankByid = new LinkedHashMap<>();
        Map<String, Double>   vecDistById = new LinkedHashMap<>();
        Map<String, String>   vecTextById = new LinkedHashMap<>();
        Map<String, String>   vecSrcById  = new LinkedHashMap<>();
        Map<String, Map<String, String>> vecMetaById = new LinkedHashMap<>();

        for (int i = 0; i < vecDocs.size(); i++) {
            String id = i < vecIds.size() ? vecIds.get(i) : ("__vec_" + i);
            vecRankByid.put(id, i + 1);
            // Réponse Chroma potentiellement plus courte que vecDocs : borner chaque accès.
            vecDistById.put(id, vecDists.get(i));
            vecTextById.put(id, vecDocs.get(i));
            String src = i < vecMetas.size() && vecMetas.get(i) != null
                    ? vecMetas.get(i).getOrDefault("sourceFile", "inconnu")
                    : "inconnu";
            vecSrcById.put(id, src);
            if (i < vecMetas.size() && vecMetas.get(i) != null) vecMetaById.put(id, vecMetas.get(i));
        }

        // Build map: chunkId → BM25 rank (1-indexed)
        Map<String, Integer> bm25RankById  = new LinkedHashMap<>();
        Map<String, Float>   bm25ScoreById = new LinkedHashMap<>();
        for (int i = 0; i < bm25Results.size(); i++) {
            BM25Index.ScoredDoc doc = bm25Results.get(i);
            bm25RankById.put(doc.id(), i + 1);
            bm25ScoreById.put(doc.id(), doc.score());
        }

        // --- RRF fusion ---
        Set<String> allIds = new LinkedHashSet<>();
        allIds.addAll(vecRankByid.keySet());
        allIds.addAll(bm25RankById.keySet());

        Map<String, Double> rrfScores = new LinkedHashMap<>();
        for (String id : allIds) {
            double rrfScore = 0.0;
            Integer vr = vecRankByid.get(id);
            if (vr != null) rrfScore += vecWeight / (RRF_K + vr);
            Integer br = bm25RankById.get(id);
            if (br != null) rrfScore += bm25Weight / (RRF_K + br);
            rrfScores.put(id, rrfScore);
        }

        // --- Build output sorted by RRF score ---
        // Prepare BM25-only doc details (text/source from FTS index)
        Map<String, BM25Index.ScoredDoc> bm25DocById = bm25Results.stream()
                .collect(Collectors.toMap(BM25Index.ScoredDoc::id, d -> d));

        List<String> topIds = rrfScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topCandidates)
                .map(Map.Entry::getKey)
                .toList();
        Map<String, Map<String, String>> bm25OnlyMetas = bm25OnlyMetadatas(topIds, vecMetaById, collectionId);

        List<HybridChunk> results = topIds.stream()
                .map(id -> Map.entry(id, rrfScores.get(id)))
                .map(e -> {
                    String id = e.getKey();
                    double rrf = e.getValue();
                    String text    = vecTextById.containsKey(id) ? vecTextById.get(id)
                            : (bm25DocById.containsKey(id) ? bm25DocById.get(id).text() : "");
                    String src     = vecSrcById.containsKey(id)  ? vecSrcById.get(id)
                            : (bm25DocById.containsKey(id) ? bm25DocById.get(id).sourceFile() : "inconnu");
                    double dist    = vecDistById.getOrDefault(id, 1.0);
                    float  bm25Sc  = bm25ScoreById.getOrDefault(id, 0f);
                    Map<String, String> meta = vecMetaById.getOrDefault(id,
                            bm25OnlyMetas.getOrDefault(id, Map.of("sourceFile", src)));
                    return new HybridChunk(id, text, src, dist, bm25Sc, rrf, meta);
                })
                .toList();

        // Appartenance réelle à chaque source (et non heuristique sur score/distance).
        int vecOnly  = (int) results.stream().filter(c -> !bm25RankById.containsKey(c.id())).count();
        int bm25Only = (int) results.stream().filter(c -> !vecRankByid.containsKey(c.id())).count();
        int both     = results.size() - vecOnly - bm25Only;
        log.info("Hybrid search: {} results (vec-only={}, bm25-only={}, both={})",
                results.size(), vecOnly, bm25Only, both);

        return results;
    }

    /**
     * Métadonnées des résultats issus du BM25 seul : l'index lexical ne garde que la source, et
     * l'expansion aux voisins comme les en-têtes de citation ont besoin de {@code chunkIndex} et
     * de l'identité du document. Un seul aller-retour ChromaDB ; en cas d'échec, la source suffit.
     */
    private Map<String, Map<String, String>> bm25OnlyMetadatas(List<String> ids,
                                                               Map<String, Map<String, String>> known,
                                                               String collectionId) {
        List<String> missing = ids.stream().filter(id -> !known.containsKey(id)).toList();
        if (missing.isEmpty() || collectionId == null) return Map.of();
        try {
            return chromaDbClient.getMetadatasByIds(collectionId, missing);
        } catch (Exception e) {
            log.debug("Hybrid search: métadonnées BM25-only indisponibles ({})", e.getMessage());
            return Map.of();
        }
    }
}
