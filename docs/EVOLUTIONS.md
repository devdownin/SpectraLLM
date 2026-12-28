# Évolutions d'Argos RAG (anciennement SpectraLLM)

> Fait partie de la [suite Argos](https://devdownin.github.io/Argos/) (`AS-RAG`) : [Argos Portal](https://github.com/devdownin/Argos) · [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) · [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) · [Argos Architect](https://github.com/devdownin/myarchitect) · **Argos RAG** · [Argos Pocket](https://github.com/devdownin/kex-pocket)

Ce document décrit ce qui est **prévu ou envisagé**. Ce qui est **livré** figure dans le
[CHANGELOG](../CHANGELOG.md), qui reste la source de vérité ; le fonctionnement actuel est décrit
dans [ARCHITECTURE.md](ARCHITECTURE.md).

Il remplace l'ancienne `ROADMAP.fr.md` et les propositions d'évolution (Qdrant, ingestion Kafka),
conservées dans [`archives/`](../archives/README.md). Les points déjà livrés depuis
(connecteurs S3/MinIO et web, SharePoint pour le module Désherber, limite de débit MCP,
Qdrant 1.20, ingestion Kafka par upsert) en ont été retirés.

Les horizons sont des intentions, pas des dates. Les sections « Reste à faire » viennent d'un audit
du code (décembre 2026) : une fonction livrée y figure quand elle ne tient pas encore toute sa promesse.

---

## Cap

Spectra transforme un corpus documentaire privé en assistant spécialisé, **de bout en bout et en
local**. La trajectoire vise trois choses :

1. **Mesurer la qualité** du RAG et du fine-tuning, pas seulement la produire.
2. **Élargir les entrées** (connecteurs, formats, multimodal) sans renoncer au fonctionnement privé.
3. **Durcir l'exploitation** pour passer du poste de travail à l'équipe, puis à l'organisation.

---

## Court terme

> Les points sécurité/exploitation initiaux (refus en profil `prod` sans `SPECTRA_API_KEY`, exemption `OPTIONS`, restriction d'Actuator, session SSE `HttpOnly` + jeton court) ont été livrés, ainsi qu'un écran de connexion par clé API — voir le [CHANGELOG](../CHANGELOG.md).

### Exploitation

> Livrés — voir le [CHANGELOG](../CHANGELOG.md) : histogrammes Prometheus sous `management.metrics`, corrélation `MDC` étendue aux tâches asynchrones (`evaluation`, `ablation`, `benchmark`, `classification`, `batch`, `reindex`, `cleaning-bulk`, `cleaning-export`), et génération de dataset streamée sans accumulation des paires en mémoire (`sft_pairs.jsonl`).

### Désherber

> Livrés : copies exactes, quasi-copies, familles de versions (éditions annuelles comprises),
> SharePoint, documents anciens, liste à archiver triable avec actions en lot, export Excel puis
> réimport vers la GED, décisions enregistrées — voir le [CHANGELOG](../CHANGELOG.md).

**À éprouver** : locataire SharePoint réel, grands volumes, scripts `start.bat` et `stop.bat`.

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

L'écran de connexion actuel protège l'instance avec une seule clé partagée. Il n'y a ni compte ni
rôle, et les sessions, gardées en mémoire, sont perdues au redémarrage.

- **Spring Security + OIDC/JWT** : comptes, rôles, principal authentifié. L'acteur des actions GED
  et de l'audit est dérivé du principal, jamais d'un paramètre de requête.
- **Séparation des privilèges** : lecture, ingestion, fine-tuning et administration distinctes.
- **ACL par document** : préalable à toute promesse de filtrage par droits, dans le RAG comme dans
  MCP. Les sources synchronisées n'importent pas encore d'ACL.

> La limitation de débit sur les points d'entrée REST coûteux (`/api/query*`, génération de dataset/DPO, ingestion, commentaires IA) a été livrée — voir le [CHANGELOG](../CHANGELOG.md).

### Qualité du RAG

> Livrés — voir le [CHANGELOG](../CHANGELOG.md) :
> - **Harnais d'évaluation CI de type RAGAS** (`scripts/ragas_ci_eval.py`) mesurant `faithfulness`, `context_relevance` et `context_recall` en mode `offline` ou `live`, avec seuils bloquants et garde-fou de régression par rapport à une baseline.
> - **Règles métier GED dans le classement Qdrant** : synchronisation des signaux (`ged_current_version`, `ged_approval_status`, `ged_effective_epoch`) dans le payload Qdrant et exploitation native via Formula Queries calibrées (`spectra.ranking.qdrant-formula-enabled`).
> - **Cache de requêtes RAG** (embeddings de requête et résultats de récupération, invalidés automatiquement à la ré-ingestion et aux mutations GED).

> Le harnais s'exécute désormais en CI sur `ragas_golden.jsonl` contre une baseline versionnée (`ragas_baseline.json`), détecte les inversions de polarité/négation en mode hors-ligne et accepte un juge LLM local optionnel (`--judge-url`).

Reste à faire sur le harnais :

- **Exécution live en CI** : faire tourner `--mode live --judge-url …` sur un environnement muni d'un LLM local ou d'un modèle NLI dédié pour compléter la porte de régression hors-ligne.

### Ingestion

- **Connecteurs restants** : Confluence, Google Drive et OneDrive pour le RAG.

> Livrés — voir le [CHANGELOG](../CHANGELOG.md) : **connecteur SharePoint Online pour le RAG** (`SHAREPOINT`, réutilisant le socle Entra ID `Sites.Selected` en lecture seule) et **OCR amont dans `docparser`** pour les PDF scannés (`ocrmypdf` / repli `pytesseract`, propagation `ocrApplied`).

### Fine-tuning et modèles

> Le lignage versionné des modèles GGUF (corpus, dataset, hyperparamètres, quantification, empreinte et scores d'évaluation) ainsi que le choix de la quantification à l'export GGUF (`Q4_K_M`, `Q5_K_M`, `Q8_0`) avec comparatif taille/qualité ont été livrés — voir le [CHANGELOG](../CHANGELOG.md).

> La pré-vérification de `llama-quantize` avant le démarrage de l'entraînement (plus l'option de build Docker `ENABLE_LLAMA_QUANTIZE=true` sur `trainer`) et le rattachement du lignage corpus aux sources réellement présentes dans `dataset.jsonl` ont été livrés — voir le [CHANGELOG](../CHANGELOG.md).

- **Comparatif de qualité** : les pourcentages sont des constantes. Les remplacer par des mesures.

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
