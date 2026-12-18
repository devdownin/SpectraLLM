package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.dto.ServiceStatus;
import fr.spectra.model.TextChunk;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Client ChromaDB — la base vectorielle qui rend la recherche sémantique possible.
 *
 * <p><b>Idée clé.</b> Chaque chunk de document est stocké non pas comme du texte, mais comme
 * un <i>embedding</i> : un vecteur de plusieurs centaines de dimensions où la <i>proximité
 * géométrique</i> reflète la <i>proximité de sens</i>. Chercher devient alors un calcul de
 * distance : on encode la question dans le même espace, et ChromaDB renvoie les vecteurs les
 * plus proches via un index ANN (HNSW). On retrouve ainsi des passages pertinents même quand
 * ils ne partagent <b>aucun mot</b> avec la question — ce qu'une recherche par mots-clés
 * (BM25) ne sait pas faire.</p>
 *
 * <p><b>Pourquoi le cosinus.</b> Les collections sont créées avec une configuration HNSW
 * explicite ({@code space=cosine}) plutôt que la distance L2 par défaut. Les embeddings de
 * llama.cpp étant normalisés, la similarité cosinus donne des scores interprétables sur
 * {@code [0,1]} — exploités pour afficher un score par source et pour le re-ranking.
 * <b>Attention :</b> l'espace de distance est figé à la création de la collection ; basculer
 * une collection existante en cosinus impose une ré-ingestion. La création est rendue robuste
 * à la version de ChromaDB (API 1.x → repli métadonnées {@code hnsw:*} → création simple).</p>
 *
 * <p><b>Cohérence embedding ↔ index.</b> Les vecteurs d'une collection ne sont comparables
 * qu'entre eux : changer de modèle d'embedding sans ré-ingérer rend silencieusement le RAG
 * inutilisable (les distances n'ont plus de sens). Chaque collection est donc estampillée à
 * sa création avec le modèle d'embedding actif ({@code spectra:embedding-model}) et chaque
 * accès vérifie que le modèle actif correspond toujours à l'estampille — sinon
 * {@link EmbeddingModelMismatchException} est levée avec la marche à suivre (réindexation).
 * Les collections créées avant cette protection (sans estampille) restent accessibles avec
 * un simple avertissement.</p>
 *
 * <p><b>Note d'implémentation.</b> Toutes les requêtes passent par l'API v2 :
 * {@code /api/v2/tenants/{tenant}/databases/{database}/collections/…}.
 * L'API v1 ({@code /api/v1/}) a été supprimée (HTTP 410) à partir de ChromaDB 1.x.</p>
 */
@Service
public class ChromaDbClient {

    private static final Logger log = LoggerFactory.getLogger(ChromaDbClient.class);

    /** Clé de métadonnée portant le modèle d'embedding qui a indexé la collection. */
    public static final String EMBEDDING_MODEL_METADATA_KEY = "spectra:embedding-model";
    /** Clé de métadonnée portant le schéma de préfixes d'instruction ({@link EmbeddingPromptScheme}). */
    public static final String EMBEDDING_PROMPTS_METADATA_KEY = "spectra:embedding-prompts";
    /** Clé de métadonnée portant la version de construction du texte embeddé ({@link EmbeddingContract#TEXT_VERSION}). */
    public static final String EMBEDDING_TEXT_VERSION_METADATA_KEY = "spectra:embedding-text-version";

    // Timeouts adaptés à chaque opération
    private static final Duration TIMEOUT_DEFAULT  = Duration.ofSeconds(10);
    private static final Duration TIMEOUT_ADD      = Duration.ofSeconds(60);
    private static final Duration TIMEOUT_QUERY    = Duration.ofSeconds(15);
    private static final Duration TIMEOUT_BULK_GET = Duration.ofSeconds(30);

    // ChromaDB : 3-63 chars, alphanumeric + . _ -, sans double tiret, sans . en début/fin
    private static final Pattern COLLECTION_NAME_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,61}[a-zA-Z0-9]$");

    private static final String TENANT   = "default_tenant";
    private static final String DATABASE = "default_database";

    private static final String COLLECTIONS_BASE =
            "/api/v2/tenants/" + TENANT + "/databases/" + DATABASE + "/collections";

    private final WebClient webClient;
    private final SpectraProperties.ChromaDbProperties props;
    /** Fenêtre par requête servie par llm-embed, en tokens du modèle. */
    private final int serverMaxInputTokens;
    private final ModelRegistryService modelRegistry;

    // P1 — Cache name → (id, estampille embedding) pour éviter un POST ChromaDB à chaque appel
    private final ConcurrentHashMap<String, CollectionRef> collectionCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> collectionNamesById = new ConcurrentHashMap<>();
    private RagQueryCache ragQueryCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRagQueryCache(RagQueryCache ragQueryCache) {
        this.ragQueryCache = ragQueryCache;
    }

    private void invalidateCacheForCollectionId(String collectionId) {
        if (ragQueryCache != null) {
            ragQueryCache.invalidateCollection(collectionNameForId(collectionId));
        }
    }

    private String collectionNameForId(String collectionId) {
        if (collectionId == null) return null;
        String cached = collectionNamesById.get(collectionId);
        if (cached != null) return cached;
        for (Map.Entry<String, CollectionRef> e : collectionCache.entrySet()) {
            if (collectionId.equals(e.getValue().id())) {
                collectionNamesById.put(collectionId, e.getKey());
                return e.getKey();
            }
        }
        return null;
    }
    // Collections legacy (sans estampille) déjà signalées, pour ne logger l'avertissement qu'une fois
    private final java.util.Set<String> warnedUnstamped = ConcurrentHashMap.newKeySet();
    // Collections indexées sous un contrat d'embedding antérieur au contrat courant, déjà signalées
    private final java.util.Set<String> warnedPromptScheme = ConcurrentHashMap.newKeySet();

    private CollectionMaintenanceGuard maintenance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollectionMaintenanceGuard(CollectionMaintenanceGuard maintenance) {
        this.maintenance = maintenance;
        collectionCache.forEach((name, ref) -> maintenance.register(name, ref.id()));
    }

    private CollectionMaintenanceGuard.Lease leaseName(String name) {
        return maintenance != null ? maintenance.acquire(name) : CollectionMaintenanceGuard.Lease.NONE;
    }

    private CollectionMaintenanceGuard.Lease leaseId(String id) {
        return maintenance != null ? maintenance.acquireId(id) : CollectionMaintenanceGuard.Lease.NONE;
    }

    public String beginReindex(String name) {
        String id = resolveCollectionIdUnchecked(name);
        if (maintenance != null) maintenance.begin(name, id);
        if (qdrant != null) qdrant.beginRebuild(id);
        return id;
    }

    public void completeReindex(String name) {
        if (maintenance != null) maintenance.complete(name);
    }

    private QdrantStore qdrant;
    private QdrantRetrievalPilot qdrantPilot;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQdrantStore(QdrantStore store) {
        this.qdrant = store;
    }

    String vectorEngine() {
        return qdrant != null ? "qdrant" : "chroma";
    }

    /** Indique si Qdrant applique les signaux de classement GED nativement via Formula Queries. */
    public boolean qdrantFormulaRankingEnabled() {
        return qdrant != null && qdrant.formulaRankingEnabled();
    }

    private fr.spectra.persistence.IngestedFileRepository ingestedFiles;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIngestedFiles(fr.spectra.persistence.IngestedFileRepository ingestedFiles) {
        this.ingestedFiles = ingestedFiles;
    }

    /**
     * Synchronise les signaux métier GED dans le payload Qdrant des chunks du document et invalide
     * le cache de récupération de la collection. Une erreur remonte à l'appelant.
     */
    public void syncRankingPayload(String collectionName, String sha256, Boolean currentVersion,
                                   String approvalStatus, java.time.LocalDate effectiveDate) {
        if (sha256 == null || sha256.isBlank()) return;
        syncRankingPayload(collectionName, List.of(sha256),
                QdrantStore.RankingSignals.of(currentVersion, approvalStatus, effectiveDate));
    }

    /** Même écriture pour plusieurs documents de mêmes signaux ; sans collection : celle par défaut. */
    void syncRankingPayload(String collectionName, List<String> shas, QdrantStore.RankingSignals signals) {
        if (qdrant == null || shas.isEmpty()) return;
        String name = collectionName != null && !collectionName.isBlank() ? collectionName
                : props != null ? props.effectiveCollection() : "spectra_documents";
        qdrant.setRankingPayload(name, shas, signals);
        if (ragQueryCache != null) ragQueryCache.invalidateCollection(name);
    }

    /** Signaux GED des documents déjà connus : un chunk ré-ingéré les perdait jusqu'à la saisie suivante. */
    private Map<String, QdrantStore.RankingSignals> rankingSignals(List<Map<String, String>> metadatas) {
        if (ingestedFiles == null) return Map.of();
        List<String> shas = metadatas.stream().map(m -> m.get("sha256"))
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (shas.isEmpty()) return Map.of();
        Map<String, QdrantStore.RankingSignals> known = new java.util.HashMap<>();
        for (var doc : ingestedFiles.findAllById(shas)) {
            known.put(doc.getSha256(), QdrantStore.RankingSignals.of(doc.getCurrentVersion(),
                    doc.getApprovalStatus() != null ? doc.getApprovalStatus().name() : null, doc.getEffectiveDate()));
        }
        return known;
    }

    private MeterRegistry retrievalMeters;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRetrievalMeters(MeterRegistry registry) {
        this.retrievalMeters = registry;
    }

    void recordDenseSearch(String engine, String outcome) {
        if (retrievalMeters != null) {
            retrievalMeters.counter("spectra.retrieval.dense", "engine", engine, "outcome", outcome).increment();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQdrantRetrievalPilot(QdrantRetrievalPilot pilot) {
        this.qdrantPilot = pilot;
    }

    Optional<Map<String, Object>> queryPilot(String collectionId, List<Float> embedding, int topN,
                                             RetrievalFilterResolver.ResolvedFilter filter) {
        if (qdrant != null || qdrantPilot == null || !qdrantPilot.serves(collectionId)) return Optional.empty();
        try (var collectionLease = leaseId(collectionId)) {
            var result = qdrantPilot.query(embedding, topN, filter);
            recordDenseSearch("qdrant", "success");
            return Optional.of(result);
        } catch (RuntimeException e) {
            recordDenseSearch("qdrant", "error");
            throw e;
        }
    }

    private StreamVersionVisibility streamVersionVisibility;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStreamVersionVisibility(StreamVersionVisibility visibility) {
        this.streamVersionVisibility = visibility;
    }

    private boolean visible(Map<?, ?> metadata) {
        return streamVersionVisibility == null || streamVersionVisibility.accepts(
                metadata.get("sha256") instanceof String sha ? sha : null,
                metadata.get("sourceFile") instanceof String source ? source : null);
    }

    /** Preserve alignment while hiding staged/deleted Kafka revisions and ARCHIVED GED docs at serving boundaries. */
    private Map<String, Object> visibleRows(Map<String, Object> raw, boolean nested) {
        return visibleRows(raw, nested, null);
    }

    private Map<String, Object> visibleRows(Map<String, Object> raw, boolean nested, String collectionName) {
        if (streamVersionVisibility == null || raw == null) return raw;
        Map<String, Object> result = new java.util.LinkedHashMap<>(raw);
        Object metasValue = raw.get("metadatas");
        if (!(metasValue instanceof List<?> rows)) return raw;
        List<?> metas = nested ? (!rows.isEmpty() && rows.getFirst() instanceof List<?> row ? row : List.of()) : rows;
        java.util.function.BiPredicate<String, String> accepts = streamVersionVisibility.snapshot(collectionName);
        if (accepts == null) accepts = streamVersionVisibility.snapshot();
        if (accepts == null) return raw;
        List<Integer> keep = new java.util.ArrayList<>();
        for (int i = 0; i < metas.size(); i++) {
            if (metas.get(i) instanceof Map<?, ?> meta && accepts.test(
                    meta.get("sha256") instanceof String sha ? sha : null,
                    meta.get("sourceFile") instanceof String source ? source : null)) keep.add(i);
        }
        for (String key : List.of("ids", "documents", "metadatas", "distances", "embeddings")) {
            if (!(raw.get(key) instanceof List<?> values)) continue;
            List<?> data = nested ? (!values.isEmpty() && values.getFirst() instanceof List<?> row ? row : List.of()) : values;
            List<Object> retained = new java.util.ArrayList<>();
            for (int index : keep) if (index < data.size()) retained.add(data.get(index));
            result.put(key, nested ? List.of(retained) : retained);
        }
        return result;
    }

    public ChromaDbClient(@Qualifier("chromaDbWebClient") WebClient webClient,
                          SpectraProperties properties,
                          ModelRegistryService modelRegistry) {
        this.webClient = webClient;
        this.props = properties.chromadb();
        this.serverMaxInputTokens = properties.llm() != null && properties.llm().embedding() != null
                ? properties.llm().embedding().effectiveMaxInputTokens()
                : EmbeddingContract.DEFAULT_SERVER_MAX_INPUT_TOKENS;
        this.modelRegistry = modelRegistry;
    }

    private String vectorUrl() {
        return qdrant == null ? props.baseUrl() : qdrant.baseUrl();
    }

    public ServiceStatus checkHealth() {
        long start = System.currentTimeMillis();
        try {
            if (qdrant != null) qdrant.ready();
            else webClient.get()
                    .uri("/api/v2/heartbeat")
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(TIMEOUT_DEFAULT);
            long elapsed = System.currentTimeMillis() - start;
            return new ServiceStatus(qdrant == null ? "chromadb" : "qdrant", vectorUrl(), true, "ok", elapsed, Map.of());
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("{} indisponible: {}", vectorEngine(), e.getMessage());
            return ServiceStatus.unavailable(qdrant == null ? "chromadb" : "qdrant", vectorUrl(), elapsed);
        }
    }

    /**
     * Crée une collection si elle n'existe pas et retourne son ID.
     * L'ID est mis en cache pour éviter un aller-retour réseau à chaque appel.
     */
    @CircuitBreaker(name = "chroma", fallbackMethod = "getOrCreateCollectionFallback")
    @Retry(name = "chroma")
    public String getOrCreateCollection(String name) {
        validateCollectionName(name);
        try (var collectionLease = leaseName(name)) {

            // P1 — Cache hit (la cohérence embedding est revérifiée à CHAQUE appel :
            // le modèle actif peut changer à chaud via le registre)
            CollectionRef ref = collectionCache.get(name);
            if (ref == null) {
                // Création avec espace cosinus + réglages HNSW (sinon ChromaDB applique L2
                // par défaut) :
                //  - space=cosine : convention RAG, scores de similarité interprétables [0,1]
                //    (les vecteurs de llama.cpp /v1/embeddings sont normalisés)
                //  - ef_search relevé : meilleur recall qu'avec le défaut (~10), un reranker
                //    affine ensuite le top-K
                //  - ef_construction relevé : index plus précis à la construction
                // Le SCHÉMA de configuration dépend de la version de ChromaDB : on tente
                // l'API 1.x (configuration.hnsw), puis on retombe sur les métadonnées
                // hnsw:* (versions plus anciennes), enfin sur une création simple — afin
                // que le cosinus soit appliqué quelle que soit la version sans jamais
                // casser la création.
                // NB : l'espace de distance est figé à la création ; une collection déjà
                // existante conserve sa configuration (get_or_create ne la modifie pas) —
                // l'estampille embedding retournée est donc celle de la création d'origine.
                ref = createCollectionWithCosine(name);
                collectionCache.put(name, ref);
            }

            verifyEmbeddingModel(name, ref.embeddingModel());
            warnIfContractOutdated(name, ref);
            if (maintenance != null) maintenance.register(name, ref.id());
            return ref.id();
        }
    }

    /**
     * Contrat d'embedding de la collection (cf. {@link EmbeddingContract}) : préfixes et version
     * de texte estampillés — à suivre pour rester dans le même espace —, fenêtre d'entrée du
     * modèle. {@code null} si la collection n'a pas encore été résolue par
     * {@link #getOrCreateCollection}.
     */
    public EmbeddingContract embeddingContract(String collectionName) {
        CollectionRef ref = collectionName != null ? collectionCache.get(collectionName) : null;
        return ref != null ? contractOf(ref) : null;
    }

    private void warnIfContractOutdated(String name, CollectionRef ref) {
        String active = activeEmbeddingModel();
        EmbeddingContract contract = contractOf(ref);
        if (!contract.isCurrentFor(active) && warnedPromptScheme.add(name)) {
            log.warn("Collection '{}' indexée sous le contrat d'embedding {} alors que le contrat courant de '{}' "
                    + "est {} : le contrat de la collection est conservé (cohérence), mais le rappel est "
                    + "sous-optimal. Ré-indexez-la (POST /api/config/embedding-consistency/reindex).",
                    name, contract.label(), active, EmbeddingContract.current(active, serverMaxInputTokens).label());
        }
    }

    private String activeEmbeddingModel() {
        return modelRegistry != null ? modelRegistry.getActiveEmbeddingModel() : null;
    }

    private EmbeddingContract contractOf(CollectionRef ref) {
        String model = ref.embeddingModel() != null && !ref.embeddingModel().isBlank()
                ? ref.embeddingModel() : activeEmbeddingModel();
        return contractOf(model, ref.promptScheme(), ref.textVersion(), serverMaxInputTokens);
    }

    /**
     * Contrat d'une collection à partir de ses estampilles. La fenêtre vient du MODÈLE, non des
     * préfixes estampillés : une collection historique sans préfixes reste soumise à la limite
     * de son modèle.
     */
    static EmbeddingContract contractOf(String model, EmbeddingPromptScheme prompts, int textVersion,
                                        int serverMaxInputTokens) {
        int maxInput = Math.min(EmbeddingPromptScheme.detect(model).maxInputTokens(), serverMaxInputTokens);
        return new EmbeddingContract(model, prompts, textVersion, maxInput);
    }

    /** Version de texte estampillée ; absente = collection antérieure à l'estampille. */
    static int textVersionOf(Object stamp) {
        if (stamp == null) return EmbeddingContract.LEGACY_TEXT_VERSION;
        try {
            return Integer.parseInt(stamp.toString().trim());
        } catch (NumberFormatException e) {
            return EmbeddingContract.LEGACY_TEXT_VERSION;
        }
    }

    /**
     * Vérifie que le modèle d'embedding actif correspond à celui qui a indexé la collection.
     * Bloque lecture ET écriture : interroger un index avec des vecteurs d'un autre modèle
     * renvoie des résultats aléatoires, et y écrire le corrompt définitivement.
     */
    private void verifyEmbeddingModel(String name, String stampedModel) {
        String active = modelRegistry != null ? modelRegistry.getActiveEmbeddingModel() : null;

        if (stampedModel == null || stampedModel.isBlank()) {
            // Collection créée avant l'estampillage : impossible de vérifier, on signale une fois.
            if (warnedUnstamped.add(name)) {
                log.warn("Collection '{}' sans estampille de modèle d'embedding (créée avant cette "
                        + "protection). Impossible de vérifier la cohérence avec le modèle actif '{}' — "
                        + "en cas de doute, ré-ingérez la collection.", name, active);
            }
            return;
        }
        if (active == null || active.isBlank() || active.equals(stampedModel)) {
            return;
        }
        throw new EmbeddingModelMismatchException(
                "La collection '" + name + "' a été indexée avec le modèle d'embedding '" + stampedModel
                + "' mais le modèle actif est '" + active + "'. Les vecteurs ne sont pas comparables : "
                + "réactivez '" + stampedModel + "' ou ré-ingérez la collection avec le nouveau modèle.");
    }

    /** Crée la collection en cosinus selon plusieurs schémas, du plus récent au plus ancien. */
    private CollectionRef createCollectionWithCosine(String name) {
        // Estampille systématiquement le modèle d'embedding actif ; pour une collection
        // déjà existante, get_or_create ignore ces métadonnées et renvoie l'estampille d'origine.
        Map<String, Object> stamp = embeddingStamp();
        if (qdrant != null) {
            var response = qdrant.resolve(name, stamp);
            return new CollectionRef(name, extractEmbeddingStamp(response), extractPromptScheme(response),
                    collectionTextVersion(response));
        }

        // ChromaDB 1.x : objet `configuration.hnsw`
        Map<String, Object> modern = withStamp(Map.of(
                "name", name, "get_or_create", true,
                "configuration", Map.of("hnsw", Map.of(
                        "space", "cosine", "ef_search", 100, "ef_construction", 200))), stamp);
        try {
            return postCreateCollection(name, modern);
        } catch (WebClientResponseException e) {
            if (!e.getStatusCode().is4xxClientError()) throw e;
            log.warn("ChromaDB: 'configuration.hnsw' refusé ({}), repli sur métadonnées hnsw:*",
                    e.getStatusCode());
        }
        // Versions plus anciennes : métadonnées `hnsw:*`
        Map<String, Object> hnswMeta = new java.util.LinkedHashMap<>(Map.of(
                "hnsw:space", "cosine", "hnsw:search_ef", 100, "hnsw:construction_ef", 200));
        hnswMeta.putAll(stamp);
        Map<String, Object> legacy = Map.of(
                "name", name, "get_or_create", true,
                "metadata", hnswMeta);
        try {
            return postCreateCollection(name, legacy);
        } catch (WebClientResponseException e) {
            if (!e.getStatusCode().is4xxClientError()) throw e;
            log.warn("ChromaDB: métadonnées hnsw:* refusées ({}), création sans réglage HNSW "
                    + "(distance par défaut)", e.getStatusCode());
        }
        // Dernier recours : création simple (laisse la distance par défaut)
        return postCreateCollection(name, withStamp(Map.of("name", name, "get_or_create", true), stamp));
    }

    /** Métadonnée d'estampille {@code spectra:embedding-model → modèle actif} (vide si inconnu). */
    private Map<String, Object> embeddingStamp() {
        String active = modelRegistry != null ? modelRegistry.getActiveEmbeddingModel() : null;
        return active != null && !active.isBlank()
                ? Map.of(EMBEDDING_MODEL_METADATA_KEY, active,
                         EMBEDDING_PROMPTS_METADATA_KEY, EmbeddingPromptScheme.detect(active).name(),
                         EMBEDDING_TEXT_VERSION_METADATA_KEY, String.valueOf(EmbeddingContract.TEXT_VERSION))
                : Map.of();
    }

    /** Ajoute l'estampille au corps de création (fusionnée avec d'éventuelles métadonnées). */
    private Map<String, Object> withStamp(Map<String, Object> body, Map<String, Object> stamp) {
        if (stamp.isEmpty()) return body;
        Map<String, Object> merged = new java.util.LinkedHashMap<>(body);
        merged.put("metadata", stamp);
        return merged;
    }

    @SuppressWarnings("unchecked")
    private CollectionRef postCreateCollection(String name, Map<String, Object> body) {
        Map<String, Object> response = webClient.post()
                .uri(COLLECTIONS_BASE)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(Map.class)
                .block(TIMEOUT_DEFAULT);

        // B1 — Null-guard explicite
        if (response == null) {
            throw new IllegalStateException("ChromaDB: réponse vide lors de getOrCreateCollection('" + name + "')");
        }
        String id = (String) response.get("id");
        if (id == null) {
            throw new IllegalStateException("ChromaDB: champ 'id' absent de la réponse pour la collection '" + name + "'");
        }
        return new CollectionRef(id, extractEmbeddingStamp(response), extractPromptScheme(response),
                collectionTextVersion(response));
    }

    private static int collectionTextVersion(Map<String, Object> collection) {
        return collection.get("metadata") instanceof Map<?, ?> meta
                ? textVersionOf(meta.get(EMBEDDING_TEXT_VERSION_METADATA_KEY))
                : EmbeddingContract.LEGACY_TEXT_VERSION;
    }

    private static EmbeddingPromptScheme extractPromptScheme(Map<String, Object> collection) {
        return collection.get("metadata") instanceof Map<?, ?> meta
                ? EmbeddingPromptScheme.fromStamp(meta.get(EMBEDDING_PROMPTS_METADATA_KEY))
                : EmbeddingPromptScheme.NONE;
    }

    /** Extrait l'estampille embedding des métadonnées d'une collection retournée par ChromaDB. */
    @SuppressWarnings("unchecked")
    private static String extractEmbeddingStamp(Map<String, Object> collection) {
        Object metadata = collection.get("metadata");
        if (metadata instanceof Map<?, ?> meta) {
            Object stamped = meta.get(EMBEDDING_MODEL_METADATA_KEY);
            return stamped != null ? stamped.toString() : null;
        }
        return null;
    }

    /**
     * Résout l'id d'une collection <b>sans</b> contrôle de cohérence embedding.
     * Réservé à la ré-indexation : c'est précisément la collection en MISMATCH
     * (bloquée partout ailleurs) qu'il faut pouvoir lire pour la reconstruire.
     */
    public String resolveCollectionIdUnchecked(String name) {
        validateCollectionName(name);
        CollectionRef ref = collectionCache.get(name);
        if (ref == null) {
            ref = createCollectionWithCosine(name);
            collectionCache.put(name, ref);
        }
        if (maintenance != null) maintenance.register(name, ref.id());
        return ref.id();
    }

    /**
     * Remplace les embeddings de chunks existants (mêmes ids, nouveaux vecteurs).
     * Utilisé par la ré-indexation : documents et métadonnées restent inchangés.
     */
    public void updateEmbeddings(String collectionId, List<String> ids, List<List<Float>> embeddings) {
        if (ids.isEmpty()) {
            return;
        }
        if (qdrant != null) {
            qdrant.update(collectionId, ids, embeddings);
            if (ragQueryCache != null) ragQueryCache.invalidateAll();
            return;
        }
        Map<String, Object> body = Map.of("ids", ids, "embeddings", embeddings);
        webClient.post()
                .uri(COLLECTIONS_BASE + "/{id}/update", collectionId)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(Void.class)
                .block(TIMEOUT_ADD);
        if (ragQueryCache != null) ragQueryCache.invalidateAll();
    }

    /**
     * Ré-estampille une collection avec un modèle d'embedding (fin de ré-indexation), ainsi que
     * le schéma de préfixes de ce modèle et la version de texte courante : la ré-indexation a
     * ré-embeddé les passages sous le contrat courant.
     * Les métadonnées existantes (réglages {@code hnsw:*} des collections legacy) sont
     * préservées : seule l'estampille change. Le cache local est mis à jour pour que
     * l'accès suivant reflète immédiatement la nouvelle estampille.
     */
    @SuppressWarnings("unchecked")
    public void updateEmbeddingStamp(String collectionName, String collectionId, String embeddingModel) {
        Map<String, Object> current = qdrant != null ? qdrant.info(collectionId) : webClient.get()
                .uri(COLLECTIONS_BASE + "/{id}", collectionId)
                .retrieve()
                .bodyToMono(Map.class)
                .block(TIMEOUT_DEFAULT);

        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        if (current != null && current.get("metadata") instanceof Map<?, ?> existing) {
            existing.forEach((k, v) -> metadata.put(String.valueOf(k), v));
        }
        EmbeddingPromptScheme scheme = EmbeddingPromptScheme.detect(embeddingModel);
        metadata.put(EMBEDDING_MODEL_METADATA_KEY, embeddingModel);
        metadata.put(EMBEDDING_PROMPTS_METADATA_KEY, scheme.name());
        metadata.put(EMBEDDING_TEXT_VERSION_METADATA_KEY, String.valueOf(EmbeddingContract.TEXT_VERSION));

        if (qdrant != null) qdrant.finishRebuild(collectionId, metadata);
        else webClient.put()
                .uri(COLLECTIONS_BASE + "/{id}", collectionId)
                .bodyValue(Map.of("new_metadata", metadata))
                .retrieve()
                .bodyToMono(Void.class)
                .block(TIMEOUT_DEFAULT);

        collectionCache.put(collectionName,
                new CollectionRef(collectionId, embeddingModel, scheme, EmbeddingContract.TEXT_VERSION));
        warnedPromptScheme.remove(collectionName);
        if (ragQueryCache != null) ragQueryCache.invalidateAll();
        log.info("Collection '{}' ré-estampillée avec le modèle d'embedding '{}'", collectionName, embeddingModel);
    }

    /**
     * Liste les collections existantes (id, nom, métadonnées) — utilisé par le contrôle
     * de cohérence embedding au démarrage.
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listCollections() {
        if (qdrant != null) return qdrant.collections();
        List<Map<String, Object>> collections = webClient.get()
                .uri(COLLECTIONS_BASE)
                .retrieve()
                .bodyToMono(List.class)
                .block(TIMEOUT_DEFAULT);
        return collections != null ? collections : List.of();
    }

    /**
     * Ajoute des chunks avec leurs embeddings dans une collection.
     * Utilise un timeout étendu (60s) pour absorber les grands batches.
     */
    public void addDocuments(String collectionId, List<TextChunk> chunks, List<List<Float>> embeddings) {
        try (var collectionLease = leaseId(collectionId)) {
            List<String> ids        = chunks.stream().map(TextChunk::id).toList();
            List<String> documents  = chunks.stream().map(TextChunk::text).toList();
            List<Map<String, String>> metadatas = chunks.stream().map(TextChunk::metadata).toList();

            Map<String, Object> body = Map.of(
                    "ids",        ids,
                    "documents",  documents,
                    "embeddings", embeddings,
                    "metadatas",  metadatas
            );

            if (qdrant != null) {
                qdrant.add(collectionId, ids, documents, metadatas, embeddings, rankingSignals(metadatas));
            }
            else webClient.post()
                    .uri(COLLECTIONS_BASE + "/{id}/add", collectionId)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Void.class)
                    .block(TIMEOUT_ADD);  // P3 — timeout étendu pour grands batches

            invalidateCacheForCollectionId(collectionId);
            log.info("Ajouté {} chunks dans la collection {}", chunks.size(), collectionId);
        }
    }

    /**
     * Recherche par similarité seule, sans bonus GED natif : pour la branche dense d'une fusion dont
     * le classement final est calculé en Java, qui compterait sinon le bonus deux fois.
     */
    @CircuitBreaker(name = "chroma", fallbackMethod = "filteredQueryFallback")
    @Retry(name = "chroma")
    public Map<String, Object> queryUnranked(String collectionId, List<Float> queryEmbedding, int nResults,
                                             Map<String, Object> where) {
        return postQuery(collectionId, queryBody(queryEmbedding, nResults, where), false);
    }

    /**
     * Recherche les chunks les plus similaires à un vecteur de requête.
     */
    @CircuitBreaker(name = "chroma", fallbackMethod = "queryFallback")
    @Retry(name = "chroma")
    @SuppressWarnings("unchecked")
    public Map<String, Object> query(String collectionId, List<Float> queryEmbedding, int nResults) {
        return postQuery(collectionId, queryBody(queryEmbedding, nResults, null));
    }

    /**
     * Recherche restreinte par un filtre de métadonnées ({@code where} ChromaDB), appliqué avant
     * le classement HNSW : les {@code nResults} voisins sont pris parmi les seuls chunks retenus.
     */
    @CircuitBreaker(name = "chroma", fallbackMethod = "filteredQueryFallback")
    @Retry(name = "chroma")
    public Map<String, Object> query(String collectionId, List<Float> queryEmbedding, int nResults,
                                     Map<String, Object> where) {
        return postQuery(collectionId, queryBody(queryEmbedding, nResults, where));
    }

    boolean nativeHybridEnabled() {
        return qdrant != null && qdrant.nativeHybridEnabled();
    }

    Optional<List<HybridSearchService.HybridChunk>> queryNativeHybrid(String collectionId, String question,
            List<Float> embedding, int limit, RetrievalFilterResolver.ResolvedFilter filter) {
        if (!nativeHybridEnabled() || filter.matchesNothing()) return Optional.empty();
        try (var ignored = leaseId(collectionId)) {
            var raw = qdrant.queryHybrid(collectionId, question, embedding, limit, filter.qdrantWhere());
            var rows = ChromaQueryResult.from(visibleRows(raw, true, collectionNameForId(collectionId)));
            // A valid empty result is evidence for a single-branch control, not a reason to mix in Java.
            if (raw.isEmpty() || (rows.documents().isEmpty() && !qdrant.nativeSingleBranch())
                    || rows.documents().size() != ChromaQueryResult.from(raw).documents().size()
                    || rows.metadatas().stream().anyMatch(meta ->
                            !filter.accepts(meta.get("sha256"), meta.get("sourceFile")))) {
                return Optional.empty();
            }
            var results = new java.util.ArrayList<HybridSearchService.HybridChunk>();
            for (int i = 0; i < rows.ids().size(); i++) {
                var meta = rows.metadatas().get(i);
                results.add(new HybridSearchService.HybridChunk(rows.ids().get(i), rows.documents().get(i),
                        meta.getOrDefault("sourceFile", "unknown"), 1.0, 0f, 1.0 / (61 + i), meta));
            }
            recordDenseSearch("qdrant", "success");
            return Optional.of(results);
        } catch (RuntimeException failure) {
            log.debug("Native Qdrant hybrid unavailable for '{}': {}", collectionId, failure.getMessage());
            return Optional.empty();
        }
    }

    boolean supportsNativeBatch() {
        return qdrant != null && qdrant.supportsBatch();
    }

    List<Map<String, Object>> queryVariants(String collectionId, List<List<Float>> embeddings, int limit,
                                            RetrievalFilterResolver.ResolvedFilter filter) {
        try (var ignored = leaseId(collectionId)) {
            var results = qdrant.queryBatch(collectionId, embeddings, limit, filter.qdrantWhere());
            List<Map<String, Object>> accepted = new java.util.ArrayList<>(results.size());
            for (int i = 0; i < results.size(); i++) {
                var raw = results.get(i);
                var visible = visibleRows(raw, true, collectionNameForId(collectionId));
                var rows = ChromaQueryResult.from(visible);
                boolean rejected = rows.documents().size() != ChromaQueryResult.from(raw).documents().size()
                        || rows.metadatas().stream().anyMatch(meta ->
                                !filter.accepts(meta.get("sha256"), meta.get("sourceFile")));
                if (rejected) {
                    accepted.add(FilteredVectorSearch.query(this, collectionId, embeddings.get(i), limit, filter));
                } else {
                    recordDenseSearch("qdrant", "success");
                    accepted.add(visible);
                }
            }
            return accepted;
        }
    }

    private static Map<String, Object> queryBody(List<Float> queryEmbedding, int nResults, Map<String, Object> where) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("query_embeddings", List.of(queryEmbedding));
        body.put("n_results", nResults);
        body.put("include", List.of("documents", "metadatas", "distances"));
        if (where != null && !where.isEmpty()) body.put("where", where);
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postQuery(String collectionId, Map<String, Object> body) {
        return postQuery(collectionId, body, true);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postQuery(String collectionId, Map<String, Object> body, boolean ranked) {
        try (var collectionLease = leaseId(collectionId)) {
            int requested = ((Number) body.get("n_results")).intValue();
            int fetch = requested;
            while (true) {
                Map<String, Object> attempt = new java.util.LinkedHashMap<>(body);
                attempt.put("n_results", fetch);
                Map<String, Object> raw = qdrant != null
                        ? qdrant.query(collectionId, (List<Float>) ((List<?>) body.get("query_embeddings")).getFirst(),
                                fetch, (Map<String, Object>) body.get("where"), ranked)
                        : webClient.post()
                        .uri(COLLECTIONS_BASE + "/{id}/query", collectionId)
                        .bodyValue(attempt).retrieve().bodyToMono(Map.class).block(TIMEOUT_QUERY);
                if (streamVersionVisibility == null) return raw;
                String collName = collectionNameForId(collectionId);
                Map<String, Object> filtered = visibleRows(raw, true, collName);
                int visibleCount = ChromaQueryResult.from(filtered).documents().size();
                int rawCount = ChromaQueryResult.from(raw).documents().size();
                if (visibleCount >= requested || rawCount < fetch || fetch >= 4096) {
                    if (visibleCount < requested && rawCount > visibleCount) {
                        log.warn("Visibility/archive filter prevented reaching requested results for collection '{}' ({}/{} returned, raw={}, fetch={})",
                                collName != null ? collName : collectionId, visibleCount, requested, rawCount, fetch);
                    }
                    Map<String, Object> limited = new java.util.LinkedHashMap<>(filtered);
                    for (String key : List.of("ids", "documents", "metadatas", "distances", "embeddings")) {
                        if (limited.get(key) instanceof List<?> rows && !rows.isEmpty()
                                && rows.getFirst() instanceof List<?> row) {
                            limited.put(key, List.of(new java.util.ArrayList<>(row.subList(0, Math.min(requested, row.size())))));
                        }
                    }
                    return limited;
                }
                fetch = (int) Math.min(4096L, Math.max(fetch + 1L, fetch * 2L));
            }
        }
    }

    /** Taille de page pour les récupérations complètes (borne chaque réponse HTTP). */
    private static final int BULK_PAGE_SIZE = 1000;

    /**
     * Récupère tous les documents d'une collection (sans embeddings).
     *
     * <p>Implémenté par pagination ({@link #getDocumentsPaged}) plutôt qu'un unique appel
     * {@code limit=1000000} : sur une grosse collection, la réponse monolithique explosait
     * le timeout (30 s) et le pic mémoire côté ChromaDB comme côté client. Le résultat agrégé
     * conserve la même forme ({@code ids}, {@code documents}, {@code metadatas}).</p>
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getAllDocuments(String collectionId) {
        try (var collectionLease = leaseId(collectionId)) {
            List<Object> ids       = new java.util.ArrayList<>();
            List<Object> documents = new java.util.ArrayList<>();
            List<Object> metadatas = new java.util.ArrayList<>();

            int offset = 0;
            while (true) {
                Map<String, Object> page = getDocumentsPaged(collectionId, BULK_PAGE_SIZE, offset);
                List<Object> pageIds = page != null ? (List<Object>) page.get("ids") : null;
                if (pageIds == null || pageIds.isEmpty()) break;

                ids.addAll(pageIds);
                if (page.get("documents") instanceof List<?> pageDocs) documents.addAll(pageDocs);
                if (page.get("metadatas") instanceof List<?> pageMetas) metadatas.addAll(pageMetas);

                if (pageIds.size() < BULK_PAGE_SIZE) break;
                offset += BULK_PAGE_SIZE;
            }

            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("ids", ids);
            result.put("documents", documents);
            result.put("metadatas", metadatas);
            return visibleRows(result, false, collectionNameForId(collectionId));
        }
    }

    /**
     * Récupère une page de documents avec ids, textes et métadonnées (pour FTS rebuild et réindexation).
     *
     * <p><strong>IMPORTANT (P0-2 / L1-4) : NE JAMAIS filtrer les documents archivés ici.</strong>
     * {@link EmbeddingReindexService} et {@link FtsService#rebuildCollection} lisent les chunks
     * via cette méthode : y masquer les documents {@code ARCHIVED} perdrait définitivement leur
     * contenu lors d'une réindexation ou reconstruction BM25, car le fichier source d'origine n'est
     * pas conservé.</p>
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getDocumentsPaged(String collectionId, int limit, int offset) {
        Map<String, Object> body = Map.of(
                "limit",   limit,
                "offset",  offset,
                "include", List.of("documents", "metadatas")
        );

        return readRows(collectionId, body, TIMEOUT_BULK_GET);
    }

    /**
     * Récupère une page de documents <b>visibles</b> (hors documents archivés et révisions
     * obsolètes) pour le traitement paginé/streamé (ex. génération de dataset bornée en mémoire).
     *
     * <p>La clé {@code rawCount} indique le nombre de lignes brutes renvoyées par le store avant
     * filtrage de visibilité : l'appelant doit tester {@code rawCount < limit} (et non
     * {@code visibleIds.size() < limit}) pour savoir s'il a atteint la fin de la collection.</p>
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getVisibleDocumentsPaged(String collectionId, int limit, int offset) {
        try (var collectionLease = leaseId(collectionId)) {
            Map<String, Object> raw = getDocumentsPaged(collectionId, limit, offset);
            int rawCount = (raw != null && raw.get("ids") instanceof List<?> l) ? l.size() : 0;
            Map<String, Object> visible = visibleRows(raw, false, collectionNameForId(collectionId));
            Map<String, Object> out = visible != null ? new java.util.LinkedHashMap<>(visible) : new java.util.LinkedHashMap<>();
            out.put("rawCount", rawCount);
            return out;
        }
    }

    /**
     * Récupère uniquement les identifiants et métadonnées d'une page de documents <b>visibles</b>
     * (sans texte de chunk), pour compter ou échantillonner de façon stratifiée à mémoire bornée.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getVisibleDocumentMetadatasPaged(String collectionId, int limit, int offset) {
        try (var collectionLease = leaseId(collectionId)) {
            Map<String, Object> body = Map.of(
                    "limit",   limit,
                    "offset",  offset,
                    "include", List.of("metadatas")
            );
            Map<String, Object> raw = readRows(collectionId, body, TIMEOUT_BULK_GET);
            int rawCount = (raw != null && raw.get("ids") instanceof List<?> l) ? l.size() : 0;
            Map<String, Object> visible = visibleRows(raw, false, collectionNameForId(collectionId));
            Map<String, Object> out = visible != null ? new java.util.LinkedHashMap<>(visible) : new java.util.LinkedHashMap<>();
            out.put("rawCount", rawCount);
            return out;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readRows(String collectionId, Map<String, Object> body, Duration timeout) {
        if (qdrant != null) return qdrant.get(collectionId, body);
        return webClient.post().uri(COLLECTIONS_BASE + "/{id}/get", collectionId)
                .bodyValue(body).retrieve().bodyToMono(Map.class).block(timeout);
    }

    /**
     * Liste les fichiers sources dans une collection avec leur nombre de chunks.
     *
     * <p>Agrégation page par page en ne demandant que les <b>métadonnées</b> : l'ancienne
     * implémentation ({@code getAllDocuments}) accumulait ids + textes + métadonnées de toute
     * la collection en mémoire pour n'en compter que les sources.</p>
     */
    @SuppressWarnings("unchecked")
    public Map<String, Integer> listSources(String collectionId) {
        try (var collectionLease = leaseId(collectionId)) {
            Map<String, Integer> sources = new java.util.LinkedHashMap<>();
            int offset = 0;
            while (true) {
                Map<String, Object> body = Map.of(
                        "limit",   BULK_PAGE_SIZE,
                        "offset",  offset,
                        "include", List.of("metadatas")
                );
                Map<String, Object> page = readRows(collectionId, body, TIMEOUT_BULK_GET);
                List<Map<String, String>> metadatas =
                        page != null ? (List<Map<String, String>>) page.get("metadatas") : null;
                if (metadatas == null || metadatas.isEmpty()) break;

                for (Map<String, String> meta : metadatas) {
                    String source = meta != null ? meta.getOrDefault("sourceFile", "unknown") : "unknown";
                    sources.merge(source, 1, Integer::sum);
                }
                if (metadatas.size() < BULK_PAGE_SIZE) break;
                offset += BULK_PAGE_SIZE;
            }
            return sources;
        }
    }

    /**
     * Récupère le <b>texte</b> des chunks dont la métadonnée {@code field} vaut {@code value},
     * dans la limite de {@code limit} entrées.
     *
     * <p>Pensé pour la classification automatique : reconstituer un document à partir de ses
     * chunks, sans charger la collection entière comme le ferait {@link #getAllDocuments}. Le
     * filtre {@code where} est appliqué côté ChromaDB, donc la réponse ne contient que les
     * chunks du document visé.</p>
     *
     * @return textes des chunks (liste vide si aucun chunk ne correspond)
     */
    @SuppressWarnings("unchecked")
    public List<String> getDocumentTextsByMetadata(String collectionId, String field,
                                                   String value, int limit) {
        try (var collectionLease = leaseId(collectionId)) {
            if (limit <= 0) return List.of();
            Map<String, Object> body = Map.of(
                    "where",   Map.of(field, Map.of("$eq", value)),
                    "limit",   limit,
                    "include", List.of("documents")
            );

            Map<String, Object> result = readRows(collectionId, body, TIMEOUT_BULK_GET);

            if (result == null) return List.of();
            List<Object> documents = (List<Object>) result.get("documents");
            if (documents == null) return List.of();
            return documents.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .filter(s -> !s.isBlank())
                    .toList();
        }
    }

    /**
     * Métadonnées de chunks désignés par leurs ids — pour les résultats BM25 seuls de la
     * recherche hybride, dont l'index lexical ne conserve que la source.
     *
     * @return id → métadonnées (ids inconnus absents)
     */
    @SuppressWarnings("unchecked")
    public Map<String, Map<String, String>> getMetadatasByIds(String collectionId, List<String> ids) {
        try (var collectionLease = leaseId(collectionId)) {
            if (ids == null || ids.isEmpty()) return Map.of();
            Map<String, Object> result = readRows(collectionId, Map.of("ids", ids, "include", List.of("metadatas")), TIMEOUT_QUERY);
            Map<String, Map<String, String>> byId = new java.util.LinkedHashMap<>();
            if (result == null || !(result.get("ids") instanceof List<?> found)) return byId;
            List<?> metas = result.get("metadatas") instanceof List<?> m ? m : List.of();
            for (int i = 0; i < found.size(); i++) {
                if (i < metas.size() && metas.get(i) instanceof Map<?, ?> meta) {
                    Map<String, String> copy = new java.util.LinkedHashMap<>();
                    meta.forEach((k, v) -> copy.put(String.valueOf(k), v != null ? String.valueOf(v) : null));
                    byId.put(String.valueOf(found.get(i)), copy);
                }
            }
            return byId;
        }
    }

    /**
     * Textes des chunks d'un même document aux positions {@code chunkIndexes} — expansion aux
     * voisins d'un passage retenu.
     *
     * @param identityField {@code sha256} (identité du document) ou {@code sourceFile} (chunks
     *                      historiques sans empreinte)
     * @return chunkIndex → texte
     */
    @SuppressWarnings("unchecked")
    public Map<Integer, String> getChunksByIndex(String collectionId, String identityField,
                                                 String identityValue, List<Integer> chunkIndexes) {
        return getChunksByIndex(collectionId, identityField, identityValue, chunkIndexes, null);
    }

    @SuppressWarnings("unchecked")
    public Map<Integer, String> getChunksByIndex(String collectionId, String identityField,
                                                 String identityValue, List<Integer> chunkIndexes, String zipEntry) {
        return getChunksByIndex(collectionId, identityField, identityValue, chunkIndexes, zipEntry, null);
    }

    public Map<Integer, String> getChunksByIndex(String collectionId, String identityField,
                                                String identityValue, List<Integer> chunkIndexes,
                                                String zipEntry, String sourceFile) {
        try (var collectionLease = leaseId(collectionId)) {
            if (chunkIndexes == null || chunkIndexes.isEmpty()) return Map.of();
            List<String> wanted = chunkIndexes.stream().map(String::valueOf).toList();
            List<Map<String, Object>> conditions = new java.util.ArrayList<>();
            conditions.add(Map.of(identityField, Map.of("$eq", identityValue)));
            if (sourceFile != null && !"sourceFile".equals(identityField)) {
                conditions.add(Map.of("sourceFile", Map.of("$eq", sourceFile)));
            }
            conditions.add(Map.of("chunkIndex", Map.of("$in", wanted)));
            if (zipEntry != null && !zipEntry.isBlank()) conditions.add(Map.of("zipEntry", Map.of("$eq", zipEntry)));
            Map<String, Object> where = Map.of("$and", conditions);
            Map<String, Object> result = readRows(collectionId, Map.of("where", where, "limit", wanted.size() * 2,
                            "include", List.of("documents", "metadatas")), TIMEOUT_QUERY);
            Map<Integer, String> byIndex = new java.util.HashMap<>();
            if (result == null) return byIndex;
            List<?> docs = result.get("documents") instanceof List<?> d ? d : List.of();
            List<?> metas = result.get("metadatas") instanceof List<?> m ? m : List.of();
            for (int i = 0; i < Math.min(docs.size(), metas.size()); i++) {
                if (docs.get(i) instanceof String text && metas.get(i) instanceof Map<?, ?> meta && visible(meta)) {
                    try {
                        byIndex.putIfAbsent(Integer.parseInt(String.valueOf(meta.get("chunkIndex"))), text);
                    } catch (NumberFormatException ignored) {
                        // chunk sans position exploitable : pas un voisin
                    }
                }
            }
            return byIndex;
        }
    }

    /** Chunk retrouvé par {@link #findChunksContaining} : texte et métadonnées complètes. */
    public record ChunkHit(String text, Map<String, String> metadata) {}

    /**
     * Chunks dont le texte contient <b>exactement</b> {@code needle} (sous-chaîne, casse comprise) —
     * identifiants de ticket, noms de variables, codes projet que ni les embeddings ni la
     * tokenisation BM25 ne retrouvent de façon fiable.
     *
     * <p>L'ordre n'est pas un classement : l'appelant doit départager les résultats (reranker).
     * {@code where} est un préfiltre ChromaDB optionnel ; l'appelant applique ensuite
     * {@code ResolvedFilter#accepts}, le préfiltre étant volontairement large.</p>
     */
    @SuppressWarnings("unchecked")
    public List<ChunkHit> findChunksContaining(String collectionId, String needle,
                                               Map<String, Object> where, int limit) {
        try (var collectionLease = leaseId(collectionId)) {
            if (needle == null || needle.isBlank() || limit <= 0) return List.of();
            Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("where_document", Map.of("$contains", needle));
            if (where != null) body.put("where", where);
            body.put("limit", limit);
            body.put("include", List.of("documents", "metadatas"));
            Map<String, Object> result = readRows(collectionId, body, TIMEOUT_QUERY);
            if (result == null) return List.of();
            List<?> docs = result.get("documents") instanceof List<?> d ? d : List.of();
            List<?> metas = result.get("metadatas") instanceof List<?> m ? m : List.of();
            List<ChunkHit> hits = new java.util.ArrayList<>();
            for (int i = 0; i < Math.min(docs.size(), metas.size()); i++) {
                if (docs.get(i) instanceof String text && metas.get(i) instanceof Map<?, ?> meta && visible(meta)) {
                    Map<String, String> copy = new java.util.LinkedHashMap<>();
                    meta.forEach((k, v) -> copy.put(String.valueOf(k), String.valueOf(v)));
                    hits.add(new ChunkHit(text, copy));
                }
            }
            return hits;
        }
    }

    /**
     * Tous les chunks d'un même document (dans l'ordre de {@code chunkIndex}), pour le lire en
     * entier plutôt que par extraits.
     *
     * @param identityField {@code sha256} ou {@code sourceFile}
     * @param zipEntry      entrée d'archive, ou {@code null}
     * @param maxChunks     borne de lecture
     * @return chunkIndex → texte, trié
     */
    @SuppressWarnings("unchecked")
    public java.util.SortedMap<Integer, String> getDocumentChunks(String collectionId, String identityField,
                                                                  String identityValue, String zipEntry,
                                                                  int maxChunks) {
        try (var collectionLease = leaseId(collectionId)) {
            java.util.SortedMap<Integer, String> byIndex = new java.util.TreeMap<>();
            if (maxChunks <= 0) return byIndex;
            List<Map<String, Object>> conditions = new java.util.ArrayList<>();
            conditions.add(Map.of(identityField, Map.of("$eq", identityValue)));
            if (zipEntry != null && !zipEntry.isBlank()) conditions.add(Map.of("zipEntry", Map.of("$eq", zipEntry)));
            Map<String, Object> where = conditions.size() == 1 ? conditions.getFirst() : Map.of("$and", conditions);
            Map<String, Object> result = readRows(collectionId, Map.of("where", where, "limit", maxChunks,
                            "include", List.of("documents", "metadatas")), TIMEOUT_QUERY);
            if (result == null) return byIndex;
            List<?> docs = result.get("documents") instanceof List<?> d ? d : List.of();
            List<?> metas = result.get("metadatas") instanceof List<?> m ? m : List.of();
            for (int i = 0; i < Math.min(docs.size(), metas.size()); i++) {
                if (docs.get(i) instanceof String text && metas.get(i) instanceof Map<?, ?> meta && visible(meta)) {
                    try {
                        byIndex.putIfAbsent(Integer.parseInt(String.valueOf(meta.get("chunkIndex"))), text);
                    } catch (NumberFormatException ignored) {
                        // chunk sans position exploitable : impossible à replacer dans le document
                    }
                }
            }
            return byIndex;
        }
    }

    /**
     * Supprime tous les chunks correspondant à un fichier source.
     * Utilise le filtre {@code where} ChromaDB pour ne récupérer que les IDs concernés
     * au lieu de charger toute la collection en mémoire.
     */
    /** Delete obsolete source revisions only after the SQL publication pointer has moved. */
    public int deleteObsoleteStreamVersions(String collectionId, String sourceFile, String retainedHash) {
        try (var collectionLease = leaseId(collectionId)) {
            List<String> obsolete = new java.util.ArrayList<>();
            int offset = 0;
            while (true) {
                Map<String, Object> page = readRows(collectionId, Map.of("where", Map.of("sourceFile", sourceFile),
                                "limit", BULK_PAGE_SIZE, "offset", offset, "include", List.of("metadatas")), TIMEOUT_BULK_GET);
                List<?> ids = page != null && page.get("ids") instanceof List<?> list ? list : List.of();
                List<?> metas = page != null && page.get("metadatas") instanceof List<?> list ? list : List.of();
                for (int i = 0; i < Math.min(ids.size(), metas.size()); i++) {
                    if (metas.get(i) instanceof Map<?, ?> meta && sourceFile.equals(meta.get("sourceFile"))
                            && !java.util.Objects.equals(retainedHash, meta.get("sha256"))) {
                        obsolete.add(String.valueOf(ids.get(i)));
                    }
                }
                if (ids.size() < BULK_PAGE_SIZE) break;
                offset += BULK_PAGE_SIZE;
            }
            deleteChunksByIds(collectionId, obsolete);
            return obsolete.size();
        }
    }

    public int deleteBySource(String collectionId, String sourceFile) {
        try (var collectionLease = leaseId(collectionId)) {
            return deleteByMetadata(collectionId, "sourceFile", sourceFile);
        }
    }

    /** IDs historiques uniquement : zéro résultat par SHA ne justifie jamais une purge par nom. */
    @SuppressWarnings("unchecked")
    public List<String> getLegacyChunkIdsBySource(String collectionId, String sourceFile) {
        try (var collectionLease = leaseId(collectionId)) {
            java.util.ArrayList<String> legacyIds = new java.util.ArrayList<>();
            for (int offset = 0; ; offset += BULK_PAGE_SIZE) {
                Map<String, Object> result = readRows(collectionId, Map.of("where", Map.of("sourceFile", Map.of("$eq", sourceFile)),
                                "limit", BULK_PAGE_SIZE, "offset", offset, "include", List.of("metadatas")), TIMEOUT_BULK_GET);
                if (result == null) throw new IllegalStateException("Réponse ChromaDB absente pendant le nettoyage");
                List<String> ids = (List<String>) result.get("ids");
                List<Map<String, Object>> metadata = (List<Map<String, Object>>) result.get("metadatas");
                if (ids == null) throw new IllegalStateException("Réponse ChromaDB sans IDs");
                if (ids.isEmpty()) break;
                if (metadata == null || metadata.size() != ids.size()) {
                    throw new IllegalStateException("Métadonnées ChromaDB manquantes : suppression historique refusée");
                }
                for (int i = 0; i < ids.size(); i++) {
                    Map<String, Object> meta = metadata.get(i);
                    if (meta == null || meta.get("sha256") == null) legacyIds.add(ids.get(i));
                }
                if (ids.size() < BULK_PAGE_SIZE) break;
            }
            return legacyIds;
        }
    }

    public void deleteChunksByIds(String collectionId, List<String> ids) {
        try (var collectionLease = leaseId(collectionId)) {
            for (int start = 0; start < ids.size(); start += BULK_PAGE_SIZE) {
                if (qdrant != null) {
                    qdrant.deleteIds(collectionId, ids.subList(start, Math.min(start + BULK_PAGE_SIZE, ids.size())));
                    continue;
                }
                webClient.post().uri(COLLECTIONS_BASE + "/{id}/delete", collectionId)
                        .bodyValue(Map.of("ids", ids.subList(start, Math.min(start + BULK_PAGE_SIZE, ids.size()))))
                        .retrieve().bodyToMono(Void.class).block(TIMEOUT_BULK_GET);
            }
            if (!ids.isEmpty()) {
                invalidateCacheForCollectionId(collectionId);
            }
        }
    }

    /**
     * Supprime tous les chunks dont la métadonnée {@code field} vaut {@code value}.
     * Utilisé avec {@code sha256} pour supprimer/remplacer un document par son identité de
     * contenu (les collisions de noms de fichiers homonymes ne suppriment plus les chunks
     * d'un autre document), et avec {@code sourceFile} en repli pour les chunks historiques
     * indexés avant l'ajout de la métadonnée {@code sha256}.
     */
    @SuppressWarnings("unchecked")
    public int deleteByMetadata(String collectionId, String field, String value) {
        try (var collectionLease = leaseId(collectionId)) {
            if (qdrant != null) {
                int removed = qdrant.deleteWhere(collectionId, Map.of(field, value));
                if (removed > 0) invalidateCacheForCollectionId(collectionId);
                return removed;
            }
            // P2 — filtre where : seuls les IDs concernés sont récupérés
            Map<String, Object> body = Map.of(
                    "where",   Map.of(field, Map.of("$eq", value)),
                    "limit",   1000000,
                    "include", List.of()  // IDs uniquement, pas de documents ni métadonnées
            );

            Map<String, Object> result = readRows(collectionId, body, TIMEOUT_BULK_GET);

            if (result == null) throw new IllegalStateException("Réponse ChromaDB absente pendant la suppression");
            List<String> ids = (List<String>) result.get("ids");
            if (ids == null) throw new IllegalStateException("Réponse ChromaDB sans IDs pendant la suppression");
            if (ids.isEmpty()) return 0;

            // Suppression par filtre where (un seul appel, payload constant) : une liste d'ids
            // pouvant atteindre le million d'entrées explosait le timeout court (10 s).
            webClient.post()
                    .uri(COLLECTIONS_BASE + "/{id}/delete", collectionId)
                    .bodyValue(Map.of("where", Map.of(field, Map.of("$eq", value))))
                    .retrieve()
                    .bodyToMono(Void.class)
                    .block(TIMEOUT_BULK_GET);

            invalidateCacheForCollectionId(collectionId);
            return ids.size();
        }
    }

    /**
     * Compte le nombre de documents dans une collection.
     */
    public int count(String collectionId) {
        if (qdrant != null) return qdrant.count(collectionId);
        Integer count = webClient.get()
                .uri(COLLECTIONS_BASE + "/{id}/count", collectionId)
                .retrieve()
                .bodyToMono(Integer.class)
                .block(TIMEOUT_DEFAULT);
        return count != null ? count : 0;
    }

    // ── Circuit breaker fallbacks ──────────────────────────────────────────────

    String getOrCreateCollectionFallback(String name, Throwable cause) {
        // Une incohérence de modèle d'embedding n'est PAS une indisponibilité : on la propage
        // telle quelle (elle est aussi ignorée par le circuit breaker via ignore-exceptions).
        if (cause instanceof EmbeddingModelMismatchException mismatch) {
            throw mismatch;
        }
        log.warn("[circuit-breaker] {} — getOrCreateCollection('{}') : {}", vectorEngine(), name, cause.getMessage());
        throw new ChromaDbUnavailableException((qdrant == null ? "ChromaDB" : "Qdrant") + " temporairement indisponible", cause);
    }

    Map<String, Object> filteredQueryFallback(String collectionId, List<Float> queryEmbedding, int nResults,
                                              Map<String, Object> where, Throwable cause) {
        return queryFallback(collectionId, queryEmbedding, nResults, cause);
    }

    Map<String, Object> queryFallback(String collectionId, List<Float> queryEmbedding, int nResults, Throwable cause) {
        log.warn("[circuit-breaker] {} — query sur '{}' : {}", vectorEngine(), collectionId, cause.getMessage());
        throw new ChromaDbUnavailableException((qdrant == null ? "ChromaDB" : "Qdrant") + " temporairement indisponible", cause);
    }

    public static class ChromaDbUnavailableException extends RuntimeException {
        public ChromaDbUnavailableException(String msg, Throwable cause) { super(msg, cause); }
    }

    /**
     * Le modèle d'embedding actif ne correspond pas à celui qui a indexé la collection.
     * Une réindexation (ou la réactivation du modèle d'origine) est requise.
     */
    public static class EmbeddingModelMismatchException extends RuntimeException {
        public EmbeddingModelMismatchException(String msg) { super(msg); }
    }

    /** Référence de collection résolue : id ChromaDB + estampilles du contrat d'embedding (modèle nullable, préfixes, version de texte). */
    private record CollectionRef(String id, String embeddingModel, EmbeddingPromptScheme promptScheme,
                                 int textVersion) {}

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void validateCollectionName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Le nom de collection ChromaDB ne peut pas être vide");
        }
        if (name.length() < 3 || name.length() > 63) {
            throw new IllegalArgumentException(
                    "Le nom de collection ChromaDB doit faire entre 3 et 63 caractères : '" + name + "'");
        }
        if (!COLLECTION_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "Le nom de collection ChromaDB contient des caractères invalides : '" + name + "'. "
                    + "Seuls les caractères alphanumériques, '.', '_' et '-' sont autorisés.");
        }
    }
}
