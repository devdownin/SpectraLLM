# Architecture d'Argos RAG (anciennement SpectraLLM)

> Guide d'[Argos RAG](../README.fr.md), de la [suite ARGOS](https://devdownin.github.io/Argos/).

Ce document est la **référence technique unique** d'Argos RAG (dépôt `SpectraLLM`). Il décrit ce qui tourne, ce que fait
chaque composant et comment les données circulent. L'historique des changements est dans le
[CHANGELOG](../CHANGELOG.md) et le cap à venir dans [EVOLUTIONS.md](EVOLUTIONS.md). La valeur par
défaut de chaque variable est commentée dans [`.env.example`](../.env.example) et
[`application.yml`](../backend/src/main/resources/application.yml), qui font foi.

---

## 1. Vue d'ensemble

Spectra transforme un corpus documentaire privé en assistant spécialisé, **entièrement en local** :
ingestion → recherche augmentée (RAG) citée → génération de dataset → fine-tuning QLoRA/DPO →
modèle GGUF servi par llama.cpp. Aucun appel à une API LLM externe n'est nécessaire.

```
                 Navigateur                     Agents (MCP) / Clients OpenAI
                     │ HTTP :80                      │ /mcp · /v1/chat/completions
            ┌────────▼─────────┐                     │ (X-API-Key ou Bearer)
            │ frontend (nginx) │─ /api, /mcp, /v1 ─┐ │
            │ React 19 + Vite  │  (/api/sse)       │ │
            └──────────────────┘           ┌───────▼─▼──────────────────────────────┐
                                           │ spectra-api  :8080                     │
                                           │ Spring Boot 4.1 · Java 25 · H2 fichier │
                                           │ ingestion · RAG · GED · dataset ·      │
                                           │ fine-tuning · sources · MCP · /v1 LLM  │
                                           └──┬────────┬────────┬────────┬─────────┘
                                              │        │        │        │
                        ┌─────────────────────▼┐ ┌─────▼────┐ ┌─▼──────┐ ┌▼───────────────┐
                        │ qdrant  :6333        │ │ llm-chat │ │llm-embed│ │ data/ (volume) │
                        │ vecteurs + payloads  │ │ :8081    │ │ :8082   │ │ H2, modèles,   │
                        └──────────────────────┘ │llama.cpp │ │llama.cpp│ │ datasets, BM25 │
                                                 └──────────┘ └─────────┘ └────────────────┘
       Profils optionnels : docparser (:8001) · reranker (:8000) · trainer (:8000) · kafka (:9092)
```

### Services Docker Compose

Défini dans [`deploy/docker/docker-compose.yml`](../deploy/docker/docker-compose.yml). Les ports
sont publiés sur `SPECTRA_BIND_ADDR` (défaut `127.0.0.1`) ; entre eux, les conteneurs se parlent
par nom de service sur le réseau Compose.

| Service | Image / build | Rôle | Démarrage |
|---|---|---|---|
| `spectra-api` | `deploy/docker/Dockerfile` | Backend : logique métier, API REST, SSE, MCP (limitation par appelant) et passerelle OpenAI gouvernée (`/v1/models`, `/v1/chat/completions`, `X-API-Key` ou `Bearer`) | toujours |
| `frontend` | `frontend/Dockerfile` | nginx : SPA React et relais `/api`, `/api/sse`, `/mcp` et `/v1/` (sans tampon pour SSE/air-gap) | toujours |
| `llm-chat` | `ghcr.io/ggml-org/llama.cpp:server-b12110` | Inférence de chat (OpenAI-compatible), port interne 8081 | toujours |
| `llm-embed` | même image | Embeddings (`nomic-embed-text` par défaut), port interne 8082 | toujours |
| `qdrant` | `qdrant/qdrant:v1.21.0` | Base vectorielle, réseau interne uniquement | toujours |
| `docparser` | `services/docparser` | PDF → Markdown structuré (PyMuPDF4LLM, Docling en option) | profil `layout-parser` |
| `reranker` | `services/reranker` | Cross-encoder HTTP (Python), en cours de retrait au profit d'ONNX | profil `reranker` |
| `trainer` | `services/trainer` | Moteur QLoRA/DPO (Unsloth / PEFT) exposé en HTTP | profil `trainer` |
| `kafka` | `apache/kafka:4.2.0` | Ingestion en flux continu | profil `kafka` |

### Surcharges Compose

| Fichier | Usage |
|---|---|
| `docker-compose.gpu.yml` | Offload CUDA (`--n-gpu-layers 99`) pour les serveurs llama.cpp |
| `docker-compose.hub.yml` | Démarre avec les images publiées sur Docker Hub, sans rien construire (`./scripts/start.sh --hub`) |
| `docker-compose.airgap.yml` | Réseau `internal: true` : aucune sortie réseau, seul le frontend est publié |
| `docker-compose.sources.yml` | Montage en lecture seule des dossiers pour les sources synchronisées |
| `docker-compose.cleaning.yml` | Module Désherber : racines nommées, connexions SharePoint et secret Entra ID |
| `docker-compose.qdrant-pilot.yml` | Qdrant isolé pour le test d'intégration du pilote de retrieval |
| `docker-compose.ci.yml` | Réservé à la CI (réutilise les images mises en cache) |

`scripts/start.sh` (et `start.bat`) assemble ces fichiers, détecte le matériel
(`scripts/detect-env.sh`) et vérifie la version du stockage Qdrant avant de démarrer.

---

## 2. Backend `spectra-api`

Spring Boot 4.1 sur Java 25, threads virtuels pour les tâches asynchrones. Code dans
[`backend/src/main/java/fr/spectra`](../backend/src/main/java/fr/spectra).

| Paquet | Contenu |
|---|---|
| `controller` | API REST : `/api/documents`, `/api/query`, `/api/dataset`, `/api/fine-tuning`, `/api/ged`, `/api/evaluation`, `/api/ablation`, `/api/benchmark`, `/api/quality-benchmark`, `/api/config`, `/api/metrics`, `/api/status`, `/api/health`, `/api/sse`, ainsi que la passerelle OpenAI gouvernée (`OpenAiGatewayController` : `/v1/models`, `/v1/chat/completions`) |
| `service` | Cœur métier : ingestion, RAG, embeddings, registre de modèles, orchestration llama.cpp, évaluation |
| `service/extraction` | Extracteurs par format : PDF (PDFBox ou docparser), DOCX/DOC (POI), HTML (jsoup), JSON, XML, Avro, TXT |
| `service/reranker` | Cross-encoder exécuté dans la JVM (ONNX Runtime) et métriques |
| `service/training` | `TrainingRunner` : exécution locale (`process`) ou distante (`http`, service `trainer`) |
| `service/dataset` | Génération de paires SFT et DPO, export JSONL |
| `sources` | Connecteurs synchronisés : dossier local, S3/MinIO, site web/sitemap et SharePoint Online (`SharePointSourceConnector`), plus parseur `argos-rag-doc/v1` et synchronisation Kafka ARGOS |
| `cleaning` | Module « Désherber » : copies exactes, quasi-copies, versions, plan de tri |
| `mcp` | Serveur MCP en lecture seule et son journal d'appels |
| `persistence` | Entités JPA et dépôts (H2) |
| `config` | Propriétés `spectra.*`, filtre de clé API, exécuteurs, observabilité, validation de configuration |

### Persistance

- **H2 en mode fichier** (`./data/spectra-db`) : GED, tâches, jobs de fine-tuning, sources, scans
  du module Désherber, commentaires, audit. Le schéma est créé par
  [`schema.sql`](../backend/src/main/resources/schema.sql) (`CREATE TABLE IF NOT EXISTS`, exécuté
  au démarrage) ; Hibernate le **valide** sans le modifier (`ddl-auto: validate`).
- **Qdrant** : un point par chunk, avec le texte et les métadonnées (`sourceFile`, `chunkIndex`,
  `sha256`, section, provenance). Les collections sont versionnées derrière des **alias**, ce qui
  permet une ré-indexation sans coupure (`EmbeddingReindexService`).
- **Index BM25** (`FtsService` + `BM25Index`) : en mémoire, persisté par collection dans
  `./data/fts-index/`. La recherche reste indisponible tant que l'index est en cours de
  rechargement plutôt que de répondre sur un index partiel (`FtsReadinessGate`).
- **Fichiers** sous `./data/` : `models/` (GGUF, `registry.json`, pointeurs du modèle actif),
  `dataset/`, `fine-tuning/`, `benchmarks/`, `archive/`, `qdrant/`.

`spectra.vector-store` vaut `qdrant` par défaut. L'ancien stockage ChromaDB reste sélectionnable
(`SPECTRA_VECTOR_STORE=chroma`) le temps de ré-indexer ; la classe `ChromaDbClient` est
l'abstraction historique commune aux deux moteurs, `QdrantStore` l'implémentation Qdrant.

Options Qdrant pour les collections créées ou ré-indexées : quantification
(`SPECTRA_QDRANT_QUANTIZATION` : `none`, `int8`, `turbo8`, `turbo4`, `turbo2` ; TurboQuant garde les
originaux sur disque et la copie compressée en RAM), hybride natif (`SPECTRA_QDRANT_NATIVE_HYBRID`,
fusion `rrf` ou `dbsf`) et poids de sa fusion RRF (`SPECTRA_QDRANT_RRF_WEIGHTS=dense,lexical`, par
exemple `2,1` ; vide : poids égaux).

---

## 3. Inférence : llama.cpp

Deux serveurs `llama-server` séparés : le chat et les embeddings ne se disputent ni la mémoire ni
les slots, et chacun est dimensionné pour son usage.

- **Modèle de chat par défaut** : Qwen2.5-7B-Instruct Q4_K_M. Embeddings : `nomic-embed-text`.
- **Registre de modèles** (`ModelRegistryService`, `data/models/registry.json`) : modèle actif,
  modèles fine-tunés, alias. L'API écrit le pointeur `data/models/active-chat-model` ;
  [`scripts/llm-chat-entrypoint.sh`](../scripts/llm-chat-entrypoint.sh) le surveille et redémarre
  `llama-server` quand le modèle actif change, sans redémarrer le conteneur.
- **Dimensionnement** : `ResourceAdvisorService` détecte CPU, RAM et GPU, puis écrit ses
  recommandations (threads, contexte par slot, batch, type du cache KV) dans
  `data/models/active-chat-params`. L'entrypoint applique, dans l'ordre : la variable `LLM_*`
  explicite, la recommandation de l'API, puis son défaut intégré.
- **Cache KV** compressé en `q8_0` par défaut (`LLM_CACHE_TYPE_K/V`, `f16` pour le désactiver) ;
  flash attention est activé automatiquement par llama-server.
- **Contexte** : `LLM_CONTEXT` est un total réparti entre `LLM_PARALLEL` slots ; une requête voit
  `LLM_CONTEXT / LLM_PARALLEL` tokens. `ContextBudgetValidator` et `RagPromptBudget` gardent le
  prompt RAG dans cette fenêtre.
- **Model Hub** (`LlmFitService`) : recherche et installation de GGUF depuis Hugging Face
  (`HF_ENDPOINT` pour un miroir), avec vérification d'empreinte. Refusé en mode `SPECTRA_OFFLINE`.
- **Démarrage** : `StartupOrchestrator` installe les modèles par défaut si nécessaire, puis attend
  que les serveurs soient prêts ; `LlmChatHealthIndicator` expose leur état dans `/actuator/health`.

---

## 4. Ingestion

```
fichier / URL / source synchronisée / message Kafka
   → extraction (format)  → nettoyage (TextCleanerService)
   → découpage (ChunkingService)  → embeddings (llm-embed)
   → Qdrant + index BM25 + fiche GED (H2)
```

- **Extraction** : un extracteur par format (`DocumentExtractorFactory`). Les PDF passent par le
  service `docparser` quand il est actif (Markdown structuré, tableaux conservés), sinon par
  PDFBox. Les URL sont téléchargées par `UrlFetcherService` (filtrage SSRF, limites de taille).
- **Nettoyage** : normalisation Unicode, en-têtes et pieds de page répétés, césures, espaces ;
  les lignes numériques isolées (montants, années) sont conservées.
- **Découpage** hiérarchique : paragraphes, puis phrases, puis fenêtres de tokens ; 512 tokens par
  chunk avec 64 de recouvrement par défaut. Les titres ouvrent un chunk et conservent leur chemin
  de section ; les lignes de tableaux gardent leurs en-têtes.
- **Embeddings** : les préfixes d'instruction propres au modèle (`search_query:` /
  `search_document:` pour nomic) sont déduits du modèle et estampillés sur la collection
  (`EmbeddingPromptScheme`). `EmbeddingConsistencyChecker` refuse de mélanger des vecteurs de
  modèles ou de dimensions différents.
- **Idempotence** : chaque document est identifié par son SHA-256 ; une ré-ingestion forcée
  remplace ses chunks et incrémente sa version GED.
- **Tâches** : asynchrones (`IngestionTaskExecutor`, `SPECTRA_CONCURRENT_INGESTIONS`), persistées
  et suivies en direct par SSE ; un succès partiel liste les fichiers en erreur.
- **Kafka** (profil `kafka`, `SPECTRA_KAFKA_ENABLED`) : `KafkaIngestionListener` applique des
  upserts en continu ; `StreamVersionVisibility` ne rend visible une nouvelle version qu'une fois
  complète.

### Sources synchronisées

Paquet `sources` ; guide utilisateur : [data-sources.fr.md](user/data-sources.fr.md).

- Connecteurs : dossier local (racines autorisées par `SPECTRA_SOURCES_LOCAL_ROOTS`), S3/MinIO
  (identifiants passés par noms de variables), site web/sitemap (respect de `robots.txt`).
- `SourceSyncService` planifie les synchronisations, découvre les changements par lots dans une
  file SQL, publie la nouvelle version quand elle est prête et reprend après redémarrage.
- Les citations portent une provenance `source://…` qui ouvre la fiche de la source.

---

## 5. Recherche augmentée (RAG)

Orchestré par [`RagService`](../backend/src/main/java/fr/spectra/service/RagService.java), en
mode synchrone (`POST /api/query`) ou en flux SSE. Chaque étape optionnelle s'active par
configuration et peut être surchargée par requête.

| Ordre | Étape | Classe | Activation |
|---|---|---|---|
| 1 | Routage adaptatif (direct · standard · agentique) | `AdaptiveRagService` | `spectra.adaptive-rag.enabled` |
| 2 | Réécriture conversationnelle | `ConversationalRagService` | historique fourni |
| 3 | Contexte complet si le corpus est petit (≤ 100 chunks) | `RagService` | `spectra.long-context-rag.enabled` |
| 4 | Reformulations multiples | `MultiQueryService` | `spectra.multi-query.enabled` |
| 5 | Recherche vectorielle, ou hybride BM25 + vecteurs fusionnés par RRF (k = 60) | `HybridSearchService` | `spectra.hybrid-search.enabled` |
| 6 | Identifiants exacts (`ENG-391`, `#4521`) ajoutés aux candidats | `EntityExtractor`, `ExactMatchRetriever` | `SPECTRA_RAG_ENTITY_EXPANSION` |
| 7 | Re-ranking cross-encoder, seuil d'abstention optionnel | `OnnxCrossEncoderReranker` ou `CrossEncoderRerankerClient` | `spectra.reranker.enabled` |
| 7 bis | Bonus de rang GED (version en vigueur, approbation, fraîcheur) : `(1 + bonus) / (60 + rang)` | `GedRankingService` | `SPECTRA_RANKING_ENABLED` |
| 8 | Déduplication sémantique (Jaccard) | `RagService` | toujours |
| 9 | Filtrage des passages non pertinents | `CorrectiveRagService` | `spectra.corrective-rag.enabled` |
| 10 | Compression : seules les phrases utiles sont gardées | `ContextCompressionService` | `spectra.context-compression.enabled` |
| 11 | Boucle ReAct avec outils (`LOOKUP`, `OPEN`) | `AgenticRagService` | stratégie agentique |
| 12 | Génération puis auto-évaluation | `SelfRagService` | `spectra.self-rag.enabled` |
| 13 | Vérification des citations contre les passages servis | `CitationVerifier` | toujours |

Principes de conception :

- **Récupérer large puis classer fin** : la recherche (bi-encodeur, BM25) est rapide mais
  approximative ; le cross-encoder relit chaque paire question/passage pour ordonner la liste
  courte. Le reranker s'exécute par défaut dans la JVM (ONNX Runtime, modèle multilingue
  `mmarco-mMiniLMv2-L12-H384-v1` téléchargé à révision épinglée) ; le service Python `reranker`
  reste disponible en mode `http`.
- **Dégradation sûre** : chaque étape optionnelle retombe sur le résultat précédent en cas
  d'échec (reranker absent, LLM indisponible, BM25 en rechargement). Les appels de décision au LLM
  sont faits en décodage glouton pour être reproductibles.
- **Fusion par rangs (RRF)** plutôt que par scores, parce qu'un score cosinus et un score BM25 ne
  sont pas comparables.
- **Filtres** (`RetrievalFilterResolver`, `FilteredVectorSearch`) : collection, catégories GED,
  documents, dates.
- **Mesure** : `POST /api/query/retrieve` exécute la récupération sans génération ;
  `RagAblationService` compare des combinaisons d'étapes ; `EvaluationService` et `LlmJudge`
  notent les réponses ; `QualityBenchmarkService` rejoue un jeu de questions.
  [`scripts/retrieval_eval.py`](../scripts/retrieval_eval.py) rejoue un jeu de questions annotées
  (JSONL) contre `/api/query/retrieve` : rappel@k, MRR et latence par variante de surcharges, moitiés
  stables `tune`/`holdout`, comparaison de deux configurations de déploiement (`--compare`).

---

## 6. GED : cycle de vie des documents

`GedService` tient une fiche par document (SHA-256) avec un cycle de vie
`INGESTED → QUALIFIED → TRAINED`, l'archivage (`ARCHIVED`, hors RAG mais réactivable) et une piste
d'audit de chaque action. S'y ajoutent les tags, le score de qualité et la qualification
automatique, la classification par le LLM selon une taxonomie, les liens document ↔ modèle
(`TRAINED_ON`, `EVALUATED_ON`) et des politiques de rétention planifiées
(`RetentionPolicyService`, `GedAuditRetentionService`). Supprimer un document le retire en une
opération de H2, de Qdrant et de l'index BM25.

**Signaux de classement** (`GedRankingService`) : version en vigueur, date d'effet et statut
(`DRAFT`, `APPROVED`) par document. Ils se saisissent par `PUT /api/ged/documents/{sha256}/ranking`
ou se reportent depuis une famille de versions Désherber confirmée
(`POST /api/ged/cleaning/scans/{scanId}/version-families/{familyId}/apply-to-ged`) ; chaque
changement est audité (`RANKING_CHANGED`). Avec `SPECTRA_RANKING_ENABLED=true`, ils donnent un bonus
de rang après la fusion ou le reranker (poids `SPECTRA_RANKING_CURRENT_WEIGHT`,
`…_APPROVED_WEIGHT`, `…_FRESHNESS_WEIGHT`, demi-vie `SPECTRA_RANKING_FRESHNESS_HALF_LIFE_DAYS`).
Désactivé par défaut ; une ancienne version reste trouvable quand elle est seule à répondre.

Les commentaires d'articles (`ArticleCommentService`) servent de boucle de retour : notés, ils
s'exportent en paires DPO et peuvent déclencher un ré-entraînement.

---

## 7. Dataset et fine-tuning

- **Dataset** : `DatasetGeneratorService` génère des paires question/réponse ancrées dans les
  chunks (formats SFT), `DpoGenerationService` des paires préférée/rejetée avec un garde de
  similarité. Les exemples d'entraînement sont mis en forme avec le même gabarit que celui servi
  en RAG (`scripts/chat_format.py`), et un jeu tenu à l'écart permet d'évaluer le modèle.
- **Exécution** : `FineTuningService` enchaîne
  `EXPORTING_DATASET → TRAINING → IMPORTING_MODEL → COMPLETED`. Le `TrainingRunner` lance
  [`scripts/train.sh`](../scripts/train.sh) / `train_host.py` sur l'hôte (`process`) ou appelle le
  service `trainer` (`http`, `SPECTRA_FINE_TUNING_RUNNER`). L'environnement est vérifié avant
  d'accepter un job : sans Python ou sans moteur, la réponse est 503, jamais une simulation.
- **Modèles** : QLoRA 4 bits avec Unsloth sur GPU, PEFT sur CPU ; DPO en option. L'adaptateur est
  exporté en GGUF (`export_gguf.py`, `export_lora_gguf.py`, conversion llama.cpp hors ligne) puis
  enregistré et activable dans le registre. Les modèles de base proposés sont décrits par
  `BaseModelCatalog` (`scripts/base_models.py`).
- **Suivi** : progression, courbes et journaux diffusés par SSE (`TrainingLogBroadcaster`,
  `JobTelemetryStore`) ; l'historique survit au rechargement de la page.

---

## 8. Module « Désherber »

Paquet `cleaning` ; guide utilisateur : [cleaning.fr.md](user/cleaning.fr.md). Désactivé par
défaut (`SPECTRA_CLEANING_ENABLED`). Analyse **en lecture seule** des dossiers du serveur et des
bibliothèques SharePoint Online (Microsoft Graph, OAuth2 client-credentials) :

1. **Inventaire et empreintes** : SHA-256 local, QuickXorHash SharePoint, empreinte du contenu
   Office ; téléchargements SharePoint parallèles bornés.
2. **Copies exactes** regroupées, avec une référence proposée par règle et un plan de suppression
   que l'utilisateur corrige (référence, dossier préféré, en lot, annulation persistée).
3. **Quasi-copies texte** (MinHash) et **familles de versions**, y compris l'historique natif
   SharePoint (volume des anciennes versions affiché à part).
4. **Garde-fous** (`CleaningRemovalGuard`) : jamais le dernier exemplaire, ni un lien physique, un
   dossier synchronisé OneDrive/SharePoint ou un fichier sous étiquette de rétention M365.
5. **Exports** CSV, XLSX, JSON et `archive.xlsx` ; aucun texte de document n'est stocké.

Les décisions sont reprises d'un scan à l'autre ; aucune action n'est jamais appliquée aux fichiers
sources par Spectra.

---

## 9. Serveur MCP

`SpectraMcpTools` expose en lecture seule, sur `/mcp` (Streamable HTTP, port 8080), les outils
`spectra_search`, `spectra_ask`, `spectra_list_documents`, `spectra_preview_document`,
`spectra_read_document` et `spectra_status`. Activation par `SPECTRA_MCP_ENABLED`, et seulement si
`SPECTRA_API_KEY` est défini (sinon `/mcp` répond 503). `SPECTRA_MCP_CALLERS_JSON` donne à chaque
appelant sa clé et ses collections autorisées ; un seau à jetons par appelant limite le débit (un seul
seau pour l'instance en mode clé unique) ; les 500 derniers appels sont consultables sur
`GET /api/mcp/calls`.

Trois ressources, au même périmètre et au même quota que les outils (`SpectraMcpResources`) :

| URI | Contenu |
|---|---|
| `spectra://status` | État du modèle, des embeddings, du magasin vectoriel et des services facultatifs |
| `spectra://collections` | Collections visibles par l'appelant |
| `spectra://collections/{collection}/documents` | Documents d'une collection autorisée et leur nombre de chunks |

Deux prompts (`SpectraMcpPrompts`), qui n'appellent pas le modèle : `spectra_ground_answer(question,
collection?)` pour une réponse sourcée, `spectra_argos_lookup(componentId, docType?)` pour les
documents ARGOS d'un composant.

Toute requête portant un en-tête `Origin` absent de `spectra.mcp.allowed-origins` reçoit un 403
(protection contre le DNS rebinding) ; un client sans `Origin` n'est pas concerné. La liste se règle
par `SPECTRA_MCP_ALLOWED_ORIGINS`, séparée par des virgules et vide par défaut. Le fichier Compose ne
transmet pas encore cette variable au conteneur : l'ajouter à `environment` dans une surcouche.

---

## 10. Frontend

React 19, Vite, Tailwind CSS 4, TanStack Query, React Router, i18next (français et anglais,
parité des clés vérifiée par test), Recharts. Code dans [`frontend/src`](../frontend/src).

| Route | Page |
|---|---|
| `/` | Tableau de bord orienté travail |
| `/activity` | Centre des tâches en cours et terminées |
| `/ingestion`, `/sources`, `/documents` | Import ponctuel, connecteurs synchronisés, GED |
| `/cleanup` | Module Désherber |
| `/fine-tuning`, `/model-hub` | Entraînement, catalogue et installation de modèles |
| `/playground`, `/comparison`, `/optimization` | Chat RAG instrumenté, comparaison A/B, réglages et ablation |
| `/documentation` | Aide intégrée |

nginx sert la SPA et relaie `/api/` ; `/api/sse/` et la progression d'installation des modèles
sont relayés sans mise en tampon pour que les flux arrivent en direct.

---

## 11. Services Python optionnels

| Service | Rôle | Tests |
|---|---|---|
| [`services/docparser`](../services/docparser) | PDF → Markdown structuré (FastAPI) | `pytest` dans `services/docparser/tests` |
| [`services/reranker`](../services/reranker) | Cross-encoder HTTP (remplacé par défaut par ONNX dans la JVM) | `services/reranker/tests` |
| [`services/trainer`](../services/trainer) | Entraînement QLoRA/DPO piloté en HTTP | `services/trainer/tests` |

---

## 12. Sécurité et confidentialité

- **Exposition** : ports publiés sur la boucle locale par défaut ; Qdrant n'est jamais publié.
- **Clé d'API** : `SPECTRA_API_KEY` impose l'en-tête `X-API-Key` sur `/api/**` ; vide, il n'y a pas
  d'authentification. Seules les sondes `/actuator/health/**` restent publiques ; les métriques
  exigent la clé.
- **Interface web** : l'écran de connexion échange la clé contre un cookie `HttpOnly`,
  `SameSite=Strict`, limité à `/api` et valable 12 h sans prolongation
  (`SPECTRA_UI_SESSION_TTL_SECONDS`). Les écritures exigent en plus un en-tête qu'un autre site ne
  peut pas poser. Sessions en mémoire : redémarrer l'API demande de se reconnecter.
- **Une seule clé, pas de comptes** : toute personne connectée a tous les droits.
- **Mode hors ligne** : `SPECTRA_OFFLINE=true` refuse tout téléchargement ; l'overlay air-gapped
  coupe toute sortie réseau au niveau Docker.
- **Journaux** : questions et URL masquées (`LogSafe`) sauf `SPECTRA_LOG_CONTENT=true`.
- **Sorties réseau déclarées** : chaque hôte joint par le code est listé dans
  [`deploy/airgap/egress-allowlist.txt`](../deploy/airgap/egress-allowlist.txt) ;
  `scripts/privacy_audit.py egress` vérifie en CI que la liste et le code concordent.

---

## 13. Observabilité

Spring Boot Actuator expose `health`, `info`, `metrics` et `prometheus`. Les métriques couvrent les
étapes du RAG, le reranker, l'ingestion, la publication des sources et les appels MCP. Chaque
tâche longue publie sa progression sur `/api/sse/*`.

---

## 14. Contraintes d'exploitation

`spectra-api` fonctionne en **instance unique** : H2 en mode fichier (un seul écrivain), index BM25
en mémoire, diffusion SSE et planifications locales à l'instance. Deux répliques donneraient des
résultats incohérents. On monte donc en charge **verticalement** (CPU, RAM,
`SPECTRA_CONCURRENT_INGESTIONS`, `LLM_PARALLEL`). Qdrant et les serveurs llama.cpp, eux, peuvent
être externalisés (`SPECTRA_QDRANT_BASE_URL`, `SPECTRA_QDRANT_API_KEY`).

Qdrant ne saute pas de version mineure : [`scripts/qdrant-upgrade.sh`](../scripts/qdrant-upgrade.sh)
migre un stockage existant étape par étape, et `start.sh` refuse un écart de plus d'une mineure. Pour une seule mineure d'écart, Qdrant migre au
démarrage **sans sauvegarde** : copier `data/qdrant` avant, ou lancer le script, qui la fait.

Depuis Qdrant 1.21, les grands segments sont construits par PiPNN, que `ef_construct` ne règle pas :
`QDRANT_INDEXING_EFFORT` (défaut `high`) fixe leur précision, pour les collections nouvelles et existantes.

---

## 15. Construction, tests et livraison

| Commande | Rôle |
|---|---|
| `./scripts/verify.sh` | Rejoue localement les contrôles de la CI (Maven, npm, pytest, cohérence des modèles) |
| `./scripts/build.sh` | Construit les images |
| `./scripts/start.sh` / `stop.sh` | Démarre ou arrête la pile (`--hub`, `--trainer`, profils) |
| `./scripts/setup.sh` | Prépare un poste (Java, modèles, environnement d'entraînement) |
| `./scripts/pipeline.sh`, `adddoc.sh` | Pipeline complet et ajout de documents en ligne de commande |

La CI (`.github/workflows/ci.yml`) exécute les tests backend (JUnit, SpotBugs), frontend (Vitest,
ESLint, build), pytest des scripts et des services, l'intégration Qdrant et les tests de bout en
bout Playwright. Les images `spectrallm` et `spectrallm-frontend` sont publiées sur Docker Hub à
chaque tag (`docker-publish.yml`). Le workflow exige deux secrets du dépôt, `DOCKERHUB_USERNAME`
(compte qui pousse) et `DOCKERHUB_TOKEN` (jeton d'accès personnel), et accepte la variable
`DOCKERHUB_NAMESPACE` quand l'organisation visée diffère de ce compte ; sans les secrets, il échoue
au lieu de sauter la publication. `scripts/publish-images.sh` publie à la main les mêmes images.
`docker-compose.hub.yml` tire par défaut la dernière version publiée (`SPECTRA_IMAGE_TAG`). Les
notes de version sont tirées de
[`.github/release-notes/`](../.github/release-notes) ; la page vitrine
[`deploy/huggingface/index.html`](../deploy/huggingface/index.html) est déployée sur GitHub Pages.
