# Évolutions de Spectra

Ce document décrit ce qui est **prévu ou envisagé**. Ce qui est **livré** figure dans le
[CHANGELOG](../CHANGELOG.md), qui reste la source de vérité ; le fonctionnement actuel est décrit
dans [ARCHITECTURE.md](ARCHITECTURE.md).

Il remplace l'ancienne `ROADMAP.fr.md` et les propositions d'évolution (Qdrant, ingestion Kafka),
conservées dans [`archives/`](../archives/README.md). Les points déjà livrés depuis
(connecteurs S3/MinIO et web, SharePoint pour le module Désherber, limite de débit MCP,
Qdrant 1.20, ingestion Kafka par upsert) en ont été retirés.

Les horizons sont des intentions, pas des dates.

---

## Cap

Spectra transforme un corpus documentaire privé en assistant spécialisé, **de bout en bout et en
local**. La trajectoire vise trois choses :

1. **Mesurer la qualité** du RAG et du fine-tuning, pas seulement la produire.
2. **Élargir les entrées** (connecteurs, formats, multimodal) sans renoncer au fonctionnement privé.
3. **Durcir l'exploitation** pour passer du poste de travail à l'équipe, puis à l'organisation.

---

## Court terme

### Sécurité et accès

Le modèle actuel est binaire (une clé partagée, ou rien), désactivé par défaut, sans identité par
utilisateur.

- **Refus en production sans clé** : ne pas démarrer en profil `prod` sans `SPECTRA_API_KEY`, ou au
  minimum un avertissement très visible à chaque démarrage.
- **Authentification compatible SSE** : jeton court ou cookie de session `HttpOnly`, pour que les
  flux temps réel (tâches, journaux d'entraînement, charge système) fonctionnent clé activée.
- **Exempter `OPTIONS` du filtre de clé API**, pour le préflight CORS.
- **Actuator restreint** : ne plus exposer `show-details: always`, `metrics` et `prometheus` sans
  authentification.

### Observabilité

- **Identifiant de corrélation dans les journaux** (`MDC`) au début de chaque tâche asynchrone, pour
  distinguer les ingestions concurrentes.

### Fiabilité

- **Génération de dataset bornée en mémoire** : traiter le corpus par pages au lieu de le charger
  entièrement.

### Recherche : mesurer avant de changer

Les briques sont codées ; il manque la mesure sur un corpus réel, avec
[`scripts/retrieval_eval.py`](../scripts/retrieval_eval.py) (rappel@k, MRR, latence ; réglage sur
la moitié `tune`, confirmation sur `holdout`).

- Comparer la fusion applicative actuelle (BM25 Java + dense, par défaut) et l'hybride natif Qdrant
  (RRF, DBSF, `SPECTRA_QDRANT_NATIVE_HYBRID`), RRF pondéré compris (`SPECTRA_QDRANT_RRF_WEIGHTS`,
  réglé sur une moitié des questions et vérifié sur l'autre), contre un **plafond de classement**.
- Requalifier le reranker : 20 puis 10 candidats, contre la fusion réglée, sur des questions tenues
  à l'écart. Ne le garder que s'il gagne.
- Comparer la quantification TurboQuant `turbo4` (`SPECTRA_QDRANT_QUANTIZATION`) à l'INT8,
  sans changer de modèle d'embedding en même temps.
- Évaluer `Qwen3-Embedding-0.6B` (déjà servi par `llama-server`) dans une collection séparée,
  basculée par alias seulement s'il gagne.

---

## Moyen terme

### Authentification réelle et multi-utilisateur

- **Spring Security + OIDC/JWT** : comptes, rôles, principal authentifié. L'acteur des actions GED
  et de l'audit est dérivé du principal, jamais d'un paramètre de requête.
- **Séparation des privilèges** : lecture, ingestion, fine-tuning et administration distinctes.
- **Limitation de débit** sur les points d'entrée coûteux (`/query`, génération de dataset et de DPO,
  commentaires IA, ingestion), comme c'est déjà le cas pour MCP.
- **ACL par document** : préalable à toute promesse de filtrage par droits, dans le RAG comme dans
  MCP. Les sources synchronisées n'importent pas encore d'ACL.

### Qualité du RAG

- **Harnais d'évaluation** de type RAGAS (fidélité, pertinence du contexte, rappel) exécutable en CI
  pour détecter les régressions.
- **Règles métier dans le classement** : modéliser dans la GED la version en vigueur, la validité et
  l'autorité d'un document, les reporter dans le payload Qdrant, puis les exploiter par Formula
  Queries calibrées.
- **Cache de requêtes** : embeddings de requête et résultats de récupération, invalidés à la
  ré-ingestion.

### Ingestion

- **Connecteurs** : Confluence, Google Drive, OneDrive et SharePoint pour le RAG (SharePoint n'est
  aujourd'hui lu que par le module Désherber).
- **OCR** pour les PDF scannés, en amont de `docparser`.

### Fine-tuning et modèles

- **Lignage des modèles** : versionner chaque GGUF produit avec son corpus, son dataset, ses
  hyperparamètres et ses scores d'évaluation.
- **Choix de la quantification** à l'export GGUF (Q4, Q5, Q8), avec un comparatif taille/qualité.

### Schéma de base

- **Migrations versionnées** (Flyway ou Liquibase) si les évolutions dépassent les ajouts
  idempotents de `schema.sql`.
- **Retrait du service Python `reranker`** une fois le reranker ONNX dans la JVM éprouvé partout.

---

## Long terme

### Plusieurs instances

`spectra-api` est volontairement mono-instance. Lever cette contrainte suppose une base partagée
(PostgreSQL) à la place de H2 fichier, un index lexical distribué ou externalisé à la place du BM25
en mémoire, et un bus partagé pour les tâches et la diffusion SSE.

### Espaces de travail et collaboration

- Corpus et collections cloisonnés par équipe ou par projet.
- Partage de conversations, annotations et revue des réponses approuvées qui alimentent
  l'apprentissage continu.

### RAG avancé

- **Graphe de connaissances** (entités et relations) pour le raisonnement multi-sauts, au-delà de
  l'expansion par identifiants exacts actuelle.
- **Multimodal** : images, schémas et tableaux, avec un modèle multilingue.

### Écosystème

- API et points d'extension publics (parseurs, stratégies de récupération, moteurs d'inférence,
  connecteurs).
- Traçage distribué OpenTelemetry de l'ingestion au fine-tuning.
- Interface au-delà du français et de l'anglais.

---

## Hors périmètre

- Un service SaaS hébergé : la promesse est le déploiement local ou isolé du réseau.
- Une dépendance à des API LLM propriétaires dans le chemin critique.
- L'entraînement de modèles de fondation : Spectra spécialise des modèles existants.
