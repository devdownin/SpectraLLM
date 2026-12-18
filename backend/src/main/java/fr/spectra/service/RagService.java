package fr.spectra.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.config.SpectraProperties;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.MeterRegistry;
import fr.spectra.dto.CitationReport;
import fr.spectra.dto.QueryRequest;
import fr.spectra.dto.QueryResponse;
import fr.spectra.dto.RagOverrides;
import fr.spectra.dto.RetrievalFilter;
import fr.spectra.model.RagPromptFormat;
import fr.spectra.service.ActiveModelProfileService.ModelProfile;
import fr.spectra.util.TextSimilarity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service RAG principal — orchestre le pipeline de retrieval et de génération.
 *
 * <p><b>Qu'est-ce que le RAG (Retrieval-Augmented Generation) ?</b> Plutôt que de demander
 * au LLM de répondre « de mémoire » (au risque d'halluciner ou d'ignorer vos documents), on
 * procède en deux temps : <i>retrieval</i> — retrouver dans la base vectorielle les passages
 * les plus proches de la question — puis <i>generation</i> — injecter ces passages dans le
 * prompt et demander au LLM de répondre <b>uniquement</b> à partir d'eux. Le modèle reste
 * générique ; c'est le contexte fourni qui le rend expert de votre domaine, avec des réponses
 * sourçables et à jour sans ré-entraînement.</p>
 *
 * <p>Ce service est le chef d'orchestre : la phase retrieval est isolée dans
 * {@code retrieveContext()} (réutilisée par {@code query()} et par le streaming SSE
 * {@code queryStream()}), puis chaque module optionnel ci-dessous l'enrichit. Tous sont
 * activables indépendamment par configuration — un déploiement minimal n'active que le
 * retrieval vectoriel + la génération.</p>
 *
 * <p>Pipeline complet (modules optionnels entre crochets) :</p>
 * <ol>
 *   <li>[Adaptive RAG] Classifie la requête → DIRECT | STANDARD | AGENTIC.</li>
 *   <li>[Conversational RAG] Reformule la question avec l'historique pour le retrieval.</li>
 *   <li>[Long-Context RAG] Si le corpus est petit, charge tout sans retrieval vectoriel.</li>
 *   <li>[Multi-Query] Génère N variantes de la question, retrieval pour chacune, fusion+dédup.</li>
 *   <li>Retrieval : vectoriel pur ou [Hybrid Search] BM25+vecteur avec RRF.</li>
 *   <li>[Re-ranking] Cross-Encoder sur les candidats.</li>
 *   <li>[Semantic Dedup] Suppression des chunks quasi-identiques (Jaccard).</li>
 *   <li>[Corrective RAG] Filtre les chunks non pertinents via grading LLM.</li>
 *   <li>[Context Compression] Extrait les passages pertinents dans chaque chunk.</li>
 *   <li>[Agentic RAG] Boucle ReAct si la stratégie est AGENTIC.</li>
 *   <li>[Self-RAG] Génère et auto-évalue ; raffine si qualité insuffisante.</li>
 *   <li>Génération standard via le LLM.</li>
 * </ol>
 */
@Service
public class RagService {

    private static final Logger log = LoggerFactory.getLogger(RagService.class);
    private static final String COLLECTION_NAME = "spectra_documents";
    private static final int RRF_K = 60;

    // Consignes RAG et bloc de contexte : voir fr.spectra.model.RagPromptFormat. La mise en forme
    // a été SORTIE d'ici parce qu'elle est aussi celle sur laquelle le modèle doit être entraîné
    // (F14) — la garder privée revenait à définir un contrat de service que la génération du
    // dataset ne pouvait pas connaître.
    //
    // La persona n'est pas figée : elle provient du modèle de chat actif (systemPrompt du
    // registre), de sorte qu'un modèle personnalisé soit servi sous SA propre identité. Un modèle
    // issu du fine-tuning enregistre précisément AssistantPersona.SYSTEM_PROMPT : la cohérence
    // entraînement ↔ service est donc préservée sans être imposée aux autres modèles.

    /**
     * Prompt RAG : persona du modèle actif et consignes en système, contexte placé selon
     * {@code spectra.rag.context-placement} (message utilisateur par défaut).
     */
    private RagPromptFormat.RagPrompt ragPrompt(ModelProfile profile, String contextBlock, String userMessage) {
        return RagPromptFormat.prompt(contextPlacement(), profile.personaOr(props.rag() != null ? props.rag().persona() : null),
                contextBlock, userMessage, answerStyle()).withLanguageRule(languageRule);
    }

    /** Consigne de langue de réponse ({@code spectra.rag.response-language}) ; vide = aucune. */
    private String languageRule = "";

    @org.springframework.beans.factory.annotation.Autowired
    void configureResponseLanguage(
            @org.springframework.beans.factory.annotation.Value("${spectra.rag.response-language:}") String language) {
        this.languageRule = RagPromptFormat.languageRule(language);
        if (language != null && !language.isBlank() && languageRule.isEmpty()) {
            log.warn("spectra.rag.response-language='{}' inconnu (auto, fr, en) : aucune consigne de langue", language);
        }
    }

    /**
     * Réponse quand aucun passage n'est retenu : base vide, filtre sans résultat, ou tous les
     * passages sous le seuil d'abstention. Le chemin JSON ajoutait « Veuillez d'abord ingérer des
     * documents » : faux dès que la base contient des documents, et absent du streaming.
     */
    static final String NO_RELEVANT_CONTEXT = "Aucun document pertinent trouvé dans la base de connaissances.";

    /** {@code spectra.agentic-rag.always} : la boucle agentique traite toute requête (mesure, usage dédié). */
    private boolean agenticAlways() {
        return agenticRagService.isPresent() && props.agenticRag() != null && props.agenticRag().alwaysEnabled();
    }

    private RagPromptFormat.AnswerStyle answerStyle() {
        return props.rag() != null ? props.rag().effectiveAnswerStyle() : RagPromptFormat.AnswerStyle.CONCISE;
    }

    private RagPromptFormat.ContextPlacement contextPlacement() {
        return props.rag() != null ? props.rag().effectiveContextPlacement()
                : RagPromptFormat.ContextPlacement.USER;
    }

    /** Prompt système du mode direct (sans contexte récupéré) : persona du modèle actif. */
    private static String directSystemPrompt(ModelProfile profile) {
        return profile.personaOrDefault() + " Réponds de manière concise et précise.";
    }

    /** Résultat de la phase retrieval (avant génération LLM). */
    public record RagContext(
            List<String> contextChunks,
            List<Map<String, String>> chunkMetadatas,
            List<Double> chunkDistances,
            List<Float> rerankScores,
            List<Float> bm25Scores,
            List<QueryResponse.Source> sources,
            /** Passages numérotés [1], [2], … prêts à être injectés dans le prompt système
             *  ({@code null} si aucun chunk). La persona et les consignes sont ajoutées à la
             *  génération, où le modèle actif est connu — cf. {@link #ragPrompt}. */
            String contextBlock,
            boolean rerankApplied,
            boolean hybridApplied,
            boolean multiQueryApplied,
            boolean semanticDedupApplied,
            boolean longContextApplied
    ) {}

    /** Résultat d'un retrieval pour une seule requête (interne, avant fusion multi-query). */
    private record SingleQueryResult(
            List<String> chunks,
            List<Map<String, String>> metadatas,
            List<Double> distances,
            List<Float> bm25Scores,
            /** Scores RRF de la recherche hybride, alignés sur {@code chunks} ({@code null} en vectoriel pur). */
            List<Double> rrfScores,
            boolean hybridApplied
    ) {}

    /** Résultat de la fusion des résultats multi-query (interne). */
    private record MultiQueryMerge(
            List<String> chunks,
            List<Map<String, String>> metadatas,
            List<Double> distances,
            List<Float> bm25Scores,
            boolean hybridApplied
    ) {}

    private CollectionMaintenanceGuard maintenanceGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollectionMaintenanceGuard(CollectionMaintenanceGuard guard) {
        this.maintenanceGuard = guard;
    }

    private CollectionMaintenanceGuard.Lease collectionLease(String collection) {
        return maintenanceGuard != null ? maintenanceGuard.acquire(collection) : CollectionMaintenanceGuard.Lease.NONE;
    }

    private final ChromaDbClient chromaDbClient;
    private final EmbeddingService embeddingService;
    /** Fenêtre d'embedding côté requête : une question collée très longue est tronquée, pas rejetée. */
    private final EmbeddingInputGuard queryGuard;
    private final LlmChatClient llmClient;
    private final Optional<RerankerClient> rerankerClient;
    private final Optional<HybridSearchService> hybridSearchService;
    private RagQueryCache ragQueryCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRagQueryCache(RagQueryCache ragQueryCache) {
        this.ragQueryCache = ragQueryCache;
    }
    private final Optional<AgenticRagService> agenticRagService;
    private final Optional<ConversationalRagService> conversationalRagService;
    private final Optional<CorrectiveRagService> correctiveRagService;
    private final Optional<AdaptiveRagService> adaptiveRagService;
    private final Optional<SelfRagService> selfRagService;
    private final Optional<ContextCompressionService> contextCompressionService;
    private final Optional<MultiQueryService> multiQueryService;
    private final Optional<CitationVerifier> citationVerifier;
    private final Optional<RetrievalFilterResolver> filterResolver;
    /** Signaux de classement GED (version en vigueur, approbation, fraîcheur) ; absent dans les tests unitaires. */
    private GedRankingService gedRanking;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGedRankingService(GedRankingService gedRanking) {
        this.gedRanking = gedRanking;
    }

    /**
     * Bonus GED à appliquer en Java. Seul cas où il ne l'est pas : l'ordre final vient tel quel d'une
     * Formula Query, qui le contient déjà. Un reranker reclasse sur le texte seul, et une fusion
     * applicative part de rangs sans bonus : dans les deux cas, il faut l'appliquer ici.
     */
    private boolean javaGedRanking(boolean reranked, boolean hybrid, boolean multiQuery) {
        if (gedRanking == null) return false;
        if (!chromaDbClient.qdrantFormulaRankingEnabled()) return gedRanking.enabled();
        if (reranked) return true;
        boolean orderedByQdrant = hybrid
                ? hybridSearchService.map(HybridSearchService::nativeFusionEnabled).orElse(false)
                : !(multiQuery && chromaDbClient.supportsNativeBatch()); // le lot dense n'a pas de formule
        return !orderedByQdrant;
    }
    private final ActiveModelProfileService activeModelProfile;
    private final SpectraProperties props;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final Duration streamTimeout;

    public RagService(ChromaDbClient chromaDbClient,
                      EmbeddingService embeddingService,
                      LlmChatClient llmClient,
                      Optional<RerankerClient> rerankerClient,
                      Optional<HybridSearchService> hybridSearchService,
                      Optional<AgenticRagService> agenticRagService,
                      Optional<ConversationalRagService> conversationalRagService,
                      Optional<CorrectiveRagService> correctiveRagService,
                      Optional<AdaptiveRagService> adaptiveRagService,
                      Optional<SelfRagService> selfRagService,
                      Optional<ContextCompressionService> contextCompressionService,
                      Optional<MultiQueryService> multiQueryService,
                      ActiveModelProfileService activeModelProfile,
                      SpectraProperties props,
                      ObjectMapper objectMapper,
                      MeterRegistry meterRegistry) {
        this(chromaDbClient, embeddingService, llmClient, rerankerClient, hybridSearchService, agenticRagService,
                conversationalRagService, correctiveRagService, adaptiveRagService, selfRagService,
                contextCompressionService, multiQueryService, activeModelProfile, props, objectMapper, meterRegistry,
                Optional.empty(), Optional.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RagService(ChromaDbClient chromaDbClient,
                      EmbeddingService embeddingService,
                      LlmChatClient llmClient,
                      Optional<RerankerClient> rerankerClient,
                      Optional<HybridSearchService> hybridSearchService,
                      Optional<AgenticRagService> agenticRagService,
                      Optional<ConversationalRagService> conversationalRagService,
                      Optional<CorrectiveRagService> correctiveRagService,
                      Optional<AdaptiveRagService> adaptiveRagService,
                      Optional<SelfRagService> selfRagService,
                      Optional<ContextCompressionService> contextCompressionService,
                      Optional<MultiQueryService> multiQueryService,
                      ActiveModelProfileService activeModelProfile,
                      SpectraProperties props,
                      ObjectMapper objectMapper,
                      MeterRegistry meterRegistry,
                      Optional<CitationVerifier> citationVerifier,
                      Optional<RetrievalFilterResolver> filterResolver) {
        this.chromaDbClient = chromaDbClient;
        this.embeddingService = embeddingService;
        this.queryGuard = new EmbeddingInputGuard(embeddingService, false);
        this.llmClient = llmClient;
        this.rerankerClient = rerankerClient;
        this.hybridSearchService = hybridSearchService;
        this.agenticRagService = agenticRagService;
        this.conversationalRagService = conversationalRagService;
        this.correctiveRagService = correctiveRagService;
        this.adaptiveRagService = adaptiveRagService;
        this.selfRagService = selfRagService;
        this.contextCompressionService = contextCompressionService;
        this.multiQueryService = multiQueryService;
        this.citationVerifier = citationVerifier;
        this.filterResolver = filterResolver;
        this.activeModelProfile = activeModelProfile;
        this.props = props;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        int timeoutSecs = props.pipeline() != null ? props.pipeline().generationTimeoutSeconds() : 120;
        this.streamTimeout = Duration.ofSeconds(timeoutSecs);
    }

    @Timed(value = "spectra.rag.query", description = "Latence du traitement d'une requête RAG (hors I/O HTTP)")
    public QueryResponse query(QueryRequest request) {
        // Les surcharges éventuellement portées par la requête (toggles Playground) priment ;
        // l'appel explicite query(request, overrides) reste la voie de l'ablation.
        return query(request, request.overrides());
    }

    /**
     * Disponibilité RÉELLE de chaque module RAG côté serveur (bean présent = module déployé via
     * sa variable d'environnement). Permet au Playground de refléter l'état effectif du serveur :
     * un toggle pour un module non déployé est désactivé (on ne peut pas l'activer par requête),
     * et le RAG Advisor peut afficher « déjà actif » plutôt que « pose telle variable d'env ».
     */
    /**
     * Le reranking est-il réellement exploitable ? Un bean présent mais non chargé (artefact
     * ONNX absent) ne doit ni être annoncé comme capacité, ni déclencher la sur-extraction de
     * candidats qu'il est censé reclasser.
     */
    private boolean isRerankerUsable() {
        return rerankerClient.filter(RerankerClient::isAvailable).isPresent();
    }

    public Map<String, Boolean> moduleAvailability() {
        Map<String, Boolean> m = new LinkedHashMap<>();
        m.put("adaptive",       adaptiveRagService.isPresent());
        m.put("conversational", conversationalRagService.isPresent());
        m.put("multiQuery",     multiQueryService.isPresent());
        m.put("hybrid",         hybridSearchService.isPresent());
        m.put("rerank",         isRerankerUsable());
        m.put("corrective",     correctiveRagService.isPresent());
        m.put("compression",    contextCompressionService.isPresent());
        m.put("selfRag",        selfRagService.isPresent());
        m.put("agentic",        agenticRagService.isPresent());
        m.put("semanticDedup",  props.semanticDedup() != null && props.semanticDedup().isEnabled());
        m.put("longContext",    props.longContextRag() != null && props.longContextRag().isEnabled());
        return m;
    }

    /**
     * Variante avec <b>surcharges par requête</b> : chaque module optionnel peut être forcé
     * actif/inactif (utilisée par l'ablation pour mesurer l'apport de chaque option). Un override
     * à {@code true} n'a d'effet que si le module est disponible ; {@code null} = défaut de config.
     */
    public QueryResponse query(QueryRequest rawRequest, RagOverrides overrides) {
        RagOverrides ov = overrides != null ? overrides : RagOverrides.NONE;
        long start = System.currentTimeMillis();

        // Profil du modèle actif (persona + paramètres enregistrés), résolu UNE fois pour tout
        // le passage : la requête propagée porte des paramètres déjà arbitrés, et la persona
        // servie reste celle du modèle qui répond même si une bascule survient entre-temps.
        ModelProfile profile = activeModelProfile.current();
        QueryRequest request = profile.applyTo(rawRequest);

        // ── 0. Direct LLM mode (RAG désactivé) ────────────────────────────
        if (Boolean.FALSE.equals(request.useRag())) {
            String answer = llmClient.chat(directSystemPrompt(profile), request.question(),
                    request.temperature(), request.topP());
            long duration = System.currentTimeMillis() - start;
            return new QueryResponse(answer, List.of(), duration,
                    false, false, false, 0, null,
                    false, false, false, "DIRECT",
                    false, false, false, false).withContextChars(0);
        }

        // ── 1. Adaptive RAG : routing ──────────────────────────────────────
        String ragStrategy = "STANDARD";
        boolean forceAgentic = agenticAlways();

        if (RagOverrides.resolve(ov.adaptive(), adaptiveRagService.isPresent())) {
            AdaptiveRagService.RagStrategy strategy = adaptiveRagService.get().classifyQuery(request.question());
            ragStrategy = strategy.name();

            if (strategy == AdaptiveRagService.RagStrategy.DIRECT) {
                String answer = llmClient.chat(directSystemPrompt(profile), request.question(),
                        request.temperature(), request.topP());
                long duration = System.currentTimeMillis() - start;
                log.info("Adaptive RAG DIRECT en {}ms", duration);
                return new QueryResponse(answer, List.of(), duration,
                        false, false, false, 0, null,
                        false, false, false, ragStrategy,
                        false, false, false, false).withContextChars(0);
            }
            if (strategy == AdaptiveRagService.RagStrategy.AGENTIC) {
                forceAgentic = true;
            }
        }

        // ── 2. Conversational RAG : contextualisation de la question ──────
        String retrievalQuestion = request.question();
        boolean conversationalApplied = false;
        boolean conversationalActive = RagOverrides.resolve(ov.conversational(), conversationalRagService.isPresent())
                && request.conversationHistory() != null && !request.conversationHistory().isEmpty();

        if (conversationalActive) {
            String standalone = conversationalRagService.get()
                    .contextualizeQuestion(request.question(), request.conversationHistory());
            if (!standalone.equals(request.question())) {
                retrievalQuestion = standalone;
                conversationalApplied = true;
            }
        }

        // ── 3. Retrieval ───────────────────────────────────────────────────
        RagContext ctx = retrieveContext(request, retrievalQuestion, ov);

        // ── 4. Corrective RAG : filtrage des chunks non pertinents ─────────
        //       (+ retrieval complémentaire si trop peu de chunks pertinents)
        boolean correctiveApplied = false;

        if (RagOverrides.resolve(ov.corrective(), correctiveRagService.isPresent()) && !ctx.contextChunks().isEmpty()) {
            boolean useHybrid = RagOverrides.resolve(ov.hybrid(), hybridSearchService.isPresent());
            CorrectiveOutcome outcome = applyCorrectiveRag(request, retrievalQuestion, ctx, useHybrid);
            ctx = outcome.ctx();
            correctiveApplied = outcome.applied();
        }

        // ── 4.5. Context Compression : extraction des passages pertinents ──
        boolean compressionApplied = false;

        if (RagOverrides.resolve(ov.compression(), contextCompressionService.isPresent()) && !ctx.contextChunks().isEmpty()) {
            ContextCompressionService.CompressionResult cr =
                    contextCompressionService.get().compress(retrievalQuestion, ctx.contextChunks());
            ctx = buildRagContext(
                    cr.compressedTexts(),
                    filterByIndices(ctx.chunkMetadatas(), cr.keptIndices()),
                    filterByIndices(ctx.chunkDistances(), cr.keptIndices()),
                    ctx.rerankScores()  != null ? filterByIndices(ctx.rerankScores(), cr.keptIndices())  : null,
                    ctx.bm25Scores()    != null ? filterByIndices(ctx.bm25Scores(), cr.keptIndices())    : null,
                    ctx.rerankApplied(), ctx.hybridApplied(),
                    ctx.multiQueryApplied(), ctx.semanticDedupApplied(), ctx.longContextApplied());
            compressionApplied = true;
        }

        // ── 5. Agentic RAG ─────────────────────────────────────────────────
        // Déclenché uniquement quand le routage adaptatif a classé la requête comme
        // AGENTIC (forceAgentic) ET que le service agentique est disponible.
        if (agenticRagService.isPresent() && forceAgentic) {
            RetrievalFilterResolver.ResolvedFilter filter = resolveFilter(request, collectionNameOf(request));
            QueryResponse agenticResp = filter.active()
                    ? agenticRagService.get().query(request,
                            ctx.contextChunks(), ctx.chunkMetadatas(), ctx.chunkDistances(),
                            ctx.rerankApplied(), ctx.hybridApplied(), null, filter)
                    : agenticRagService.get().query(request,
                            ctx.contextChunks(), ctx.chunkMetadatas(), ctx.chunkDistances(),
                            ctx.rerankApplied(), ctx.hybridApplied());
            long duration = System.currentTimeMillis() - start;
            return new QueryResponse(
                    agenticResp.answer(), agenticResp.sources(), duration,
                    agenticResp.rerankApplied(), agenticResp.hybridSearchApplied(),
                    true, agenticResp.agenticIterations(), agenticResp.agenticStopReason(),
                    conversationalApplied, correctiveApplied, false,
                    ragStrategy.equals("STANDARD") ? "AGENTIC" : ragStrategy,
                    ctx.multiQueryApplied(), compressionApplied, ctx.semanticDedupApplied(), ctx.longContextApplied())
                    .withContextChars(agenticResp.contextChars())
                    .withCitations(agenticResp.answer(), agenticResp.citations());
        }

        // ── 6. Génération (standard ou Self-RAG) ───────────────────────────
        String userMessage = buildUserMessage(request, conversationalActive);
        ctx = fitContextToBudget(ctx, profile, userMessage,
                RagOverrides.resolve(ov.selfRag(), selfRagService.isPresent()));
        String answer;
        boolean selfRagApplied = false;

        if (ctx.contextChunks().isEmpty()) {
            answer = NO_RELEVANT_CONTEXT;
        } else {
            RagPromptFormat.RagPrompt prompt = ragPrompt(profile, ctx.contextBlock(), userMessage);

            if (RagOverrides.resolve(ov.selfRag(), selfRagService.isPresent())) {
                SelfRagService.SelfRagResult result = selfRagService.get()
                        .reflect(retrievalQuestion, ctx.contextChunks(), prompt.system(), prompt.user(),
                                request.temperature(), request.topP());
                answer = result.answer();
                selfRagApplied = result.reflectionApplied();
            } else {
                answer = llmClient.chat(prompt.system(), prompt.user(),
                        request.temperature(), request.topP());
            }
        }

        long duration = System.currentTimeMillis() - start;
        log.info("Query RAG en {}ms, {} sources, hybrid={}, rerank={}, multiQuery={}, semanticDedup=N/A, "
                + "longContext={}, corrective={}, compression={}, conversational={}, selfRag={}",
                duration, ctx.sources().size(), ctx.hybridApplied(), ctx.rerankApplied(),
                ctx.multiQueryApplied(), ctx.longContextApplied(),
                correctiveApplied, compressionApplied, conversationalApplied, selfRagApplied);

        QueryResponse response = new QueryResponse(answer, ctx.sources(), duration,
                ctx.rerankApplied(), ctx.hybridApplied(), false, 0, null,
                conversationalApplied, correctiveApplied, selfRagApplied, ragStrategy,
                ctx.multiQueryApplied(), compressionApplied, ctx.semanticDedupApplied(), ctx.longContextApplied());
        return withVerifiedCitations(response.withContextChars(contextChars(ctx)), ctx.contextChunks(), true);
    }

    /**
     * Métadonnées du pipeline émises dans l'événement SSE {@code done}.
     * Sérialisées via Jackson ; les champs {@code null} sont omis.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record PipelineMeta(
            boolean conversationalApplied,
            boolean correctiveApplied,
            boolean selfRagApplied,
            String ragStrategy,
            boolean rerankApplied,
            boolean hybridSearchApplied,
            boolean multiQueryApplied,
            boolean semanticDedupApplied,
            boolean longContextApplied,
            boolean compressionApplied,
            int chunkCount,
            /** Question autonome utilisée pour le retrieval (Conversational RAG), {@code null} sinon. */
            String rewrittenQuestion,
            int agenticIterations,
            String agenticStopReason,
            /** Scores de réflexion Self-RAG (ISREL/ISSUP/ISUSE), {@code null} si non évalué. */
            String selfRagScores,
            /** Chronologie des étapes du pipeline (durée serveur + compteurs), pour la timeline du Trace. */
            List<StageTrace> stages,
            /** Taille (caractères) du contexte récupéré injecté dans le prompt — budget d'entrée
             *  estimé côté client (~4 caractères/token). 0 en mode DIRECT / sans contexte. */
            int contextChars,
            /** Vérification des citations de la réponse streamée, {@code null} si non effectuée. */
            CitationReport citations
    ) {
        PipelineMeta(boolean conversationalApplied, boolean correctiveApplied, boolean selfRagApplied,
                     String ragStrategy, boolean rerankApplied, boolean hybridSearchApplied,
                     boolean multiQueryApplied, boolean semanticDedupApplied, boolean longContextApplied,
                     boolean compressionApplied, int chunkCount, String rewrittenQuestion,
                     int agenticIterations, String agenticStopReason, String selfRagScores,
                     List<StageTrace> stages, int contextChars) {
            this(conversationalApplied, correctiveApplied, selfRagApplied, ragStrategy, rerankApplied,
                    hybridSearchApplied, multiQueryApplied, semanticDedupApplied, longContextApplied,
                    compressionApplied, chunkCount, rewrittenQuestion, agenticIterations, agenticStopReason,
                    selfRagScores, stages, contextChars, null);
        }

        /** Variante sans timeline (chemins directs). */
        PipelineMeta(boolean conversationalApplied, boolean correctiveApplied, boolean selfRagApplied,
                     String ragStrategy, boolean rerankApplied, boolean hybridSearchApplied,
                     boolean multiQueryApplied, boolean semanticDedupApplied, boolean longContextApplied,
                     boolean compressionApplied, int chunkCount, String rewrittenQuestion,
                     int agenticIterations, String agenticStopReason, String selfRagScores) {
            this(conversationalApplied, correctiveApplied, selfRagApplied, ragStrategy, rerankApplied,
                    hybridSearchApplied, multiQueryApplied, semanticDedupApplied, longContextApplied,
                    compressionApplied, chunkCount, rewrittenQuestion, agenticIterations, agenticStopReason,
                    selfRagScores, null, 0);
        }
    }

    /**
     * Une étape du pipeline mesurée côté serveur pour la timeline du panneau Trace.
     *
     * @param stage      identifiant de l'étape (routing, retrieval, grading, compression, agentic, generation…)
     * @param durationMs durée serveur de l'étape (isole le temps par phase, sans jitter réseau)
     * @param inCount    cardinalité en entrée ({@code null} si non pertinent) — ex. chunks avant filtrage
     * @param outCount   cardinalité en sortie ({@code null} si non pertinent) — ex. chunks après filtrage
     * @param detail     précision optionnelle (stratégie retenue, scores…)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record StageTrace(String stage, long durationMs, Integer inCount, Integer outCount, String detail) {}

    /**
     * Streaming SSE token par token. Émet : {@code stage}* → {@code sources} →
     * ({@code replace}? {@code token}*)* → {@code done} | {@code error}.
     *
     * <p>Tout le pipeline non-streaming est désormais porté : Adaptive RAG (routage
     * DIRECT/STANDARD/AGENTIC), Conversational, Corrective, Compression, Agentic (boucle
     * ReAct, réponse émise en un bloc à la fin) et Self-RAG (le brouillon est streamé
     * normalement, puis auto-évalué ; s'il est raffiné, un événement {@code replace}
     * demande au client d'effacer le brouillon avant de streamer la version raffinée).</p>
     *
     * <p>Les événements {@code stage} tracent l'étape en cours (routing, retrieval,
     * grading, agentic_search…) : ils donnent au client la visibilité sur le pipeline et
     * servent de keep-alive pendant les étapes longues (boucle agentique sur CPU).</p>
     *
     * <p>L'événement {@code done} contient un JSON {@link PipelineMeta}.</p>
     */
    public Flux<ServerSentEvent<String>> queryStream(QueryRequest rawRequest) {
        // Profil du modèle actif résolu à l'entrée, comme sur le chemin non-streaming.
        ModelProfile profile = activeModelProfile.current();
        QueryRequest request = profile.applyTo(rawRequest);

        // Direct LLM mode (RAG disabled by caller)
        if (Boolean.FALSE.equals(request.useRag())) {
            return Mono.fromCallable(() -> llmClient.chatStream(
                            directSystemPrompt(profile), request.question(),
                            request.temperature(), request.topP()))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(tokenFlux -> {
                        ServerSentEvent<String> sourcesEvent = ServerSentEvent.<String>builder()
                                .event("sources").data("[]").build();
                        Flux<ServerSentEvent<String>> tokens = tokenFlux
                                .timeout(streamTimeout)
                                .map(t -> ServerSentEvent.<String>builder().event("token").data(t).build());
                        ServerSentEvent<String> doneEvent = doneEvent(new PipelineMeta(
                                false, false, false, "DIRECT", false, false, false, false, false, false,
                                0, null, 0, null, null));
                        return Flux.concat(Flux.just(sourcesEvent), tokens, Flux.just(doneEvent));
                    })
                    .onErrorResume(e -> {
                        log.error("Erreur streaming direct: {}", e.getMessage());
                        return Flux.just(errorEvent(e));
                    });
        }

        // Pipeline RAG complet : émetteur bloquant sur boundedElastic. Flux.create permet
        // d'émettre des événements au fil du pipeline (stages, boucle agentique, passes
        // Self-RAG) là où l'ancien Mono.fromCallable ne pouvait rien émettre avant la fin
        // du setup — le client restait silencieux pendant tout le retrieval.
        return Flux.<ServerSentEvent<String>>create(sink -> {
                    try {
                        runStreamPipeline(request, profile, sink);
                    } catch (Exception e) {
                        log.error("Erreur streaming RAG: {}", e.getMessage());
                        if (!sink.isCancelled()) sink.next(errorEvent(e));
                    } finally {
                        sink.complete();
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Corps du pipeline RAG streaming — exécuté de façon bloquante sur boundedElastic.
     *
     * @param profile profil du modèle actif résolu par {@link #queryStream} ; la requête reçue
     *                porte déjà ses paramètres de génération arbitrés
     */
    private void runStreamPipeline(QueryRequest request, ModelProfile profile,
                                   FluxSink<ServerSentEvent<String>> sink) {
        // Surcharges par requête (toggles Playground / comparaison A/B) : chaque module
        // optionnel est résolu via RagOverrides.resolve, exactement comme le chemin non-streaming.
        RagOverrides ov = request.overrides() != null ? request.overrides() : RagOverrides.NONE;
        // Timeline serveur : durée + compteurs par étape, remontés dans l'événement done.
        List<StageTrace> trace = new ArrayList<>();

        // ── 1. Adaptive RAG : routage ──────────────────────────────────────
        String ragStrategy = "STANDARD";
        boolean forceAgentic = agenticAlways();
        if (RagOverrides.resolve(ov.adaptive(), adaptiveRagService.isPresent())) {
            long t0 = System.currentTimeMillis();
            emitStage(sink, "routing", null, null);
            AdaptiveRagService.RagStrategy strategy = adaptiveRagService.get().classifyQuery(request.question());
            ragStrategy = strategy.name();
            trace.add(new StageTrace("routing", System.currentTimeMillis() - t0, null, null, strategy.name()));

            if (strategy == AdaptiveRagService.RagStrategy.DIRECT) {
                sink.next(ServerSentEvent.<String>builder().event("sources").data("[]").build());
                long tg = System.currentTimeMillis();
                forwardTokens(sink, llmClient.chatStream(directSystemPrompt(profile), request.question(),
                        request.temperature(), request.topP()));
                trace.add(new StageTrace("generation", System.currentTimeMillis() - tg, null, null, null));
                sink.next(doneEvent(new PipelineMeta(false, false, false, "DIRECT",
                        false, false, false, false, false, false, 0, null, 0, null, null, trace, 0)));
                return;
            }
            // Comme en non-streaming : AGENTIC sans service agentique → dégradation STANDARD
            // (la stratégie affichée reste AGENTIC, cf. query()).
            // « || » : comme sur le chemin JSON, le routage peut AJOUTER le mode agentique, jamais
            // retirer celui qu'impose spectra.agentic-rag.always. L'affectation simple faisait
            // répondre le streaming par le pipeline standard là où le JSON passait en agentique.
            forceAgentic = forceAgentic
                    || (strategy == AdaptiveRagService.RagStrategy.AGENTIC && agenticRagService.isPresent());
        }

        // ── 2. Conversational RAG : contextualisation de la question ──────
        String retrievalQuestion = request.question();
        boolean conversationalApplied = false;
        boolean conversationalActive = RagOverrides.resolve(ov.conversational(), conversationalRagService.isPresent())
                && request.conversationHistory() != null && !request.conversationHistory().isEmpty();
        if (conversationalActive) {
            long t0 = System.currentTimeMillis();
            emitStage(sink, "rewriting", null, null);
            String standalone = conversationalRagService.get()
                    .contextualizeQuestion(request.question(), request.conversationHistory());
            if (!standalone.equals(request.question())) {
                retrievalQuestion = standalone;
                conversationalApplied = true;
            }
            trace.add(new StageTrace("rewriting", System.currentTimeMillis() - t0, null, null,
                    conversationalApplied ? "rephrased" : "unchanged"));
        }
        String rewrittenQuestion = conversationalApplied ? retrievalQuestion : null;

        // ── 3. Retrieval ───────────────────────────────────────────────────
        long tRetrieval = System.currentTimeMillis();
        emitStage(sink, "retrieval", null, null);
        RagContext ctx = retrieveContext(request, retrievalQuestion, ov);
        trace.add(new StageTrace("retrieval", System.currentTimeMillis() - tRetrieval,
                null, ctx.contextChunks().size(), null));

        // ── 4. Corrective RAG ──────────────────────────────────────────────
        boolean correctiveApplied = false;
        if (RagOverrides.resolve(ov.corrective(), correctiveRagService.isPresent()) && !ctx.contextChunks().isEmpty()) {
            long t0 = System.currentTimeMillis();
            int before = ctx.contextChunks().size();
            emitStage(sink, "grading", null, null);
            boolean useHybrid = RagOverrides.resolve(ov.hybrid(), hybridSearchService.isPresent());
            CorrectiveOutcome outcome = applyCorrectiveRag(request, retrievalQuestion, ctx, useHybrid);
            ctx = outcome.ctx();
            correctiveApplied = outcome.applied();
            trace.add(new StageTrace("grading", System.currentTimeMillis() - t0,
                    before, ctx.contextChunks().size(), null));
        }

        // ── 4.5. Context Compression ───────────────────────────────────────
        boolean compressionApplied = false;
        if (RagOverrides.resolve(ov.compression(), contextCompressionService.isPresent()) && !ctx.contextChunks().isEmpty()) {
            long t0 = System.currentTimeMillis();
            int before = ctx.contextChunks().size();
            emitStage(sink, "compression", null, null);
            ContextCompressionService.CompressionResult cr =
                    contextCompressionService.get().compress(retrievalQuestion, ctx.contextChunks());
            ctx = buildRagContext(
                    cr.compressedTexts(),
                    filterByIndices(ctx.chunkMetadatas(), cr.keptIndices()),
                    filterByIndices(ctx.chunkDistances(), cr.keptIndices()),
                    ctx.rerankScores()  != null ? filterByIndices(ctx.rerankScores(), cr.keptIndices())  : null,
                    ctx.bm25Scores()    != null ? filterByIndices(ctx.bm25Scores(), cr.keptIndices())    : null,
                    ctx.rerankApplied(), ctx.hybridApplied(),
                    ctx.multiQueryApplied(), ctx.semanticDedupApplied(), ctx.longContextApplied());
            compressionApplied = true;
            trace.add(new StageTrace("compression", System.currentTimeMillis() - t0,
                    before, ctx.contextChunks().size(), null));
        }

        // ── 5. Agentic RAG : boucle ReAct ──────────────────────────────────
        // La réponse est produite PAR la boucle (dernier appel ReAct) : elle ne peut pas
        // être streamée token par token — elle est émise en un bloc à la fin. Les stages
        // agentic_search (une par itération, avec la requête reformulée) donnent la
        // visibilité sur le raisonnement et maintiennent la connexion active.
        if (forceAgentic) {
            long t0 = System.currentTimeMillis();
            RetrievalFilterResolver.ResolvedFilter filter = resolveFilter(request, collectionNameOf(request));
            AgenticRagService.SearchProgressListener progress =
                    (iteration, query) -> emitStage(sink, "agentic_search", iteration, query);
            QueryResponse resp = filter.active()
                    ? agenticRagService.get().query(request, ctx.contextChunks(), ctx.chunkMetadatas(),
                            ctx.chunkDistances(), ctx.rerankApplied(), ctx.hybridApplied(), progress, filter)
                    : agenticRagService.get().query(request, ctx.contextChunks(), ctx.chunkMetadatas(),
                            ctx.chunkDistances(), ctx.rerankApplied(), ctx.hybridApplied(), progress);
            trace.add(new StageTrace("agentic", System.currentTimeMillis() - t0,
                    null, resp.agenticIterations(),
                    resp.agenticStopReason() != null ? resp.agenticStopReason().name() : null));
            sink.next(sourcesEvent(resp.sources()));
            if (resp.answer() != null && !resp.answer().isEmpty() && !sink.isCancelled()) {
                sink.next(ServerSentEvent.<String>builder().event("token").data(resp.answer()).build());
            }
            sink.next(doneEvent(new PipelineMeta(
                    conversationalApplied, correctiveApplied, false, "AGENTIC",
                    resp.rerankApplied(), resp.hybridSearchApplied(),
                    ctx.multiQueryApplied(), ctx.semanticDedupApplied(), ctx.longContextApplied(),
                    compressionApplied, resp.sources().size(), rewrittenQuestion,
                    resp.agenticIterations(),
                    resp.agenticStopReason() != null ? resp.agenticStopReason().name() : null,
                    null, trace, resp.contextChars() != null ? resp.contextChars() : 0, resp.citations())));
            return;
        }

        // ── 6. Sources + génération (standard ou Self-RAG) ─────────────────
        String userMessage = buildUserMessage(request, conversationalActive);
        ctx = fitContextToBudget(ctx, profile, userMessage,
                RagOverrides.resolve(ov.selfRag(), selfRagService.isPresent()));
        sink.next(sourcesEvent(ctx.sources()));

        if (ctx.contextChunks().isEmpty()) {
            sink.next(ServerSentEvent.<String>builder().event("token")
                    .data(NO_RELEVANT_CONTEXT).build());
            sink.next(doneEvent(new PipelineMeta(
                    conversationalApplied, correctiveApplied, false, ragStrategy,
                    ctx.rerankApplied(), ctx.hybridApplied(), ctx.multiQueryApplied(),
                    ctx.semanticDedupApplied(), ctx.longContextApplied(), compressionApplied,
                    0, rewrittenQuestion, 0, null, null, trace, 0)));
            return;
        }

        RagPromptFormat.RagPrompt prompt = ragPrompt(profile, ctx.contextBlock(), userMessage);
        boolean selfRagApplied = false;
        String selfRagScores = null;
        String finalAnswer;
        long tGen = System.currentTimeMillis();

        if (RagOverrides.resolve(ov.selfRag(), selfRagService.isPresent())) {
            // Self-RAG streaming : le brouillon est streamé normalement (TTFT préservé)
            // puis auto-évalué. Si un raffinement s'impose, l'événement replace demande
            // au client d'effacer le brouillon avant de streamer la version raffinée.
            SelfRagService selfRag = selfRagService.get();
            String draft = forwardTokens(sink, llmClient.chatStream(prompt.system(), prompt.user(),
                    request.temperature(), request.topP()));
            finalAnswer = draft;
            if (sink.isCancelled()) return;
            trace.add(new StageTrace("generation", System.currentTimeMillis() - tGen, null, null, null));

            long tReflect = System.currentTimeMillis();
            emitStage(sink, "reflection", null, null);
            SelfRagService.ReflectionScores scores = selfRag.evaluate(retrievalQuestion, ctx.contextChunks(), draft);
            selfRagScores = formatScores(scores);

            if (selfRag.requiresRefinement(scores) && selfRag.maxReflectionIterations() > 0) {
                sink.next(ServerSentEvent.<String>builder().event("replace").data("{}").build());
                emitStage(sink, "refining", null, null);
                String refined = forwardTokens(sink, llmClient.chatStream(
                        selfRag.refineSystemPrompt(prompt.system()), prompt.user(),
                        request.temperature(), request.topP()));
                finalAnswer = refined;
                if (!sink.isCancelled()) {
                    selfRagScores = formatScores(selfRag.evaluate(retrievalQuestion, ctx.contextChunks(), refined));
                }
                selfRagApplied = true;
            }
            trace.add(new StageTrace("reflection", System.currentTimeMillis() - tReflect, null, null, selfRagScores));
        } else {
            finalAnswer = forwardTokens(sink, llmClient.chatStream(prompt.system(), prompt.user(),
                    request.temperature(), request.topP()));
            trace.add(new StageTrace("generation", System.currentTimeMillis() - tGen, null, null, null));
        }

        // Réponse déjà émise : le rapport la qualifie, sans la modifier (pas de mode strict ici).
        CitationReport citations = null;
        if (!sink.isCancelled() && citationVerifier.filter(CitationVerifier::isAvailable).isPresent()) {
            long tCite = System.currentTimeMillis();
            emitStage(sink, "citations", null, null);
            citations = verifyCitations(finalAnswer, ctx.contextChunks()).orElse(null);
            trace.add(new StageTrace("citations", System.currentTimeMillis() - tCite,
                    citations != null ? citations.citedSentences() : null,
                    citations != null ? citations.supportedSentences() : null, null));
        }

        sink.next(doneEvent(new PipelineMeta(
                conversationalApplied, correctiveApplied, selfRagApplied, ragStrategy,
                ctx.rerankApplied(), ctx.hybridApplied(), ctx.multiQueryApplied(),
                ctx.semanticDedupApplied(), ctx.longContextApplied(), compressionApplied,
                ctx.contextChunks().size(), rewrittenQuestion, 0, null, selfRagScores, trace,
                contextChars(ctx), citations)));
    }

    // ── Helpers SSE ────────────────────────────────────────────────────────────

    /**
     * Consomme un flux de tokens de façon bloquante en les relayant au sink SSE, et
     * retourne la réponse complète concaténée. La déconnexion du client (cancel) est
     * détectée par polling et dispose la génération LLM ; timeout d'inactivité
     * ({@code streamTimeout}) et erreurs LLM sont propagés à l'appelant.
     */
    private String forwardTokens(FluxSink<ServerSentEvent<String>> sink, Flux<String> tokens) {
        StringBuilder full = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Disposable subscription = tokens.timeout(streamTimeout).subscribe(
                t -> {
                    full.append(t);
                    if (!sink.isCancelled()) {
                        sink.next(ServerSentEvent.<String>builder().event("token").data(t).build());
                    }
                },
                e -> { failure.set(e); latch.countDown(); },
                latch::countDown);
        try {
            while (!latch.await(500, TimeUnit.MILLISECONDS)) {
                if (sink.isCancelled()) {
                    subscription.dispose();
                    return full.toString();
                }
            }
        } catch (InterruptedException ie) {
            subscription.dispose();
            Thread.currentThread().interrupt();
            return full.toString();
        }
        Throwable e = failure.get();
        if (e != null) throw Exceptions.propagate(e);
        return full.toString();
    }

    /**
     * Émet un événement SSE {@code stage} décrivant l'étape de pipeline en cours —
     * visibilité côté client et keep-alive pendant les étapes longues.
     */
    private void emitStage(FluxSink<ServerSentEvent<String>> sink, String stage,
                           Integer iteration, String query) {
        if (sink.isCancelled()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stage", stage);
        if (iteration != null) payload.put("iteration", iteration);
        if (query != null) payload.put("query", query);
        try {
            sink.next(ServerSentEvent.<String>builder().event("stage")
                    .data(objectMapper.writeValueAsString(payload)).build());
        } catch (JsonProcessingException e) {
            // étape purement informative — jamais bloquante
        }
    }

    private ServerSentEvent<String> sourcesEvent(List<QueryResponse.Source> sources) {
        try {
            return ServerSentEvent.<String>builder().event("sources")
                    .data(objectMapper.writeValueAsString(sources)).build();
        } catch (JsonProcessingException e) {
            return ServerSentEvent.<String>builder().event("sources").data("[]").build();
        }
    }

    /** Somme des caractères des chunks de contexte injectés — budget d'entrée du prompt. */
    private static int contextChars(RagContext ctx) {
        return ctx.contextChunks().stream().mapToInt(c -> c != null ? c.length() : 0).sum();
    }

    /** Formate les scores de réflexion Self-RAG pour l'événement {@code done}. */
    private static String formatScores(SelfRagService.ReflectionScores scores) {
        return scores.isRel() + "/" + scores.isSup() + "/" + scores.isUse();
    }

    /**
     * Construit l'événement SSE {@code done} contenant les métadonnées du pipeline,
     * sérialisées via Jackson (l'assemblage manuel de JSON cassait le parsing côté
     * client dès qu'une valeur contenait un caractère à échapper).
     */
    private ServerSentEvent<String> doneEvent(PipelineMeta meta) {
        recordStageTimers(meta.stages());
        String json;
        try {
            json = objectMapper.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            json = "{\"ragStrategy\":\"" + meta.ragStrategy() + "\"}";
        }
        return ServerSentEvent.<String>builder().event("done").data(json).build();
    }

    /**
     * Publie la durée de chaque étape du pipeline en timer Micrometer
     * {@code spectra.rag.stage{stage=...}} : la timeline par requête devient de
     * l'observabilité agrégée (p95 retrieval vs génération) dans Prometheus/Grafana.
     * Point de passage unique — appelé à l'émission de l'événement {@code done}.
     */
    private void recordStageTimers(List<StageTrace> stages) {
        if (stages == null) return;
        for (StageTrace st : stages) {
            meterRegistry.timer("spectra.rag.stage", "stage", st.stage())
                    .record(st.durationMs(), TimeUnit.MILLISECONDS);
        }
    }

    /** Construit l'événement SSE {@code error} avec un message JSON toujours valide. */
    private ServerSentEvent<String> errorEvent(Throwable e) {
        String msg = e.getMessage() != null ? e.getMessage() : "Erreur interne";
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("message", msg));
        } catch (JsonProcessingException ex) {
            json = "{\"message\":\"Erreur interne\"}";
        }
        return ServerSentEvent.<String>builder().event("error").data(json).build();
    }

    // ── Retrieval ──────────────────────────────────────────────────────────────

    /** Retrieval avec la question originale de la requête. */
    public RagContext retrieveContext(QueryRequest request) {
        return retrieveContext(request, request.question());
    }

    /**
     * Retrieval avec une question de recherche potentiellement reformulée
     * (ex. par le Conversational RAG ou l'Agentic RAG).
     */
    public RagContext retrieveContext(QueryRequest request, String retrievalQuestion) {
        return retrieveContext(request, retrievalQuestion, RagOverrides.NONE);
    }

    /** Retrieval avec surcharges par requête (cf. {@link #query(QueryRequest, RagOverrides)}). */
    public RagContext retrieveContext(QueryRequest request, String retrievalQuestion, RagOverrides overrides) {
        try (var ignored = collectionLease(collectionNameOf(request))) {
            return retrieveContextAdmitted(request, retrievalQuestion, overrides);
        }
    }

    private RagContext retrieveContextAdmitted(QueryRequest request, String retrievalQuestion, RagOverrides overrides) {
        RagOverrides ov = overrides != null ? overrides : RagOverrides.NONE;
        // « utilisable », pas « présent » : le moteur ONNX enregistre son bean même sans artefact
        // (pour que /api/status en publie la cause). Se fier à la présence faisait sur-extraire
        // topCandidates chunks à chaque requête pour un reranking qui allait échouer.
        boolean useReranker   = RagOverrides.resolve(ov.rerank(), isRerankerUsable());
        boolean useHybrid     = RagOverrides.resolve(ov.hybrid(), hybridSearchService.isPresent());
        boolean useMultiQuery = RagOverrides.resolve(ov.multiQuery(), multiQueryService.isPresent());

        String collectionName = request.collection() != null ? request.collection()
                : (props.chromadb() != null ? props.chromadb().effectiveCollection() : COLLECTION_NAME);
        String collectionId = chromaDbClient.getOrCreateCollection(collectionName);

        int retrieveCount = useReranker
                ? Math.max(request.topCandidates(), request.maxContextChunks())
                : request.maxContextChunks();

        // Filtre de documents : appliqué AVANT le classement, des deux côtés (vecteur et BM25).
        RetrievalFilterResolver.ResolvedFilter filter = resolveFilter(request, collectionName);
        if (filter.matchesNothing()) {
            log.info("Filtre de recherche : aucun document retenu dans '{}'", collectionName);
            return buildRagContext(List.of(), List.of(), List.of(), null, null,
                    false, false, false, false, false);
        }

        // ── 1. Long-context bypass ─────────────────────────────────────────
        // Charge tout le corpus : incompatible avec un filtre, qui passe donc par le retrieval.
        if (!filter.active() && props.longContextRag() != null && props.longContextRag().isEnabled()) {
            int maxChunks = props.longContextRag().effectiveMaxCollectionChunks();
            try {
                int collectionSize = chromaDbClient.count(collectionId);
                if (collectionSize > 0 && collectionSize <= maxChunks) {
                    RagContext fullContext = buildFullContextResult(collectionId);
                    // null = corpus au-delà du budget de tokens → retrieval standard
                    if (fullContext != null) {
                        log.info("Long-context RAG : {} chunks ≤ {} → chargement intégral sans retrieval vectoriel",
                                collectionSize, maxChunks);
                        return fullContext;
                    }
                }
            } catch (Exception e) {
                log.warn("Long-context RAG : erreur lors du comptage, fallback retrieval standard — {}", e.getMessage());
            }
        }

        // ── 2. Retrieval : single-query ou multi-query ─────────────────────
        List<String>              allChunks;
        List<Map<String, String>> allMetadatas;
        List<Double>              allDistances;
        List<Float>               allBm25Scores;
        boolean hybridApplied = false;
        boolean multiQueryApplied = false;

        if (useMultiQuery) {
            try {
                List<String> queries = multiQueryService.get().generateQueries(retrievalQuestion);
                if (queries.size() > 1) {
                    MultiQueryMerge merged = executeMultiQueryRetrieval(
                            queries, collectionId, collectionName, retrieveCount, useHybrid, filter);
                    allChunks      = merged.chunks();
                    allMetadatas   = merged.metadatas();
                    allDistances   = merged.distances();
                    allBm25Scores  = merged.bm25Scores();
                    hybridApplied  = merged.hybridApplied();
                    multiQueryApplied = true;
                } else {
                    SingleQueryResult r = executeSingleQuery(retrievalQuestion, collectionId, collectionName, retrieveCount, useHybrid, filter);
                    allChunks = r.chunks(); allMetadatas = r.metadatas();
                    allDistances = r.distances(); allBm25Scores = r.bm25Scores();
                    hybridApplied = r.hybridApplied();
                }
            } catch (Exception e) {
                log.warn("Multi-query échoué, fallback retrieval simple: {}", e.getMessage());
                SingleQueryResult r = executeSingleQuery(retrievalQuestion, collectionId, collectionName, retrieveCount, useHybrid, filter);
                allChunks = r.chunks(); allMetadatas = r.metadatas();
                allDistances = r.distances(); allBm25Scores = r.bm25Scores();
                hybridApplied = r.hybridApplied();
            }
        } else {
            SingleQueryResult r = executeSingleQuery(retrievalQuestion, collectionId, collectionName, retrieveCount, useHybrid, filter);
            allChunks = r.chunks(); allMetadatas = r.metadatas();
            allDistances = r.distances(); allBm25Scores = r.bm25Scores();
            hybridApplied = r.hybridApplied();
        }

        // ── 2 bis. Expansion par entités (opt-in) ────────────────────────────
        if (props.rag() != null && props.rag().entityExpansionEnabled()) {
            Candidates expanded = expandByEntities(retrievalQuestion, collectionId, filter,
                    new Candidates(allChunks, allMetadatas, allDistances, allBm25Scores));
            allChunks     = expanded.chunks();
            allMetadatas  = expanded.metadatas();
            allDistances  = expanded.distances();
            allBm25Scores = expanded.bm25Scores();
        }

        // ── 3. Re-ranking ──────────────────────────────────────────────────
        List<String>              contextChunks;
        List<Map<String, String>> chunkMetadatas;
        List<Double>              chunkDistances;
        List<Float>               rerankScores;
        List<Float>               bm25Scores;
        boolean rerankApplied = false;

        boolean boostGed = javaGedRanking(useReranker, useHybrid, multiQueryApplied);
        if (useReranker && !allChunks.isEmpty()) {
            try {
                // Avec le bonus GED, le reranker classe tous les candidats : le bonus s'applique
                // après lui (sinon il l'écraserait), puis on coupe à maxContextChunks.
                List<RerankerClient.RankedResult> ranked = applyRerankThreshold(rerankerClient.get()
                        .rerank(retrievalQuestion, allChunks,
                                boostGed ? allChunks.size() : request.maxContextChunks()), ov);
                if (boostGed) {
                    final List<Map<String, String>> metas = allMetadatas;
                    List<RerankerClient.RankedResult> valid = ranked.stream()
                            .filter(r -> r.index() >= 0 && r.index() < metas.size()).toList();
                    List<Integer> order = gedRanking.order(valid.stream().map(r -> metas.get(r.index())).toList());
                    ranked = limit(order.stream().map(valid::get).toList(), request.maxContextChunks());
                }
                contextChunks  = new ArrayList<>(ranked.size());
                chunkMetadatas = new ArrayList<>(ranked.size());
                chunkDistances = new ArrayList<>(ranked.size());
                rerankScores   = new ArrayList<>(ranked.size());
                bm25Scores     = new ArrayList<>(ranked.size());
                for (RerankerClient.RankedResult r : ranked) {
                    if (r.index() < 0 || r.index() >= allChunks.size()) {
                        log.warn("Re-ranker returned out-of-bounds index {} (allChunks.size={}), skipping",
                                r.index(), allChunks.size());
                        continue;
                    }
                    contextChunks.add(allChunks.get(r.index()));
                    chunkMetadatas.add(allMetadatas.get(r.index()));
                    chunkDistances.add(allDistances.get(r.index()));
                    rerankScores.add(r.score());
                    bm25Scores.add(allBm25Scores != null ? allBm25Scores.get(r.index()) : null);
                }
                rerankApplied = true;
                log.info("Re-ranking applied: {} → {} chunks", allChunks.size(), contextChunks.size());
            } catch (Exception e) {
                log.warn("Re-ranker failed, falling back to vector order: {}", e.getMessage());
                contextChunks  = limit(allChunks, request.maxContextChunks());
                chunkMetadatas = limit(allMetadatas, request.maxContextChunks());
                chunkDistances = limit(allDistances, request.maxContextChunks());
                rerankScores   = null;
                bm25Scores     = allBm25Scores != null ? limit(allBm25Scores, request.maxContextChunks()) : null;
            }
        } else {
            if (boostGed && allChunks.size() > 1) {
                List<Integer> order = gedRanking.order(allMetadatas);
                allChunks     = filterByIndices(allChunks, order);
                allMetadatas  = filterByIndices(allMetadatas, order);
                allDistances  = filterByIndices(allDistances, order);
                allBm25Scores = allBm25Scores != null ? filterByIndices(allBm25Scores, order) : null;
            }
            contextChunks  = limit(allChunks, request.maxContextChunks());
            chunkMetadatas = limit(allMetadatas, request.maxContextChunks());
            chunkDistances = limit(allDistances, request.maxContextChunks());
            rerankScores   = null;
            bm25Scores     = allBm25Scores != null ? limit(allBm25Scores, request.maxContextChunks()) : null;
        }

        // ── 4. Semantic deduplication ──────────────────────────────────────
        boolean semanticDedupApplied = false;
        String dedup = dedupStrategy(ov);
        if (dedup != null && contextChunks.size() > 1) {
            double threshold = dedupThreshold(dedup);
            List<Integer> keptIndices = "mmr".equals(dedup)
                    ? selectByMmr(collectionName, contextChunks, threshold, mmrLambda())
                    : deduplicateSemantically(contextChunks, threshold);
            if (!keptIndices.equals(identity(contextChunks.size()))) {
                int before = contextChunks.size();
                contextChunks  = filterByIndices(contextChunks, keptIndices);
                chunkMetadatas = filterByIndices(chunkMetadatas, keptIndices);
                chunkDistances = filterByIndices(chunkDistances, keptIndices);
                rerankScores   = rerankScores != null ? filterByIndices(rerankScores, keptIndices) : null;
                bm25Scores     = bm25Scores   != null ? filterByIndices(bm25Scores, keptIndices)   : null;
                semanticDedupApplied = true;
                log.info("Semantic dedup : {} → {} chunks (seuil={})", before, contextChunks.size(), threshold);
            }
        }

        // ── 5. Expansion aux chunks voisins ────────────────────────────────
        int neighborWindow = ov.neighborWindow() != null ? Math.min(RagOverrides.MAX_NEIGHBOR_WINDOW, Math.max(0, ov.neighborWindow()))
                : props.rag() != null ? props.rag().effectiveNeighborWindow() : 0;
        if (neighborWindow > 0 && !contextChunks.isEmpty()) {
            contextChunks = expandWithNeighbors(collectionId, contextChunks, chunkMetadatas, neighborWindow,
                    props.rag() != null ? props.rag().effectiveNeighborMaxChars() : 4000,
                    filter.sha256s() != null);
        }

        return buildRagContext(contextChunks, chunkMetadatas, chunkDistances,
                rerankScores, bm25Scores, rerankApplied, hybridApplied, multiQueryApplied, semanticDedupApplied, false);
    }

    // ── Helpers privés ─────────────────────────────────────────────────────────

    /** Candidats alignés index à index ({@code bm25Scores} est {@code null} hors recherche hybride). */
    private record Candidates(List<String> chunks, List<Map<String, String>> metadatas,
                              List<Double> distances, List<Float> bm25Scores) {}

    /** Identifiants retenus par question : au-delà, la requête dérive vers des termes banals. */
    private static final int ENTITY_MAX_PER_QUESTION = 3;
    /** Chunks ajoutés par identifiant : l'ordre ChromaDB n'est pas un classement, le reranker départage. */
    private static final int ENTITY_HITS_PER_ENTITY = 5;
    /** Rang d'insertion : sans reranker, les chunks trouvés par identifiant passent après le haut du classement. */
    private static final int ENTITY_INSERT_AT = 3;

    /**
     * Ajoute aux candidats les chunks qui contiennent EXACTEMENT un identifiant de la question.
     * Un chunk déjà présent n'est pas dupliqué ; une panne de la recherche exacte laisse les
     * candidats inchangés.
     */
    private Candidates expandByEntities(String question, String collectionId,
                                        RetrievalFilterResolver.ResolvedFilter filter, Candidates base) {
        List<String> entities = EntityExtractor.extract(question, ENTITY_MAX_PER_QUESTION);
        if (entities.isEmpty()) return base;
        Set<String> present = new HashSet<>(base.chunks());
        List<ChromaDbClient.ChunkHit> extra = new ArrayList<>();
        for (String entity : entities) {
            try {
                for (ChromaDbClient.ChunkHit hit : ExactMatchRetriever.find(
                        chromaDbClient, collectionId, entity, filter, ENTITY_HITS_PER_ENTITY)) {
                    if (present.add(hit.text())) extra.add(hit);
                }
            } catch (Exception e) {
                log.debug("Expansion par entité «{}» indisponible : {}", entity, e.getMessage());
            }
        }
        if (extra.isEmpty()) return base;

        int at = Math.min(ENTITY_INSERT_AT, base.chunks().size());
        List<String> chunks = new ArrayList<>(base.chunks());
        List<Map<String, String>> metas = new ArrayList<>(base.metadatas());
        List<Double> distances = new ArrayList<>(base.distances());
        List<Float> bm25 = base.bm25Scores() != null ? new ArrayList<>(base.bm25Scores()) : null;
        for (int i = 0; i < extra.size(); i++) {
            chunks.add(at + i, extra.get(i).text());
            metas.add(at + i, extra.get(i).metadata());
            distances.add(at + i, 0.0);
            if (bm25 != null) bm25.add(at + i, null);
        }
        meterRegistry.counter("spectra.rag.entity_expansion_chunks").increment(extra.size());
        log.info("Expansion par entités {} : {} chunk(s) ajouté(s) aux {} candidats", entities, extra.size(),
                base.chunks().size());
        return new Candidates(chunks, metas, distances, bm25);
    }

    /**
     * Écarte les chunks dont le score du cross-encoder est sous {@code spectra.reranker.min-score}.
     * Le cross-encoder juge la paire (question, passage) : c'est le signal le plus fiable dont
     * dispose le pipeline pour décider qu'un passage est hors sujet, bien plus que la distance
     * vectorielle, dont l'échelle varie d'un modèle et d'un corpus à l'autre.
     */
    private List<RerankerClient.RankedResult> applyRerankThreshold(List<RerankerClient.RankedResult> ranked,
                                                                   RagOverrides ov) {
        Float minScore = ov.rerankMinScore() != null ? ov.rerankMinScore()
                : props.reranker() != null ? props.reranker().minScore() : null;
        if (minScore == null) return ranked;
        List<RerankerClient.RankedResult> kept = ranked.stream().filter(r -> r.score() >= minScore).toList();
        if (kept.size() < ranked.size()) {
            meterRegistry.counter("spectra.rag.rerank.below_threshold").increment(ranked.size() - kept.size());
            log.info("Re-ranking : {} chunk(s) sous le seuil {} écarté(s)", ranked.size() - kept.size(), minScore);
        }
        return kept;
    }

    /**
     * Vérifie les citations de la réponse contre les passages servis ({@code [n]} = passage n).
     *
     * @param mayStrip {@code true} sur le chemin JSON : en mode strict, les phrases non étayées sont
     *                 retirées. En streaming, la réponse est déjà partie — le rapport la qualifie.
     */
    private QueryResponse withVerifiedCitations(QueryResponse response, List<String> passages, boolean mayStrip) {
        Optional<CitationReport> report = verifyCitations(response.answer(), passages);
        if (report.isEmpty()) return response;
        String answer = mayStrip && citationVerifier.get().strict()
                ? citationVerifier.get().withoutUnsupported(response.answer(), report.get(), UNSUPPORTED_ANSWER)
                : response.answer();
        return response.withCitations(answer, report.get());
    }

    private Optional<CitationReport> verifyCitations(String answer, List<String> passages) {
        return citationVerifier.flatMap(v -> v.verify(answer, passages));
    }

    private static final String UNSUPPORTED_ANSWER =
            "Les documents fournis ne permettent pas d'étayer une réponse à cette question.";

    private String collectionNameOf(QueryRequest request) {
        return request.collection() != null ? request.collection()
                : (props.chromadb() != null ? props.chromadb().effectiveCollection() : COLLECTION_NAME);
    }

    /** Filtre de recherche de la requête, résolu en identités de documents. */
    private RetrievalFilterResolver.ResolvedFilter resolveFilter(QueryRequest request, String collectionName) {
        RetrievalFilter filter = request.filter();
        if (filter == null || filter.isEmpty()) return RetrievalFilterResolver.ResolvedFilter.NONE;
        String defaultName = props.chromadb() != null ? props.chromadb().effectiveCollection() : COLLECTION_NAME;
        if (filterResolver.isPresent()) {
            return filterResolver.get().resolve(filter, collectionName, collectionName.equals(defaultName));
        }
        // Sans accès à la GED, seul le filtre par source est applicable : ne pas l'élargir en silence.
        if (filter.needsDocumentRecords()) {
            throw new IllegalStateException("Filtre par catégorie ou date indisponible : GED non accessible");
        }
        return new RetrievalFilterResolver.ResolvedFilter(null, new java.util.LinkedHashSet<>(filter.sources()));
    }

    /** Résultat de l'étape Corrective RAG : contexte éventuellement filtré/complété. */
    private record CorrectiveOutcome(RagContext ctx, boolean applied) {}

    /**
     * Applique le Corrective RAG : grading LLM des chunks, filtrage des non-pertinents, et —
     * si le nombre de chunks conservés tombe sous {@code spectra.corrective-rag.min-relevant-chunks}
     * — reformulation de la question puis retrieval complémentaire (un seul essai), dont les
     * nouveaux chunks sont gradés à leur tour avant d'être ajoutés au contexte.
     *
     * <p>Partagé entre {@link #query(QueryRequest, RagOverrides)} et {@link #queryStream}.</p>
     *
     * @param retrievalQuestion question utilisée pour le retrieval (éventuellement reformulée
     *                          par le Conversational RAG) — sert de base à la reformulation
     */
    private CorrectiveOutcome applyCorrectiveRag(QueryRequest request, String retrievalQuestion,
                                                 RagContext ctx, boolean useHybrid) {
        CorrectiveRagService corrective = correctiveRagService.get();
        // Question AUTONOME (reformulée par le Conversational RAG le cas échéant), celle du retrieval :
        // juger des passages contre « et pour le second ? » les écartait presque tous.
        List<Integer> keptIndices = corrective.gradeChunks(retrievalQuestion, ctx.contextChunks());

        boolean applied = false;
        RagContext result = ctx;

        if (keptIndices.size() < ctx.contextChunks().size()) {
            CorrectiveRagService.FilteredContext filtered = corrective.filterByIndices(
                    keptIndices,
                    ctx.contextChunks(), ctx.chunkMetadatas(), ctx.chunkDistances(),
                    ctx.rerankScores(), ctx.bm25Scores());
            result = rebuildContext(filtered, ctx.rerankApplied(), ctx.hybridApplied(),
                    ctx.multiQueryApplied(), ctx.semanticDedupApplied(), ctx.longContextApplied());
            applied = true;
        }

        if (keptIndices.size() < corrective.minRelevantChunks()) {
            RagContext completed = complementaryRetrieval(request, retrievalQuestion, result, corrective, useHybrid);
            if (completed != null) {
                result = completed;
                applied = true;
            }
        }
        return new CorrectiveOutcome(result, applied);
    }

    /**
     * Retrieval complémentaire du Corrective RAG : reformule la question, exécute un retrieval
     * simple (vectoriel ou hybride, sans multi-query ni re-ranking pour borner la latence),
     * grade les chunks inédits et ajoute les pertinents au contexte, borné à
     * {@code maxContextChunks}.
     *
     * @return le contexte complété, ou {@code null} si rien n'a pu être ajouté (reformulation
     *         impossible, aucun chunk nouveau, aucun jugé pertinent, ou erreur — dégradation
     *         gracieuse : le contexte courant est conservé)
     */
    private RagContext complementaryRetrieval(QueryRequest request, String retrievalQuestion,
                                              RagContext current, CorrectiveRagService corrective,
                                              boolean useHybrid) {
        Optional<String> reformulated = corrective.reformulateQuery(retrievalQuestion);
        if (reformulated.isEmpty()) return null;

        try {
            String collectionName = request.collection() != null ? request.collection()
                    : (props.chromadb() != null ? props.chromadb().effectiveCollection() : COLLECTION_NAME);
            String collectionId = chromaDbClient.getOrCreateCollection(collectionName);
            SingleQueryResult extra = executeSingleQuery(reformulated.get(), collectionId, collectionName,
                    request.maxContextChunks(), useHybrid, resolveFilter(request, collectionName));

            // Ne considérer que les chunks pas déjà présents dans le contexte courant.
            Set<String> seen = new HashSet<>(current.contextChunks());
            List<Integer> newIdx = new ArrayList<>();
            for (int i = 0; i < extra.chunks().size(); i++) {
                if (seen.add(extra.chunks().get(i))) newIdx.add(i);
            }
            if (newIdx.isEmpty()) {
                log.info("Corrective RAG : retrieval complémentaire sans chunk nouveau");
                return null;
            }

            List<String> newChunks = filterByIndices(extra.chunks(), newIdx);
            List<Integer> gradedKept = corrective.gradeChunks(retrievalQuestion, newChunks);
            if (gradedKept.isEmpty()) {
                log.info("Corrective RAG : aucun chunk complémentaire jugé pertinent");
                return null;
            }

            // Fusion : contexte conservé + nouveaux chunks pertinents (non re-rankés → score null).
            List<String>              chunks = new ArrayList<>(current.contextChunks());
            List<Map<String, String>> metas  = new ArrayList<>(current.chunkMetadatas());
            List<Double>              dists  = new ArrayList<>(current.chunkDistances());
            List<Float> rerank = current.rerankScores() != null ? new ArrayList<>(current.rerankScores()) : null;
            List<Float> bm25   = current.bm25Scores()   != null ? new ArrayList<>(current.bm25Scores())   : null;

            int before = chunks.size();
            for (int k : gradedKept) {
                if (chunks.size() >= request.maxContextChunks()) break;
                int i = newIdx.get(k);
                chunks.add(extra.chunks().get(i));
                metas.add(extra.metadatas().get(i));
                dists.add(extra.distances().get(i));
                if (rerank != null) rerank.add(null);
                if (bm25   != null) bm25.add(extra.bm25Scores() != null ? extra.bm25Scores().get(i) : null);
            }
            if (chunks.size() == before) return null;

            log.info("Corrective RAG : retrieval complémentaire — {} chunk(s) ajouté(s) au contexte",
                    chunks.size() - before);
            return buildRagContext(chunks, metas, dists, rerank, bm25,
                    current.rerankApplied(), current.hybridApplied() || extra.hybridApplied(),
                    current.multiQueryApplied(), current.semanticDedupApplied(), current.longContextApplied());
        } catch (Exception e) {
            log.warn("Corrective RAG : retrieval complémentaire échoué — {}", e.getMessage());
            return null;
        }
    }

    /**
     * Reconstruit un {@link RagContext} après filtrage par le Corrective RAG.
     */
    private RagContext rebuildContext(CorrectiveRagService.FilteredContext filtered,
                                      boolean rerankApplied, boolean hybridApplied,
                                      boolean multiQueryApplied, boolean semanticDedupApplied,
                                      boolean longContextApplied) {
        return buildRagContext(
                filtered.chunks(), filtered.metadatas(), filtered.distances(),
                filtered.rerankScores(), filtered.bm25Scores(),
                rerankApplied, hybridApplied, multiQueryApplied, semanticDedupApplied, longContextApplied);
    }

    /** Budget final partagé JSON/SSE, y compris la passe de raffinement Self-RAG éventuelle. */
    private RagContext fitContextToBudget(RagContext original, ModelProfile profile,
                                          String userMessage, boolean selfRagEnabled) {
        if (original.contextChunks().isEmpty()) return original;
        List<Integer> selected = RagPromptBudget.selectIndices(original.contextChunks().size(), llmClient,
                Integer.MAX_VALUE, indices -> {
                    RagContext candidate = selectContext(original, indices);
                    RagPromptFormat.RagPrompt prompt = ragPrompt(profile,
                            candidate.contextBlock() != null ? candidate.contextBlock() : "", userMessage);
                    String system = selfRagEnabled
                            ? selfRagService.get().refineSystemPrompt(prompt.system()) : prompt.system();
                    return system + "\n" + prompt.user();
                });
        return selectContext(original, selected);
    }

    private RagContext selectContext(RagContext original, List<Integer> indices) {
        return buildRagContext(
                filterByIndices(original.contextChunks(), indices),
                filterByIndices(original.chunkMetadatas(), indices),
                filterByIndices(original.chunkDistances(), indices),
                original.rerankScores() != null ? filterByIndices(original.rerankScores(), indices) : null,
                original.bm25Scores() != null ? filterByIndices(original.bm25Scores(), indices) : null,
                original.rerankApplied(), original.hybridApplied(), original.multiQueryApplied(),
                original.semanticDedupApplied(), original.longContextApplied());
    }

    private RagContext buildRagContext(List<String> chunks, List<Map<String, String>> metadatas,
                                       List<Double> distances, List<Float> rerankScores,
                                       List<Float> bm25Scores, boolean rerankApplied, boolean hybridApplied,
                                       boolean multiQueryApplied, boolean semanticDedupApplied,
                                       boolean longContextApplied) {
        List<QueryResponse.Source> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();

        for (int i = 0; i < chunks.size(); i++) {
            String chunkText  = chunks.get(i);
            String sourceFile = metadatas.get(i).getOrDefault("sourceFile", "inconnu");
            double distance   = distances.get(i);
            Float rerankScore = (rerankScores != null && i < rerankScores.size()) ? rerankScores.get(i) : null;
            Float bm25Score   = (bm25Scores   != null && i < bm25Scores.size())   ? bm25Scores.get(i)   : null;
            // Passage numéroté [n] : la numérotation suit l'ordre de la liste des sources renvoyée
            // au client (sources.get(i) ↔ [i+1]), pour que les citations [n] de la réponse soient
            // résolubles côté Playground vers le bon extrait. Mise en forme partagée avec la
            // génération du dataset (F14) : le modèle doit s'entraîner sur ce qu'on lui sert.
            context.append(RagPromptFormat.passage(i + 1, sourceFile, chunkText));
            sources.add(new QueryResponse.Source(
                    chunkText.length() > 200 ? chunkText.substring(0, 200) + "..." : chunkText,
                    sourceFile, distance, rerankScore, bm25Score,
                    QueryResponse.Provenance.from(metadatas.get(i), chunkText)));
        }

        String contextBlock = chunks.isEmpty() ? null : context.toString();

        return new RagContext(chunks, metadatas, distances, rerankScores, bm25Scores,
                sources, contextBlock, rerankApplied, hybridApplied, multiQueryApplied, semanticDedupApplied, longContextApplied);
    }

    /**
     * Construit le message utilisateur pour la génération.
     * Si le Conversational RAG est actif et qu'il y a un historique, préfixe l'historique.
     */
    private String buildUserMessage(QueryRequest request, boolean conversationalActive) {
        if (conversationalActive
                && conversationalRagService.isPresent()
                && request.conversationHistory() != null
                && !request.conversationHistory().isEmpty()) {
            return conversationalRagService.get()
                    .buildUserMessageWithHistory(request.question(), request.conversationHistory());
        }
        return request.question();
    }

    private <T> List<T> limit(List<T> list, int max) {
        return list.size() <= max ? list : list.subList(0, max);
    }

    // ── Helpers retrieval ──────────────────────────────────────────────────────

    /**
     * Exécute un retrieval vectoriel ou hybride pour une seule requête.
     */
    @SuppressWarnings("unchecked")
    private SingleQueryResult executeSingleQuery(String question, String collectionId,
                                                  String collectionName, int retrieveCount, boolean useHybrid,
                                                  RetrievalFilterResolver.ResolvedFilter filter) {
        try (var ignored = collectionLease(collectionName)) {
            return executeSingleQueryAdmitted(question, collectionId, collectionName, retrieveCount, useHybrid, filter);
        }
    }

    private SingleQueryResult executeSingleQueryAdmitted(String question, String collectionId,
                                                  String collectionName, int retrieveCount, boolean useHybrid,
                                                  RetrievalFilterResolver.ResolvedFilter filter) {
        RagQueryCache cache = this.ragQueryCache;
        RagQueryCache.RetrievalKey retrievalKey = null;
        if (cache != null && cache.isEnabled()) {
            long gen = cache.currentGeneration(collectionName);
            float bm25Weight = props.hybridSearch() != null ? props.hybridSearch().effectiveBm25Weight() : 1.0f;
            retrievalKey = RagQueryCache.retrievalKey(
                    collectionName, gen, question, retrieveCount, useHybrid,
                    chromaDbClient.nativeHybridEnabled(), bm25Weight, filter);
            Optional<SingleQueryResult> cached = cache.getRetrieval(retrievalKey, SingleQueryResult.class);
            if (cached.isPresent()) {
                return cached.get();
            }
        }

        List<Float> embedding;
        boolean lexicalFallback = false;
        try {
            EmbeddingContract contract = EmbeddingContract.orDefault(chromaDbClient.embeddingContract(collectionName));
            String queryText = queryGuard.queryText(question, contract);
            String modelKey = contract.model() != null && !contract.model().isBlank()
                    ? contract.model()
                    : (props.llm() != null && props.llm().embeddingModel() != null ? props.llm().embeddingModel() : "default");
            Optional<List<Float>> cachedEmb = (cache != null && cache.isEnabled())
                    ? cache.getEmbedding(modelKey, queryText)
                    : Optional.empty();
            if (cachedEmb.isPresent()) {
                embedding = cachedEmb.get();
            } else {
                embedding = embeddingService.embed(queryText);
                if (embedding == null || embedding.isEmpty()) {
                    throw new IllegalStateException("Embedding de requête absent");
                }
                if (cache != null && cache.isEnabled()) {
                    cache.putEmbedding(modelKey, queryText, embedding);
                }
            }
        } catch (ChromaDbClient.EmbeddingModelMismatchException mismatch) {
            throw mismatch;
        } catch (RuntimeException failure) {
            if (!useHybrid) throw failure;
            embedding = null;
            lexicalFallback = true;
            meterRegistry.counter("spectra.rag.retrieval.degraded", "mode", "bm25_only",
                    "reason", "embedding_unavailable").increment();
            log.warn("Retrieval dégradé BM25-only : embedding indisponible — {}", failure.getMessage());
        }

        SingleQueryResult result;
        if (useHybrid) {
            List<HybridSearchService.HybridChunk> results = lexicalFallback
                    ? hybridSearchService.get().searchLexical(question, collectionName, retrieveCount, filter)
                    : hybridSearchService.get().search(question, embedding, collectionId, collectionName,
                            retrieveCount, filter);
            result = hybridResult(results);
        } else {
            result = denseResult(FilteredVectorSearch.query(chromaDbClient, collectionId, embedding, retrieveCount, filter));
        }

        if (!lexicalFallback && retrievalKey != null && cache != null && cache.isEnabled()) {
            cache.putRetrieval(retrievalKey, result);
        }
        return result;
    }

    private static SingleQueryResult hybridResult(List<HybridSearchService.HybridChunk> results) {
        return new SingleQueryResult(results.stream().map(HybridSearchService.HybridChunk::text).toList(),
                results.stream().map(h -> h.metadata() != null ? h.metadata() : Map.of("sourceFile", h.sourceFile())).toList(),
                results.stream().map(HybridSearchService.HybridChunk::vectorDistance).toList(),
                results.stream().map(HybridSearchService.HybridChunk::bm25Score).toList(),
                results.stream().map(HybridSearchService.HybridChunk::rrfScore).toList(), !results.isEmpty());
    }

    private static SingleQueryResult denseResult(Map<String, Object> raw) {
        ChromaQueryResult result = ChromaQueryResult.from(raw);
        List<Double> rrf = new ArrayList<>(result.documents().size());
        for (int rank = 1; rank <= result.documents().size(); rank++) rrf.add(1.0 / (RRF_K + rank));
        return new SingleQueryResult(result.documents(), result.metadatas(), result.distances(), null, rrf, false);
    }

    private List<SingleQueryResult> retrieveVariants(List<String> questions, String collectionId, String collectionName,
                                                      int limit, boolean hybrid,
                                                      RetrievalFilterResolver.ResolvedFilter filter) {
        if (chromaDbClient.supportsNativeBatch() && !(hybrid && chromaDbClient.nativeHybridEnabled())) {
            try (var ignored = collectionLease(collectionName)) {
                var contract = EmbeddingContract.orDefault(chromaDbClient.embeddingContract(collectionName));
                var embeddings = embeddingService.embedBatch(
                        questions.stream().map(question -> queryGuard.queryText(question, contract)).toList());
                if (embeddings == null || embeddings.size() != questions.size()
                        || embeddings.stream().anyMatch(vector -> vector == null || vector.isEmpty())) {
                    throw new IllegalStateException("Incomplete embeddings for multi-query retrieval");
                }
                var vectors = chromaDbClient.queryVariants(collectionId, embeddings, limit, filter);
                List<SingleQueryResult> results = new ArrayList<>(questions.size());
                for (int i = 0; i < questions.size(); i++) {
                    var raw = vectors.get(i);
                    results.add(hybrid
                            ? hybridResult(hybridSearchService.get().searchWithDenseResult(
                                    questions.get(i), collectionId, collectionName, limit, filter, raw))
                            : denseResult(raw));
                }
                return results;
            } catch (RuntimeException e) {
                log.warn("Batch Qdrant unavailable, retrying multi-query retrieval individually: {}", e.getMessage());
            }
        }
        return questions.stream().map(question ->
                executeSingleQuery(question, collectionId, collectionName, limit, hybrid, filter)).toList();
    }

    /**
     * Exécute le retrieval pour chaque requête de la liste, fusionne les résultats
     * en déduplication exacte sur le texte du chunk.
     *
     * <p><b>Classement de la fusion.</b> En recherche hybride, chaque résultat porte un score
     * RRF ; les scores d'un même chunk sont SOMMÉS entre les variantes (fusion RRF standard :
     * un chunk retrouvé par plusieurs reformulations est renforcé) et le tri final se fait par
     * score RRF décroissant. Trier par distance vectorielle écraserait le classement hybride :
     * les chunks issus du BM25 seul portent une distance sentinelle (1.0) qui les reléguait
     * systématiquement en queue. En vectoriel pur, le score RRF est celui du rang vectoriel : la
     * fusion RAG-Fusion récompense ainsi un chunk retrouvé par plusieurs variantes, là où un tri
     * par meilleure distance favorisait le chunk d'une seule variante, éventuellement dérivée.
     * Repli sur la distance croissante si un résultat ne porte pas de score RRF.</p>
     *
     * <p>Le résultat est limité à {@code retrieveCount} chunks.</p>
     */
    private MultiQueryMerge executeMultiQueryRetrieval(List<String> queries, String collectionId,
                                                        String collectionName, int retrieveCount, boolean useHybrid,
                                                        RetrievalFilterResolver.ResolvedFilter filter) {
        // LinkedHashMap pour conserver l'ordre d'insertion (question originale en premier)
        Map<String, Integer> indexByText = new LinkedHashMap<>();
        List<String>              mergedChunks    = new ArrayList<>();
        List<Map<String, String>> mergedMetadatas = new ArrayList<>();
        List<Double>              mergedDistances = new ArrayList<>();
        List<Float>               mergedBm25      = new ArrayList<>();
        List<Double>              mergedRrf       = new ArrayList<>();
        boolean hybridApplied = false;
        boolean trackBm25 = true; // désactivé si un résultat n'a pas de scores BM25
        boolean trackRrf  = true; // désactivé si un résultat n'a pas de scores RRF (vectoriel pur)

        for (SingleQueryResult r : retrieveVariants(queries, collectionId, collectionName, retrieveCount, useHybrid, filter)) {
            hybridApplied = hybridApplied || r.hybridApplied();
            if (r.bm25Scores() == null) trackBm25 = false;
            if (r.rrfScores()  == null) trackRrf  = false;

            for (int i = 0; i < r.chunks().size(); i++) {
                String text = r.chunks().get(i);
                if (!indexByText.containsKey(text)) {
                    indexByText.put(text, mergedChunks.size());
                    mergedChunks.add(text);
                    mergedMetadatas.add(r.metadatas().get(i));
                    mergedDistances.add(r.distances().get(i));
                    if (trackBm25 && r.bm25Scores() != null) mergedBm25.add(r.bm25Scores().get(i));
                    if (trackRrf  && r.rrfScores()  != null) mergedRrf.add(r.rrfScores().get(i));
                } else {
                    int existingIdx = indexByText.get(text);
                    // Conserve la meilleure distance (plus faible = plus proche) pour ce chunk
                    if (r.distances().get(i) < mergedDistances.get(existingIdx)) {
                        mergedDistances.set(existingIdx, r.distances().get(i));
                    }
                    // Somme les contributions RRF des différentes variantes (fusion RRF standard)
                    if (trackRrf && r.rrfScores() != null && existingIdx < mergedRrf.size()) {
                        mergedRrf.set(existingIdx, mergedRrf.get(existingIdx) + r.rrfScores().get(i));
                    }
                }
            }
        }

        // Tri : score RRF décroissant si disponible (hybride), sinon distance croissante —
        // puis limite à retrieveCount.
        boolean sortByRrf = trackRrf && mergedRrf.size() == mergedChunks.size() && !mergedRrf.isEmpty();
        List<Integer> sortedIdx = new ArrayList<>();
        for (int i = 0; i < mergedChunks.size(); i++) sortedIdx.add(i);
        if (sortByRrf) {
            sortedIdx.sort((a, b) -> Double.compare(mergedRrf.get(b), mergedRrf.get(a)));
        } else {
            sortedIdx.sort((a, b) -> Double.compare(mergedDistances.get(a), mergedDistances.get(b)));
        }
        List<Integer> topIdx = sortedIdx.subList(0, Math.min(retrieveCount, sortedIdx.size()));

        log.info("Multi-query : {} chunks uniques fusionnés depuis {} requêtes → {} retenus",
                mergedChunks.size(), queries.size(), topIdx.size());

        return new MultiQueryMerge(
                filterByIndices(mergedChunks, topIdx),
                filterByIndices(mergedMetadatas, topIdx),
                filterByIndices(mergedDistances, topIdx),
                trackBm25 && !mergedBm25.isEmpty() ? filterByIndices(mergedBm25, topIdx) : null,
                hybridApplied);
    }

    /** Heuristique d'estimation de tokens (identique à AgenticRagService) : 1 token ≈ 4 caractères. */

    /**
     * Charge tous les documents d'une collection pour le Long-Context RAG bypass.
     *
     * <p>Retourne {@code null} si le corpus dépasse le budget
     * {@code spectra.long-context-rag.max-context-tokens} : injecter un corpus qui déborde
     * de la fenêtre du modèle tronquerait silencieusement le prompt, et un préfixe
     * arbitraire du corpus est moins pertinent qu'un retrieval vectoriel ciblé — l'appelant
     * retombe alors sur le retrieval standard.</p>
     */
    @SuppressWarnings("unchecked")
    private RagContext buildFullContextResult(String collectionId) {
        Map<String, Object> allDocs = chromaDbClient.getAllDocuments(collectionId);
        List<String>              documents = (List<String>) allDocs.get("documents");
        List<Map<String, String>> metadatas = (List<Map<String, String>>) allDocs.get("metadatas");

        if (documents == null || documents.isEmpty()) {
            log.warn("Long-context RAG : collection vide, aucun document chargé");
            return buildRagContext(List.of(), List.of(), List.of(), null, null,
                    false, false, false, false, true);
        }

        // Borné par la fenêtre réellement servie. Le repli ci-dessous protège déjà contre un
        // corpus plus gros que le budget, mais pas contre un budget plus gros que la fenêtre :
        // un corpus de 2500 tokens passait le contrôle face à un budget de 3000, pour être
        // ensuite tronqué par llama.cpp — par le DÉBUT, donc en perdant le prompt système.
        int maxContextTokens = ContextBudgetValidator.clampContextTokens(
                props.longContextRag().effectiveMaxContextTokens(), llmClient,
                "spectra.long-context-rag.max-context-tokens");
        long totalChars = 0;
        for (String doc : documents) {
            if (doc != null) totalChars += doc.length();
        }
        long estimatedTokens = TokenEstimator.estimateTokens((int) totalChars);
        if (estimatedTokens > maxContextTokens) {
            log.info("Long-context RAG : corpus estimé à ~{} tokens > budget {} → fallback retrieval standard",
                    estimatedTokens, maxContextTokens);
            return null;
        }

        // Distance 0.0 : tous les chunks sont directement pertinents (pas de filtrage vectoriel)
        List<Double> distances = new ArrayList<>(Collections.nCopies(documents.size(), 0.0));
        // Métadonnées alignées sur documents : une réponse Chroma sans metadatas (ou avec des
        // entrées nulles) provoquait un IndexOutOfBounds/NPE dans buildRagContext.
        List<Map<String, String>> safeMetadatas = new ArrayList<>(documents.size());
        for (int i = 0; i < documents.size(); i++) {
            Map<String, String> m = (metadatas != null && i < metadatas.size()) ? metadatas.get(i) : null;
            safeMetadatas.add(m != null ? m : Map.of());
        }
        return buildRagContext(documents, safeMetadatas, distances,
                null, null, false, false, false, false, true);
    }

    // ── Helpers expansion aux voisins ─────────────────────────────────────────

    /** Recouvrement minimal reconnu entre deux chunks consécutifs (overlap du chunking). */
    private static final int MIN_OVERLAP_CHARS = 16;

    /**
     * Élargit chaque passage à ses voisins immédiats dans le document ({@code chunkIndex ± d},
     * d ≤ {@code window}) : une réponse à cheval sur une frontière de chunk redevient lisible
     * d'un seul tenant. L'expansion s'arrête, dans chaque direction, au premier voisin absent,
     * déjà présent dans le contexte, ou qui ferait dépasser {@code maxChars} — un passage reste
     * contigu et aucun texte n'apparaît deux fois. Les métadonnées et la citation [n] restent
     * celles du chunk retenu.
     */
    private List<String> expandWithNeighbors(String collectionId, List<String> chunks,
                                             List<Map<String, String>> metadatas, int window, int maxChars,
                                             boolean requireDocumentIdentity) {
        Set<String> used = new HashSet<>(chunks);
        List<String> expanded = new ArrayList<>(chunks.size());
        int widened = 0;
        for (int i = 0; i < chunks.size(); i++) {
            String text = chunks.get(i);
            Map<String, String> meta = metadatas.get(i);
            Integer index = parseChunkIndex(meta.get("chunkIndex"));
            Optional<ChunkNeighborScope> scope = ChunkNeighborScope.from(meta, requireDocumentIdentity);
            if (index == null || scope.isEmpty()) {
                expanded.add(text);
                continue;
            }
            ChunkNeighborScope document = scope.get();
            try {
                List<Integer> wanted = new ArrayList<>();
                for (int d = 1; d <= window; d++) {
                    long previous = (long) index - d;
                    long next = (long) index + d;
                    if (previous >= 0) wanted.add((int) previous);
                    if (next <= Integer.MAX_VALUE) wanted.add((int) next);
                }
                Map<Integer, String> neighbors = document.zipEntry() != null
                        ? chromaDbClient.getChunksByIndex(collectionId, document.identityField(),
                                document.identityValue(), wanted, document.zipEntry())
                        : chromaDbClient.getChunksByIndex(collectionId, document.identityField(),
                                document.identityValue(), wanted);
                String merged = text;
                boolean before = true;
                boolean after = true;
                for (int d = 1; d <= window && (before || after); d++) {
                    String prev = before && (long) index - d >= 0 ? neighbors.get(index - d) : null;
                    if (prev != null && !used.contains(prev) && merged.length() + prev.length() <= maxChars) {
                        merged = joinOverlapping(prev, merged);
                        used.add(prev);
                    } else {
                        before = false;
                    }
                    String next = after && (long) index + d <= Integer.MAX_VALUE ? neighbors.get(index + d) : null;
                    if (next != null && !used.contains(next) && merged.length() + next.length() <= maxChars) {
                        merged = joinOverlapping(merged, next);
                        used.add(next);
                    } else {
                        after = false;
                    }
                }
                if (!merged.equals(text)) widened++;
                expanded.add(merged);
            } catch (Exception e) {
                log.debug("Expansion aux voisins indisponible pour le chunk {} : {}", index, e.getMessage());
                expanded.add(text);
            }
        }
        if (widened > 0) {
            meterRegistry.counter("spectra.rag.neighbor_expansion").increment(widened);
            log.info("Expansion aux voisins : {} passage(s) élargi(s) sur {}", widened, chunks.size());
        }
        return expanded;
    }

    private static Integer parseChunkIndex(String value) {
        if (value == null) return null;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Concatène deux chunks consécutifs en retirant leur recouvrement : le chunking fait commencer
     * chaque chunk par la fin du précédent (overlap), qui apparaîtrait sinon deux fois.
     */
    static String joinOverlapping(String first, String second) {
        int max = Math.min(Math.min(first.length(), second.length()), 2000);
        for (int k = max; k >= MIN_OVERLAP_CHARS; k--) {
            if (first.regionMatches(first.length() - k, second, 0, k)) {
                return first + second.substring(k);
            }
        }
        return first + "\n\n" + second;
    }

    // ── Helpers déduplication sémantique ──────────────────────────────────────

    /** Stratégie effective : {@code null} (aucune), {@code jaccard} ou {@code mmr}. */
    private String dedupStrategy(RagOverrides ov) {
        if (ov.dedupStrategy() != null) {
            String s = ov.dedupStrategy().strip().toLowerCase(Locale.ROOT);
            return "mmr".equals(s) || "jaccard".equals(s) ? s : null;
        }
        if (props.semanticDedup() == null || !props.semanticDedup().isEnabled()) return null;
        return props.semanticDedup().isMmr() ? "mmr" : "jaccard";
    }

    /**
     * Seuil de la stratégie. Le seuil configuré vaut pour la stratégie configurée ; une stratégie
     * forcée par calibration garde un seuil propre à son échelle (cosinus ≠ Jaccard).
     */
    private double dedupThreshold(String strategy) {
        SpectraProperties.SemanticDedupProperties dedup = props.semanticDedup();
        boolean configured = dedup != null && dedup.isEnabled() && ("mmr".equals(strategy) == dedup.isMmr());
        if (configured) return dedup.effectiveSimilarityThreshold();
        return "mmr".equals(strategy) ? 0.92 : 0.85;
    }

    private double mmrLambda() {
        return props.semanticDedup() != null ? props.semanticDedup().effectiveMmrLambda() : 0.7;
    }

    private static List<Integer> identity(int size) {
        List<Integer> indices = new ArrayList<>(size);
        for (int i = 0; i < size; i++) indices.add(i);
        return indices;
    }

    /**
     * Maximal Marginal Relevance sur embeddings : à chaque pas, retient le chunk qui maximise
     * {@code λ·pertinence − (1−λ)·similarité max aux chunks déjà retenus}. La pertinence est le
     * rang d'entrée (déjà classé par reranker ou RRF), normalisé dans ]0,1] : les scores bruts
     * n'ont pas d'échelle commune d'un mode de retrieval à l'autre. Un chunk dont la similarité
     * cosinus à un chunk retenu atteint {@code threshold} est un quasi-doublon : écarté.
     *
     * <p>Un appel d'embedding (lot unique, ≤ maxContextChunks textes). En cas d'échec, l'ordre et
     * le contenu sont conservés tels quels : la diversification est un raffinement, pas une
     * dépendance.</p>
     */
    private List<Integer> selectByMmr(String collectionName, List<String> chunks, double threshold, double lambda) {
        List<List<Float>> vectors;
        try {
            vectors = embeddingService.embedBatch(EmbeddingContract.orDefault(
                    chromaDbClient.embeddingContract(collectionName)).prompts().documents(chunks));
        } catch (RuntimeException e) {
            log.warn("MMR : embeddings des candidats indisponibles, contexte conservé tel quel — {}", e.getMessage());
            return identity(chunks.size());
        }
        if (vectors == null || vectors.size() != chunks.size()) return identity(chunks.size());

        int n = chunks.size();
        List<Integer> remaining = identity(n);
        List<Integer> selected = new ArrayList<>(n);
        while (!remaining.isEmpty()) {
            int best = remaining.getFirst();
            double bestScore = Double.NEGATIVE_INFINITY;
            double bestMaxSim = 0.0;
            for (int candidate : remaining) {
                double maxSim = 0.0;
                for (int chosen : selected) {
                    maxSim = Math.max(maxSim, TextSimilarity.cosine(vectors.get(candidate), vectors.get(chosen)));
                }
                double score = lambda * (1.0 - (double) candidate / n) - (1.0 - lambda) * maxSim;
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                    bestMaxSim = maxSim;
                }
            }
            remaining.remove(Integer.valueOf(best));
            if (bestMaxSim < threshold) selected.add(best);
        }
        return selected;
    }

    /**
     * Retourne les indices des chunks à conserver après déduplication sémantique.
     * Pour chaque chunk, si sa similarité Jaccard avec un chunk déjà conservé dépasse
     * {@code threshold}, il est éliminé (le premier chunk = score le plus élevé est gardé).
     */
    private List<Integer> deduplicateSemantically(List<String> chunks, double threshold) {
        // Pré-tokenise chaque chunk une seule fois (évite une re-tokenisation O(n²)).
        List<Set<String>> wordSets = new ArrayList<>(chunks.size());
        for (String chunk : chunks) wordSets.add(tokenizeToSet(chunk));

        List<Integer> kept = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            boolean duplicate = false;
            for (int j : kept) {
                if (jaccardSimilarity(wordSets.get(i), wordSets.get(j)) >= threshold) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) kept.add(i);
        }
        return kept;
    }

    private static Set<String> tokenizeToSet(String text) {
        return new HashSet<>(Arrays.asList(text.toLowerCase(Locale.ROOT).split("\\s+")));
    }

    private static double jaccardSimilarity(Set<String> wordsA, Set<String> wordsB) {
        if (wordsA.isEmpty() && wordsB.isEmpty()) return 1.0;
        int intersection = 0;
        // Itère sur le plus petit ensemble pour limiter les lookups.
        Set<String> smaller = wordsA.size() <= wordsB.size() ? wordsA : wordsB;
        Set<String> larger  = smaller == wordsA ? wordsB : wordsA;
        for (String w : smaller) {
            if (larger.contains(w)) intersection++;
        }
        int union = wordsA.size() + wordsB.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }

    // ── Helpers listes parallèles ──────────────────────────────────────────────

    private static <T> List<T> filterByIndices(List<T> list, List<Integer> indices) {
        List<T> result = new ArrayList<>(indices.size());
        for (int idx : indices) result.add(list.get(idx));
        return result;
    }
}
