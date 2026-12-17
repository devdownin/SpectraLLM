package fr.spectra.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.List;

@ConfigurationProperties(prefix = "spectra")
public record SpectraProperties(LlmProperties llm, ChromaDbProperties chromadb, PipelineProperties pipeline, IngestionProperties ingestion, RerankerProperties reranker, HybridSearchProperties hybridSearch, LayoutParserProperties layoutParser, AgenticRagProperties agenticRag, GedProperties ged, ConversationalRagProperties conversationalRag, CorrectiveRagProperties correctiveRag, AdaptiveRagProperties adaptiveRag, SelfRagProperties selfRag, ContextCompressionProperties contextCompression, MultiQueryProperties multiQuery, SemanticDedupProperties semanticDedup, LongContextRagProperties longContextRag, KafkaProperties kafka, ClassificationProperties classification, RagProperties rag) {

    public SpectraProperties {
        if (pipeline == null) pipeline = new PipelineProperties(null, null, null, null, null, null);
        if (ged == null) ged = new GedProperties(null, null, null);
        if (classification == null) classification = ClassificationProperties.defaults();
        if (rag == null) rag = new RagProperties(null, null, null, null);
    }

    /**
     * Réglages transverses du pipeline RAG (audit RAG, A3/A5/A8).
     *
     * @param contextPlacement   {@code user} (défaut) ou {@code system} — cf.
     *                           {@link fr.spectra.model.RagPromptFormat.ContextPlacement}
     * @param contextualHeaders  préfixe « Document / Section » ajouté au texte EMBEDDÉ de chaque
     *                           chunk (jamais au texte stocké ni cité) ; défaut {@code true}
     * @param neighborWindow     nombre de chunks voisins (avant et après) ajoutés à chaque passage
     *                           retenu ; 0 = désactivé (défaut)
     * @param neighborMaxChars   taille maximale d'un passage après expansion
     * @param citationCheck      vérification post-génération des citations par le cross-encoder ;
     *                           défaut {@code true} (sans effet si le reranker est désactivé)
     * @param citationMinScore   score minimal (sigmoïde) d'un passage cité pour étayer sa phrase ;
     *                           défaut 0.2
     * @param citationStrict     retirer de la réponse les phrases non étayées ; défaut {@code false}
     * @param persona            persona servie quand le modèle actif n'en déclare pas ; vide = persona
     *                           canonique Spectra. Ne remplace jamais celle d'un modèle enregistré.
     * @param answerStyle        {@code concise} (défaut) ou {@code detailed} — cf.
     *                           {@link fr.spectra.model.RagPromptFormat.AnswerStyle}
     * @param entityExpansion    ajoute aux candidats les chunks qui contiennent EXACTEMENT un
     *                           identifiant de la question (ticket, PR, variable, produit) ; défaut
     *                           {@code false}. Cf. {@link fr.spectra.service.EntityExtractor}
     * @param citationCheck      vérifier chaque phrase citée contre son passage (cross-encoder)
     * @param citationMinScore   seuil d'étayage (barème du reranker, sigmoïde) — à calibrer
     * @param citationStrict     retirer de la réponse non streamée les phrases non étayées
     */
    public record RagProperties(String contextPlacement, Boolean contextualHeaders,
                                Integer neighborWindow, Integer neighborMaxChars,
                                Boolean citationCheck, Float citationMinScore, Boolean citationStrict,
                                String persona, String answerStyle, Boolean entityExpansion) {
        // Deux constructeurs sans @ConstructorBinding : Spring n'en choisit aucun et laisse le
        // record à null, sans erreur. Vrai pour les quatre records à constructeur de commodité.
        @ConstructorBinding
        public RagProperties {}

        public RagProperties(String contextPlacement, Boolean contextualHeaders,
                             Integer neighborWindow, Integer neighborMaxChars,
                             Boolean citationCheck, Float citationMinScore, Boolean citationStrict) {
            this(contextPlacement, contextualHeaders, neighborWindow, neighborMaxChars,
                    citationCheck, citationMinScore, citationStrict, null, null, null);
        }

        public boolean entityExpansionEnabled() { return Boolean.TRUE.equals(entityExpansion); }

        public RagProperties(String contextPlacement, Boolean contextualHeaders,
                             Integer neighborWindow, Integer neighborMaxChars) {
            this(contextPlacement, contextualHeaders, neighborWindow, neighborMaxChars, null, null, null);
        }

        public fr.spectra.model.RagPromptFormat.AnswerStyle effectiveAnswerStyle() {
            return fr.spectra.model.RagPromptFormat.AnswerStyle.parse(answerStyle);
        }

        public boolean citationCheckEnabled() { return !Boolean.FALSE.equals(citationCheck); }
        public float effectiveCitationMinScore() { return citationMinScore != null ? citationMinScore : 0.2f; }
        public boolean citationStrictEnabled() { return Boolean.TRUE.equals(citationStrict); }

        public fr.spectra.model.RagPromptFormat.ContextPlacement effectiveContextPlacement() {
            return fr.spectra.model.RagPromptFormat.ContextPlacement.parse(contextPlacement);
        }
        public boolean contextualHeadersEnabled() { return !Boolean.FALSE.equals(contextualHeaders); }
        public int effectiveNeighborWindow() { return neighborWindow != null ? Math.min(fr.spectra.dto.RagOverrides.MAX_NEIGHBOR_WINDOW, Math.max(0, neighborWindow)) : 0; }
        public int effectiveNeighborMaxChars() { return neighborMaxChars != null ? neighborMaxChars : 4000; }
    }

    /**
     * Generic LLM config. Includes legacy flat fields (base-url, model, embedding-model)
     * used by LlmClient/EmbeddingService, plus new nested structure for llama.cpp.
     *
     * <p>La résolution « champ imbriqué → champ plat legacy → défaut » est centralisée ici
     * ({@link #effectiveChatModel()}, {@link #effectiveEmbeddingModel()}) : c'est le seul
     * endroit du code où les noms de modèles par défaut sont définis.</p>
     */
    public record LlmProperties(
            String baseUrl,
            String model,
            String embeddingModel,
            String provider,
            String registryPath,
            EndpointProperties chat,
            EndpointProperties embedding,
            RuntimeProperties runtime
    ) {
        /** Instance vide : toutes les méthodes effective*() renvoient leurs défauts. */
        public static LlmProperties defaults() {
            return new LlmProperties(null, null, null, null, null, null, null, null);
        }

        public String effectiveRegistryPath() {
            return registryPath != null ? registryPath : "./data/models/registry.json";
        }

        /** Modèle de chat : {@code llm.chat.model} → {@code llm.model} (legacy) → défaut. */
        public String effectiveChatModel() {
            if (chat != null && chat.model() != null) return chat.model();
            return model != null ? model : "qwen2.5-7b-instruct";
        }

        /** Modèle d'embedding : {@code llm.embedding.model} → {@code llm.embedding-model} (legacy) → défaut. */
        public String effectiveEmbeddingModel() {
            if (embedding != null && embedding.model() != null) return embedding.model();
            return embeddingModel != null ? embeddingModel : "nomic-embed-text";
        }
    }

    /** Endpoint config for a single llama.cpp server (chat or embedding). */
    public record EndpointProperties(
            String baseUrl,
            String model,
            /**
             * Nom du fichier GGUF servi (celui monté dans le conteneur llama.cpp).
             * Quand il est renseigné, le registre local associe le modèle par défaut à ce
             * fichier réel (source servable) au lieu d'un simple alias sans chemin.
             */
            String file,
            Integer timeoutSeconds,
            /**
             * Embedding : fenêtre par requête réellement servie par llama-server, en tokens du
             * modèle ({@code -c} divisé par {@code --parallel}). Bornée ensuite par la limite de la
             * famille de modèle ({@link fr.spectra.service.EmbeddingPromptScheme#maxInputTokens()}).
             */
            Integer maxInputTokens
    ) {
        @ConstructorBinding
        public EndpointProperties {}

        public EndpointProperties(String baseUrl, String model, String file, Integer timeoutSeconds) {
            this(baseUrl, model, file, timeoutSeconds, null);
        }

        public int effectiveMaxInputTokens() {
            return maxInputTokens != null && maxInputTokens > 0 ? maxInputTokens
                    : fr.spectra.service.EmbeddingContract.DEFAULT_SERVER_MAX_INPUT_TOKENS;
        }

        public int effectiveTimeoutSeconds(int fallback) {
            return timeoutSeconds != null ? timeoutSeconds : fallback;
        }

        /** Fichier GGUF configuré, ou {@code null} si absent/vide. */
        public String effectiveFile() {
            return file != null && !file.isBlank() ? file.trim() : null;
        }
    }

    /** Runtime orchestration config for a local llama-server process. */
    public record RuntimeProperties(
            boolean enabled,
            String executable,
            String host,
            String workingDir,
            int port,
            int contextSize,
            int threads,
            int parallelism,
            int startupTimeoutSeconds,
            List<String> extraArgs
    ) {
        public String effectiveExecutable() { return executable != null ? executable : "llama-server"; }
        public String effectiveHost() { return host != null ? host : "127.0.0.1"; }
        public int effectivePort() { return port > 0 ? port : 8081; }
        public String effectiveWorkingDir() { return workingDir != null ? workingDir : "."; }
        public int effectiveContextSize() { return contextSize; }
        public int effectiveThreads() { return threads; }
        public int effectiveParallelism() { return parallelism > 0 ? parallelism : 1; }
        public int effectiveStartupTimeoutSeconds() { return startupTimeoutSeconds > 0 ? startupTimeoutSeconds : 60; }
        public List<String> effectiveExtraArgs() { return extraArgs != null ? extraArgs : List.of(); }
    }

    public record ChromaDbProperties(String baseUrl, String collection) {
        public String effectiveCollection() {
            return collection != null ? collection : "spectra_documents";
        }
    }

    /** Ingestion pipeline configuration (URL fetcher, browserless, etc.). */
    public record IngestionProperties(
            String browserlessUrl,
            Integer maxZipEntries,
            Long maxEntryBytes
    ) {
        public String effectiveBrowserlessUrl() {
            return browserlessUrl != null ? browserlessUrl : "http://browserless:3000";
        }
        public int effectiveMaxZipEntries() {
            return maxZipEntries != null ? maxZipEntries : 10_000;
        }
        public long effectiveMaxEntryBytes() {
            return maxEntryBytes != null ? maxEntryBytes : 200L * 1024 * 1024;
        }
    }

    public record LayoutParserProperties(
            Boolean enabled,
            String baseUrl,
            Integer timeoutSeconds,
            Integer bufferSizeMb
    ) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public String effectiveBaseUrl() { return baseUrl != null ? baseUrl : "http://docparser:8001"; }
        public int effectiveTimeoutSeconds() { return timeoutSeconds != null ? timeoutSeconds : 120; }
        /** Taille max du buffer in-memory WebClient pour les uploads PDF (doit être ≥ max-file-size). */
        public int effectiveBufferSizeMb() { return bufferSizeMb != null ? bufferSizeMb : 100; }
    }

    public record HybridSearchProperties(
            Boolean enabled,
            Integer topBm25,
            Float bm25Weight
    ) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public int effectiveTopBm25() { return topBm25 != null ? topBm25 : 20; }
        public float effectiveBm25Weight() { return bm25Weight != null ? bm25Weight : 1.0f; }
    }

    public record RerankerProperties(
            Boolean enabled,
            String baseUrl,
            String model,
            Integer timeoutSeconds,
            Integer topCandidates,
            /**
             * Moteur de reranking : {@code http} (microservice Python) ou {@code onnx} (exécuté
             * dans la JVM). Défaut {@code http} — le moteur ONNX reste opt-in tant que la
             * référence de parité n'a pas été capturée et la qualité validée
             * (cf. archives/docs/process/audit-python-java.fr.md, lot 2).
             */
            String engine,
            OnnxRerankerProperties onnx,
            /**
             * Score minimal (barème du moteur : [0,1] en activation {@code sigmoid}) d'un chunk
             * re-classé pour entrer dans le contexte. {@code null} = pas de seuil. Si aucun chunk
             * ne l'atteint, le RAG répond qu'il n'a rien trouvé au lieu de générer à partir de
             * passages hors sujet — première source d'hallucination « sourcée ».
             */
            Float minScore
    ) {
        @ConstructorBinding
        public RerankerProperties {}

        public RerankerProperties(Boolean enabled, String baseUrl, String model, Integer timeoutSeconds,
                                  Integer topCandidates, String engine, OnnxRerankerProperties onnx) {
            this(enabled, baseUrl, model, timeoutSeconds, topCandidates, engine, onnx, null);
        }

        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public String effectiveBaseUrl() { return baseUrl != null ? baseUrl : "http://reranker:8000"; }
        public String effectiveModel() { return model != null ? model : "cross-encoder/ms-marco-MiniLM-L-6-v2"; }
        public int effectiveTimeoutSeconds() { return timeoutSeconds != null ? timeoutSeconds : 30; }
        public int effectiveTopCandidates() { return topCandidates != null ? topCandidates : 20; }
        public String effectiveEngine() { return engine != null && !engine.isBlank() ? engine : "http"; }
        public OnnxRerankerProperties effectiveOnnx() {
            return onnx != null ? onnx : new OnnxRerankerProperties(null, null, null, null);
        }
    }

    /**
     * Réglages du moteur de reranking exécuté dans la JVM.
     *
     * @param modelPath  répertoire contenant {@code model.onnx} et {@code tokenizer.json}
     * @param activation {@code sigmoid} ou {@code logit} — <b>barème</b> des scores publiés. Ne
     *                   change pas l'ordre (la sigmoïde est monotone) mais change l'échelle des
     *                   {@code rerankScores} exposés par l'API, donc la comparabilité entre
     *                   campagnes de benchmark. {@code sentence-transformers} applique une
     *                   sigmoïde sur un cross-encoder à un logit : {@code sigmoid} reproduit le
     *                   service Python.
     * @param maxLength  longueur maximale de la paire en tokens (troncature « longest_first »,
     *                   comme {@code CrossEncoder.predict})
     * @param batchSize  nombre de paires évaluées par passage avant
     */
    public record OnnxRerankerProperties(
            String modelPath,
            String activation,
            Integer maxLength,
            Integer batchSize
    ) {
        public String effectiveModelPath() {
            return modelPath != null && !modelPath.isBlank() ? modelPath : "./data/models/reranker";
        }
        public String effectiveActivation() {
            return activation != null && !activation.isBlank() ? activation : "sigmoid";
        }
        public int effectiveMaxLength() { return maxLength != null ? maxLength : 512; }
        public int effectiveBatchSize() { return batchSize != null ? batchSize : 16; }
    }

    /**
     * @param tools actions {@code LOOKUP} (recherche d'un identifiant exact) et {@code OPEN}
     *              (lecture du document entier d'un passage) en plus de {@code SEARCH} ; défaut
     *              {@code false} : le prompt et le format de sortie restent ceux d'avant
     * @param always toute requête passe par la boucle agentique, sans classification adaptative
     *               préalable ; défaut {@code false}. Sans cela, la boucle n'est atteinte que si le
     *               routage adaptatif classe la question « AGENTIC » — ce qui empêche de la mesurer.
     * @param nativeTools les actions (search, lookup, open_document) sont proposées au modèle par le
     *                    function calling natif du serveur au lieu d'un format texte {@code ACTION:} ;
     *                    exige llama-server avec {@code --jinja} ; défaut {@code false}
     */
    public record AgenticRagProperties(
            Boolean enabled,
            Integer maxIterations,
            Integer initialTopK,
            String responseLanguage,
            Integer maxContextTokens,
            Boolean tools,
            Boolean always,
            Boolean nativeTools
    ) {
        @ConstructorBinding
        public AgenticRagProperties {}

        public AgenticRagProperties(Boolean enabled, Integer maxIterations, Integer initialTopK,
                                    String responseLanguage, Integer maxContextTokens,
                                    Boolean tools, Boolean always) {
            this(enabled, maxIterations, initialTopK, responseLanguage, maxContextTokens, tools, always, null);
        }

        public AgenticRagProperties(Boolean enabled, Integer maxIterations, Integer initialTopK,
                                    String responseLanguage, Integer maxContextTokens) {
            this(enabled, maxIterations, initialTopK, responseLanguage, maxContextTokens, null, null, null);
        }

        public AgenticRagProperties(Boolean enabled, Integer maxIterations, Integer initialTopK,
                                    String responseLanguage, Integer maxContextTokens, Boolean tools) {
            this(enabled, maxIterations, initialTopK, responseLanguage, maxContextTokens, tools, null, null);
        }

        public boolean alwaysEnabled() { return Boolean.TRUE.equals(always); }
        public boolean nativeToolsEnabled() { return Boolean.TRUE.equals(nativeTools); }

        public boolean toolsEnabled() { return Boolean.TRUE.equals(tools); }
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        /** Max tours de recherche complémentaire avant réponse forcée. */
        public int effectiveMaxIterations() { return maxIterations != null ? maxIterations : 3; }
        /** Nombre de chunks récupérés lors du retrieval initial. */
        public int effectiveInitialTopK() { return initialTopK != null ? initialTopK : 5; }
        /**
         * Langue de réponse : "fr" (français forcé), "en" (anglais forcé), "auto" (langue de la question).
         * Défaut : "fr".
         */
        public String effectiveResponseLanguage() { return responseLanguage != null ? responseLanguage : "fr"; }
        /**
         * Budget maximum de tokens de contexte avant appel LLM (heuristique : 1 token ≈ 4 chars).
         * Défaut : 3000 (laisse de la marge sur un modèle 4 k).
         */
        public int effectiveMaxContextTokens() { return maxContextTokens != null ? maxContextTokens : 3000; }
    }

    public record PipelineProperties(
            Integer chunkMaxTokens,
            Integer chunkOverlapTokens,
            Integer embeddingBatchSize,
            Integer embeddingTimeoutSeconds,
            Integer generationTimeoutSeconds,
            Integer concurrentIngestions
    ) {
        public PipelineProperties {
            if (chunkMaxTokens == null) chunkMaxTokens = 512;
            if (chunkOverlapTokens == null) chunkOverlapTokens = 64;
            if (embeddingBatchSize == null) embeddingBatchSize = 32;
            if (embeddingTimeoutSeconds == null) embeddingTimeoutSeconds = 60;
            if (generationTimeoutSeconds == null) generationTimeoutSeconds = 120;
            if (concurrentIngestions == null) concurrentIngestions = 4;
        }
    }

    /**
     * Configuration GED.
     *
     * @param archiveDir          répertoire d'archivage des manifests
     * @param autoQualifyThreshold seuil de score qualité pour auto-qualification (0.0 = désactivé)
     * @param retentionProperties politiques de rétention
     */
    /** Conversational RAG — reformulation de la question avec l'historique. */
    public record ConversationalRagProperties(Boolean enabled) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
    }

    /**
     * Corrective RAG — évaluation de la pertinence des chunks récupérés.
     *
     * @param enabled          activer le filtrage correctif
     * @param minRelevantChunks nombre minimum de chunks RELEVANT|AMBIGUOUS requis avant reformulation
     */
    public record CorrectiveRagProperties(Boolean enabled, Integer minRelevantChunks) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public int effectiveMinRelevantChunks() { return minRelevantChunks != null ? minRelevantChunks : 1; }
    }

    /**
     * Adaptive RAG — routage de la requête vers la stratégie optimale.
     *
     * @param enabled activer le classificateur de complexité
     */
    public record AdaptiveRagProperties(Boolean enabled) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
    }

    /**
     * Self-RAG — auto-évaluation de la qualité de récupération et de génération.
     *
     * @param enabled             activer la boucle de réflexion
     * @param maxReflectionIterations nombre max de tentatives de raffinement (défaut : 1)
     */
    public record SelfRagProperties(Boolean enabled, Integer maxReflectionIterations) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public int effectiveMaxReflectionIterations() { return maxReflectionIterations != null ? maxReflectionIterations : 1; }
    }

    /** Context Compression RAG — extraction des passages pertinents dans chaque chunk. */
    public record ContextCompressionProperties(Boolean enabled) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
    }

    /**
     * Multi-Query RAG — génération de variantes de la question pour améliorer le rappel.
     *
     * @param enabled    activer la génération de variantes
     * @param queryCount nombre de variantes à générer en plus de la question originale (défaut : 2)
     */
    public record MultiQueryProperties(Boolean enabled, Integer queryCount) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public int effectiveQueryCount() { return queryCount != null ? queryCount : 2; }
    }

    /**
     * Déduplication sémantique — suppression des chunks quasi-identiques après retrieval.
     *
     * @param enabled             activer la déduplication sémantique
     * @param similarityThreshold seuil de similarité Jaccard au-delà duquel deux chunks sont considérés
     *                            doublons (0.0–1.0, défaut : 0.85)
     */
    /**
     * @param strategy {@code jaccard} (recouvrement lexical, défaut historique) ou {@code mmr}
     *                 (Maximal Marginal Relevance sur embeddings : écarte les quasi-doublons
     *                 sémantiques ET réordonne pour diversifier le contexte)
     * @param mmrLambda poids pertinence/diversité du MMR, dans [0,1] (défaut 0.7)
     */
    public record SemanticDedupProperties(Boolean enabled, Double similarityThreshold,
                                          String strategy, Double mmrLambda) {
        @ConstructorBinding
        public SemanticDedupProperties {}

        public SemanticDedupProperties(Boolean enabled, Double similarityThreshold) {
            this(enabled, similarityThreshold, null, null);
        }
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public double effectiveSimilarityThreshold() { return similarityThreshold != null ? similarityThreshold : 0.85; }
        public boolean isMmr() { return strategy != null && strategy.trim().equalsIgnoreCase("mmr"); }
        public double effectiveMmrLambda() {
            return mmrLambda != null ? Math.min(1.0, Math.max(0.0, mmrLambda)) : 0.7;
        }
    }

    /**
     * Long-Context RAG — bypass du retrieval vectoriel quand le corpus tient dans la fenêtre du modèle.
     *
     * <p>Si le nombre de chunks dans la collection est inférieur ou égal à {@code maxCollectionChunks},
     * tous les chunks sont chargés directement sans recherche vectorielle. Plus économique et plus
     * simple à maintenir pour de petits corpus (&lt; 100 chunks).</p>
     *
     * @param enabled             activer le bypass long-contexte
     * @param maxCollectionChunks seuil de chunks au-delà duquel le RAG classique est utilisé (défaut : 100)
     * @param maxContextTokens    budget de tokens (estimés) du contexte intégral injecté dans le prompt ;
     *                            au-delà, fallback sur le retrieval standard (défaut : 3000, comme l'agentic)
     */
    public record LongContextRagProperties(Boolean enabled, Integer maxCollectionChunks, Integer maxContextTokens) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public int effectiveMaxCollectionChunks() { return maxCollectionChunks != null ? maxCollectionChunks : 100; }
        public int effectiveMaxContextTokens() { return maxContextTokens != null ? maxContextTokens : 3000; }
    }

    /**
     * Ingestion streaming Kafka — enrichit le RAG au fil de l'eau avec des données vivantes.
     *
     * <p>Chaque message est « upserté » dans l'index : la clé du message fournit une identité
     * métier stable ({@code sourceFile = kafka://<topic>/<key>}) qui permet de remplacer la
     * version précédente (delete-by-source puis réindexation). Un message à valeur nulle
     * (tombstone log-compaction) supprime l'entrée. Désactivé par défaut : aucun bean Kafka
     * n'est créé tant que {@code enabled=false}.</p>
     *
     * @param enabled          active la consommation Kafka
     * @param bootstrapServers liste des brokers (host:port,host:port…)
     * @param topics           topics à consommer
     * @param groupId          identifiant du consumer group
     * @param collection       collection ChromaDB dédiée au flux (isole les données vivantes)
     * @param format           extension logique de routage de l'extracteur : json|txt|xml|avro
     * @param concurrency      nombre de consumers concurrents (≈ partitions traitées en //)
     * @param maxPollRecords   messages max par poll (bas : chaque message déclenche un embedding)
     * @param retentionTtlDays purge des sources non mises à jour depuis N jours (0 = désactivé)
     * @param securityProtocol PLAINTEXT | SASL_SSL | SSL | SASL_PLAINTEXT
     * @param saslMechanism    ex. SCRAM-SHA-512, PLAIN (si SASL)
     * @param saslJaasConfig   configuration JAAS complète (contient les identifiants)
     * @param contentField     (JSON) champ dont la valeur est indexée à la place du payload brut
     *                         (nom simple {@code "body"} ou pointeur JSON {@code "/data/text"}).
     *                         Vide = payload brut par défaut.
     * @param metadataFields   (JSON) champs recopiés dans les métadonnées du chunk (filtrage/traçabilité)
     */
    public record KafkaProperties(
            Boolean enabled,
            String bootstrapServers,
            List<String> topics,
            String groupId,
            String collection,
            String format,
            Integer concurrency,
            Integer maxPollRecords,
            Integer retentionTtlDays,
            String securityProtocol,
            String saslMechanism,
            String saslJaasConfig,
            String contentField,
            List<String> metadataFields
    ) {
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public String effectiveBootstrapServers() { return bootstrapServers != null ? bootstrapServers : "localhost:9092"; }
        public List<String> effectiveTopics() { return topics != null ? topics : List.of(); }
        public String effectiveGroupId() { return groupId != null ? groupId : "spectra-ingestion"; }
        public String effectiveCollection() { return collection != null ? collection : "spectra_stream"; }
        /** Extension de routage normalisée (json par défaut ; "text" → "txt"). */
        public String effectiveFormat() {
            String f = format != null ? format.trim().toLowerCase() : "json";
            return f.equals("text") ? "txt" : f;
        }
        public int effectiveConcurrency() { return concurrency != null && concurrency > 0 ? concurrency : 1; }
        public int effectiveMaxPollRecords() { return maxPollRecords != null && maxPollRecords > 0 ? maxPollRecords : 20; }
        public int effectiveRetentionTtlDays() { return retentionTtlDays != null ? retentionTtlDays : 0; }
        public String effectiveSecurityProtocol() { return securityProtocol != null ? securityProtocol : "PLAINTEXT"; }
        /** Champ de contenu configuré (mapping) ou {@code null} → payload brut. */
        public String effectiveContentField() { return contentField != null && !contentField.isBlank() ? contentField.trim() : null; }
        public List<String> effectiveMetadataFields() { return metadataFields != null ? metadataFields : List.of(); }
        /** Le mapping de champs est-il actif (extraction d'un champ JSON) ? */
        public boolean hasFieldMapping() { return effectiveContentField() != null; }
    }

    /**
     * R8 — Classification automatique des documents par le LLM.
     *
     * <p>Chaque document ingéré est présenté au modèle (extraits représentatifs + prompt
     * dédié) qui lui attribue des catégories issues d'une taxonomie configurable. L'intérêt
     * est double : on retrouve un document par son <i>sujet</i> et non plus seulement par son
     * nom, et surtout on peut <b>composer un corpus d'entraînement équilibré</b> — filtrer les
     * documents d'une catégorie sous-représentée avant de générer le dataset de fine-tuning.</p>
     *
     * <p>La boucle se referme : le modèle entraîné sur le corpus sert lui-même à classifier
     * les documents suivants, et {@code classifierModel} garde trace de la version qui a
     * produit chaque étiquette.</p>
     *
     * @param enabled            active le service (sinon les endpoints répondent 503)
     * @param autoClassify       classifie automatiquement chaque document juste après son ingestion
     * @param taxonomy           catégories autorisées ; les quatre premières par défaut sont
     *                           celles du générateur de dataset, pour que filtrage et génération
     *                           parlent le même vocabulaire
     * @param openTaxonomy       autorise le modèle à proposer des catégories hors taxonomie
     * @param maxCategories      nombre maximum de catégories retenues par document
     * @param minConfidence      confiance minimale (0.0–1.0) en deçà de laquelle une catégorie est écartée
     * @param maxChunks          nombre d'extraits échantillonnés dans le document
     * @param maxExcerptChars    budget de caractères de l'extrait soumis au modèle
     * @param temperature        température de génération (basse = étiquetage déterministe)
     */
    public record ClassificationProperties(
            Boolean enabled,
            Boolean autoClassify,
            List<String> taxonomy,
            Boolean openTaxonomy,
            Integer maxCategories,
            Double minConfidence,
            Integer maxChunks,
            Integer maxExcerptChars,
            Double temperature
    ) {
        /** Taxonomie par défaut : les 4 catégories du générateur de dataset + 6 transverses. */
        public static final List<String> DEFAULT_TAXONOMY = List.of(
                "procedures", "evenements", "nomenclatures", "reglementation",
                "technique", "securite", "maintenance", "formation",
                "contractuel", "rapport");

        public static ClassificationProperties defaults() {
            return new ClassificationProperties(null, null, null, null, null, null, null, null, null);
        }

        /** Activé par défaut : la classification n'a de coût que lorsqu'elle est déclenchée. */
        public boolean isEnabled() { return !Boolean.FALSE.equals(enabled); }

        /** Désactivée par défaut : une ingestion en masse ne doit pas saturer le LLM sans arbitrage. */
        public boolean isAutoClassify() { return Boolean.TRUE.equals(autoClassify); }

        public boolean isOpenTaxonomy() { return Boolean.TRUE.equals(openTaxonomy); }

        /** Taxonomie normalisée (minuscules, sans doublon ni entrée vide), défaut si non configurée. */
        public List<String> effectiveTaxonomy() {
            if (taxonomy == null || taxonomy.isEmpty()) return DEFAULT_TAXONOMY;
            List<String> cleaned = taxonomy.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(t -> t.trim().toLowerCase())
                    .filter(t -> !t.isEmpty())
                    .distinct()
                    .toList();
            return cleaned.isEmpty() ? DEFAULT_TAXONOMY : cleaned;
        }

        public int effectiveMaxCategories() {
            return maxCategories != null && maxCategories > 0 ? maxCategories : 3;
        }

        /** Borné à [0,1] : un seuil hors bornes rejetterait tout ou n'écarterait rien. */
        public double effectiveMinConfidence() {
            if (minConfidence == null) return 0.5;
            return Math.max(0.0, Math.min(1.0, minConfidence));
        }

        public int effectiveMaxChunks() {
            return maxChunks != null && maxChunks > 0 ? maxChunks : 8;
        }

        /**
         * Budget de caractères de l'extrait. Le défaut (6000 ≈ 1715 tokens en français)
         * tient dans une fenêtre de 4096 tokens <b>par requête</b> une fois ajoutés le
         * prompt, l'entête et la réponse — soit le dimensionnement automatique d'une
         * machine de 16 Go, le minimum documenté. La contrainte porte sur
         * {@code LLM_CONTEXT / LLM_PARALLEL}, pas sur {@code LLM_CONTEXT} seul : au-delà,
         * llama.cpp tronque le début de la requête, donc les consignes de format.
         */
        public int effectiveMaxExcerptChars() {
            return maxExcerptChars != null && maxExcerptChars > 0 ? maxExcerptChars : 6000;
        }

        public float effectiveTemperature() {
            return temperature != null ? temperature.floatValue() : 0.1f;
        }
    }

    public record GedProperties(
            String archiveDir,
            Double autoQualifyThreshold,
            RetentionProperties retention,
            Boolean auditKeepFileName,
            Integer auditRetentionYears,
            String auditRetentionCron
    ) {
        @ConstructorBinding
        public GedProperties {}

        public GedProperties(String archiveDir, Double autoQualifyThreshold, RetentionProperties retention) {
            this(archiveDir, autoQualifyThreshold, retention, null, null, null);
        }

        public String effectiveArchiveDir() {
            return archiveDir != null ? archiveDir : "./data/archive";
        }

        /** Seuil d'auto-qualification : 0.0 = désactivé, sinon 0.0 < seuil ≤ 1.0. */
        public double effectiveAutoQualifyThreshold() {
            return autoQualifyThreshold != null ? autoQualifyThreshold : 0.0;
        }

        /** Conserver le nom du fichier dans l'audit DELETED (activé par défaut). */
        public boolean effectiveAuditKeepFileName() {
            return !Boolean.FALSE.equals(auditKeepFileName);
        }

        /** Durée de conservation de l'audit après suppression, en années (10 par défaut ; 0 = illimité). */
        public int effectiveAuditRetentionYears() {
            return auditRetentionYears != null ? auditRetentionYears : 10;
        }

        /** Cron de purge des audits expirés (3 h 50 par défaut). */
        public String effectiveAuditRetentionCron() {
            return auditRetentionCron != null && !auditRetentionCron.isBlank()
                    ? auditRetentionCron : "0 50 3 * * *";
        }

        public record RetentionProperties(Integer archiveAfterDays, Integer purgeAfterDays) {
            public int effectiveArchiveAfterDays() { return archiveAfterDays != null ? archiveAfterDays : 0; }
            public int effectivePurgeAfterDays()   { return purgeAfterDays   != null ? purgeAfterDays   : 0; }
        }
    }
}
