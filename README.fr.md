<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/brand/rag-dark.svg">
  <img src="docs/assets/brand/rag.svg" alt="Argos RAG" width="96">
</picture>

# ARGOS RAG (`AS-RAG`)

### Connaissance opérationnelle privée et citée — RAG local, fine-tuning & passerelle IA gouvernée

**100 % local · Sans cloud · Sans clé d'API externe · Sans abonnement · Prêt pour l'air-gap**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![Licence : AGPL v3](https://img.shields.io/badge/License-AGPL_v3-6D4AFF.svg)](LICENSE)

[Site web](https://devdownin.github.io/SpectraLLM/) · [Présentation](#présentation-produit) · [Capacités clés](#capacités-clés) · [Écosystème ARGOS](#écosystème-argos) · [Captures](#captures--démonstrations) · [Démarrage rapide](#démarrage-rapide) · [Feuille de route](#feuille-de-route) · [Documentation](#documentation) · [English](README.md)

</div>

---

> **Argos RAG** (code `AS-RAG`) est le nom produit de **SpectraLLM** au sein de la [suite ARGOS](#écosystème-argos). Seul le nom affiché change : le dépôt `devdownin/SpectraLLM`, les images `compagnonsdudev/spectrallm` et `compagnonsdudev/spectrallm-frontend`, les outils MCP `spectra_*` et les clés `SPECTRA_*` conservent leurs identifiants techniques.

---

## Présentation produit

**ARGOS RAG (`AS-RAG`)** est le pilier de **connaissance documentaire privée, de recherche hybride citée et de fine-tuning local** de la suite **ARGOS**. Il transforme les documents internes de votre organisation — dossiers d'architecture, runbooks, post-mortems, PDF, Word, wikis, buckets S3 et sites SharePoint — en :

1. **Un moteur RAG hybride 100 % local** avec citations vérifiées et observabilité complète du pipeline.
2. **Un modèle spécialisé fine-tuné** (QLoRA / DPO) exporté en un seul fichier **GGUF** quantifié avec lignage versionné, exploitable partout y compris en environnement air-gap.
3. **Un serveur MCP en lecture seule (`/mcp`) et une passerelle OpenAI gouvernée (`/v1`)** fournissant connaissance opérationnelle citée et inférence locale privée à **Argos Supervisor**, **Argos Explorer** et vos outils internes.

![Playground Argos RAG — conversation RAG hybride avec sources citées, modules actifs et retour utilisateur](docs/assets/playground.png)

---

## Le défi

Les équipes d'ingénierie, d'architecture et d'exploitation disposent d'un patrimoine documentaire critique piégé dans des dépôts hétérogènes :

- **Les API LLM cloud sont souvent incompatibles avec la confidentialité.** Dossiers d'architecture, post-mortems d'incidents, politiques sécurité et runbooks internes ne peuvent sortir du réseau d'entreprise ou d'un environnement air-gap.
- **Les pipelines RAG génériques restent des boîtes noires.** Difficile de savoir pourquoi une réponse a raté un identifiant exact, quelle étape a ralenti la latence ou si une citation correspond réellement au passage servi.
- **La documentation d'exploitation se périme en silence.** Quand le code et les manifestes de supervision évoluent, aucun signal automatique n'indique quels dossiers ou runbooks indexés sont devenus `STALE` ou `MISSING`.

---

## Vision produit

**Philosophie ARGOS : Comprendre les systèmes. Anticiper les incidents. Maîtriser la complexité.**

ARGOS RAG réunit **gouvernance documentaire, recherche hybride transparente, fine-tuning local et interopérabilité agents** sur votre propre matériel :

- **Zéro fuite externe :** fonctionne entièrement hors ligne (`SPECTRA_OFFLINE=true` + surcouche Docker air-gap vérifiée par `scripts/privacy_audit.py`).
- **Recherche explicable plutôt qu'approximation :** chaque réponse expose les temps mesurés par étape (`Algorithm Trace`), des citations vérifiées (`CitationVerifier`), une comparaison A/B en un clic et des recommandations chiffrées (`RAG Advisor`).
- **Boucle de connaissance fermée dans ARGOS :** indexe automatiquement les dossiers **Argos Architect** (`argos-rag-doc/v1`) et les post-mortems `CLOSED` / runbooks `APPROVED` d'**Argos Supervisor**, se synchronise sur Kafka `argos.manifests.published` et expose la fraîcheur documentaire à Supervisor.

---

## Capacités clés

### RAG hybride local, reranking & citations vérifiées
- **Qdrant v1.20.3 + BM25 persisté + expansion d'identifiants exacts :** ré-indexation sans coupure par alias, quantification INT8 / TurboQuant (`turbo8`/`turbo4`/`turbo2`), BM25 persisté fusionné par RRF (`k=60`) ou hybride natif Qdrant (`RRF`/`DBSF`), correspondance exacte d'identifiants et **reranker cross-encoder ONNX embarqué dans la JVM** (`mmarco-mMiniLMv2-L12-H384-v1`).
- **3 stratégies de routage adaptatif + modules composables :** route dynamiquement les questions selon `DIRECT`, `STANDARD` et `AGENTIC`, combinant RAG conversationnel, Long-Context (≤ 100 chunks), Multi-Query, Corrective RAG, Compression de contexte, boucle ReAct `LOOKUP`/`OPEN`, Self-RAG, déduplication Jaccard/MMR, classement métier GED et `CitationVerifier`.
- **Réglage transparent & portes qualité :** **Playground** interactif en SSE, **Algorithm Trace** mesuré côté serveur, **comparaison A/B** en un clic, **RAG Advisor** attribuant les avis négatifs par module, benchmarks d'ablation, `retrieval_eval.py` et porte CI RAGAS hors ligne (`ragas_ci_eval.py`).

### Ingestion multi-formats, connecteurs, GED & nettoyage lecture seule
- **Formats riches & OCR :** `.pdf` (PDFBox ou `docparser` optionnel PyMuPDF4LLM/Docling + OCR amont `ocrmypdf`/`pytesseract` FR/EN), `.docx`, `.doc`, `.html`, `.md`, `.csv`, `.txt`, `.json`, `.xml`, `.avro`, `.zip`, URLs (filtrées anti-SSRF) et flux Kafka.
- **4 connecteurs synchronisés :** Dossiers locaux (liste blanche `SPECTRA_SOURCES_LOCAL_ROOTS`), **S3 / MinIO**, **Sites web / sitemaps** (respect de `robots.txt`) et **SharePoint Online** (Entra ID `Sites.Selected`, lecture seule).
- **Cycle de vie GED & module « Désherber » optionnel :** idempotence SHA-256, `INGESTED → QUALIFIED → TRAINED`, exclusion `ARCHIVED` du RAG et des jeux d'entraînement, journal d'audit 10 ans, plus un module 100 % lecture seule (`SPECTRA_CLEANING_ENABLED=false`) détectant copies exactes, quasi-doublons (MinHash LSH) et familles de versions en local et sur SharePoint avec garde-fous de rétention.

### Fine-tuning local QLoRA / DPO & lignage des modèles
- **Pipeline complet :** génération en streaming de jeux SFT (`sft_pairs.jsonl`) et DPO plus apprentissage continu depuis les réponses/commentaires approuvés ; fine-tuning QLoRA 4-bit (Unsloth GPU / PEFT CPU) et DPO sur hôte ou conteneur `trainer` dédié.
- **Export GGUF mono-fichier & lignage :** export quantifié (`Q8_0` par défaut, `Q5_K_M`, `Q4_K_M`) avec manifeste `<model>.gguf.lineage.json`, servi localement par deux `llama-server` (`Qwen2.5-7B-Instruct-Q4_K_M` + `nomic-embed-text-v1.5.Q4_K_M`, cache KV `q8_0`).

### Serveur MCP lecture seule, passerelle OpenAI gouvernée & intégration ARGOS
- **6 outils MCP en lecture seule (`/mcp`) :** opt-in (`SPECTRA_MCP_ENABLED=true`), exige `SPECTRA_API_KEY`, clés et collections autorisées par appelant (`SPECTRA_MCP_CALLERS_JSON`), limitation de débit par appelant, journal d'appels (`GET /api/mcp/calls`) et relais Nginx non bufférisé pour l'air-gap :
  - `spectra_search(question, collection?, maxPassages?, componentId?, docType?)` — passages hybrides et scores (sans appel LLM), filtrables par composant et type de document ARGOS.
  - `spectra_ask(question, collection?, maxPassages?)` — réponse RAG ancrée + passages + `CitationReport`.
  - `spectra_list_documents(collection?)`, `spectra_preview_document(sha256)`, `spectra_read_document(documentId, aroundChunk?, cursor?, maxChars?)` et `spectra_status()`.
- **Passerelle compatible OpenAI gouvernée (`/v1`) :** `GET /v1/models` et `POST /v1/chat/completions` (bloquant + SSE) protégés par `X-API-Key`/`Bearer`, limités en débit et mesurés dans Prometheus — sans jamais exposer `llama-server` directement.
- **Synchronisation & fraîcheur ARGOS natives :** parseur scalaire sûr du frontmatter YAML `argos-rag-doc/v1`, écouteur Kafka opt-in sur `argos.manifests.published` (`SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED`) et inventaire SQL pur `GET /api/sources/argos-freshness`.

---

## Cas d'usage

- **Contexte d'incident instantané pour Argos Supervisor** — Lors d'une enquête, Argos Supervisor appelle `spectra_search(componentId, docType)` pour récupérer des passages cités de `DEX`, `DAT`, `PR_IMPACT`, `POSTMORTEM` et `RUNBOOK` sans aucun appel cloud.
- **Construire un assistant IA souverain en environnement air-gap** — Ingérer PDF internes, bibliothèques SharePoint et wikis, valider la qualité via Algorithm Trace & comparaisons A/B, puis fine-tuner un modèle GGUF autonome.
- **Remplacer des endpoints LLM locaux non gouvernés par une passerelle `/v1`** — Router **Argos Explorer** (`CLAUDE_PROVIDER=SPECTRA`) et **Argos Supervisor** vers la passerelle OpenAI authentifiée, régulée et monitorée d'Argos RAG.
- **Garder la documentation d'exploitation alignée avec les commits de production** — Ré-indexer automatiquement les dossiers **Argos Architect** sur `argos.manifests.published` et signaler les documents `STALE`/`MISSING` via `/api/sources/argos-freshness`.

---

## Pourquoi ARGOS

La plupart des outils IA open source fournissent **soit** une brique RAG **soit** un script de fine-tuning en vous laissant l'ingestion, la vérification de citations, l'observabilité et la gouvernance agents. **Argos RAG** couvre tout le cycle local dans une seule application — et s'intègre nativement à la boucle opérationnelle **ARGOS**.

### Périmètre — Ce que fait et ne fait pas ARGOS RAG (`AS-RAG`)

| ARGOS RAG (`AS-RAG`) **fait** | ARGOS RAG (`AS-RAG`) **ne fait pas** |
|---|---|
| Ingérer, indexer, vérifier les citations et servir un RAG hybride 100 % local sur vos documents privés | Dépendre d'un SaaS hébergé ou d'API LLM cloud propriétaires sur le chemin critique |
| Fine-tuner des modèles QLoRA/DPO locaux en GGUF avec lignage et servir une passerelle `/v1` gouvernée | Entraîner des modèles de fondation depuis zéro |
| Exposer 6 outils MCP `spectra_*` lecture seule, la synchro `argos-rag-doc/v1` et les contrôles de fraîcheur | Exécuter des actions d'exploitation, interroger Kafka/Prometheus en direct ou auditer du code (rôles de **Supervisor**, **Explorer**, **Architect**) |
| Protéger les accès par `SPECTRA_API_KEY`, sessions UI `HttpOnly` et filtres de collections par appelant MCP | Fournir encore des comptes multi-utilisateurs OIDC/RBAC ou des ACL par document (*Planifié* — voir Feuille de route) |

---

## Écosystème ARGOS

Argos RAG est l'une des **six** applications de la [suite ARGOS](https://devdownin.github.io/Argos/), conçue pour vérifier que ce qui tourne en production correspond à ce que l'architecture avait prévu. Chaque application fonctionne aussi de manière autonome.

| Application | Code | Rôle dans la suite | Liens |
|---|---|---|---|
| **Argos Portal** | `AS-PTL` | **Point d'entrée.** Présente la suite, héberge le socle UI et les contrats canoniques, et démarre la pile Compose | [Site](https://devdownin.github.io/Argos/) · [Dépôt](https://github.com/devdownin/Argos) |
| **Argos Architect** | `AS-ARC` | **Conception.** Documente et audite l'architecture depuis le code, exporte les manifestes et les corpus `argos-rag-doc/v1` | [Site](https://devdownin.github.io/myarchitect/) · [Dépôt](https://github.com/devdownin/myarchitect) |
| **Argos Explorer** | `AS-EXP` | **Observation.** Explore Kafka en Flink SQL, trace les flux, prévoit les métriques et sert un MCP lecture seule | [Site](https://devdownin.github.io/Kafkaexplorer/) · [Dépôt](https://github.com/devdownin/Kafkaexplorer) |
| **Argos Supervisor** | `AS-SUP` | **Supervision.** Agent IA gouverné par des humains, moteur d'enquêtes, réconciliation des manifestes et intégration **AMIS** | [Site](https://devdownin.github.io/Kex-anHarness/) · [Dépôt](https://github.com/devdownin/Kex-anHarness) |
| **Argos RAG** *(ce dépôt)* | `AS-RAG` | **Connaissance.** RAG documentaire local cité, fine-tuning QLoRA/DPO, passerelle OpenAI gouvernée et MCP lecture seule | [Site](https://devdownin.github.io/SpectraLLM/) · [Dépôt](https://github.com/devdownin/SpectraLLM) |
| **Argos Pocket** | `AS-PKT` | **Cockpit mobile SRE.** Client natif Android 15+ pour Argos Supervisor (REST & A2A v1.0) | [Site](https://devdownin.github.io/kex-pocket/) · [Dépôt](https://github.com/devdownin/kex-pocket) |

<!-- ecosystem:start -->
## 🧩 Écosystème

Trois projets open source, publiés sous le même espace Docker Hub, utilisables seuls et branchés entre eux par MCP :

| Projet | Ce qu'il fait | Image | Licence |
|---|---|---|---|
| [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) | Explorer Kafka, l'interroger en Flink SQL, l'auditer avec l'IA — et le servir aux agents en serveur MCP en lecture seule | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **Argos RAG** *(ce projet)* | Transformer vos documents en IA privée et fine-tunée — RAG local, fine-tuning, et un serveur MCP sur le corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) | Un agent IA gouverné qui agit par des outils MCP — supervision, validations humaines, piste d'audit | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

Comment ils s'emboîtent : Argos Supervisor lit Kafka par le serveur MCP d'Argos Explorer et cherche dans les documents par celui d'Argos RAG ; Argos Explorer peut prendre Argos RAG comme fournisseur de LLM privé.

**Les trois ensemble**, depuis les images publiées — rien n'est construit :

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Les ports, un seul plan pour les trois : **8080** Argos Explorer · **8081** Argos Supervisor · **8088** / **8089** interface / API Argos RAG · **9092** Kafka. La stack propre d'Argos RAG garde 80 / 8080 quand elle tourne seule ; `SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089` la place à côté des deux autres.
<!-- ecosystem:end -->

---

## Vue d'architecture

```mermaid
flowchart LR
    subgraph Sources["Sources documentaires &amp; connaissance ARGOS"]
        DOCS["PDF · DOCX · MD · Web<br/>S3/MinIO · SharePoint Online"]
        ARC["Argos Architect (AS-ARC)<br/>rag-export (argos-rag-doc/v1)"]
        SUP_FB["Argos Supervisor (AS-SUP)<br/>Post-mortems CLOSED &amp; runbooks"]
        KAFKA["Apache Kafka<br/>argos.manifests.published"]
    end

    subgraph RAG["Argos RAG (AS-RAG) — Java 25 · Spring Boot 4.1 · React 19"]
        ING["Ingestion · GED · Reranker ONNX<br/>ArgosFrontmatterParser"]
        VEC["Qdrant v1.20.3 + BM25 RRF"]
        LLM["Double llama-server (GGUF)<br/>+ Trainer QLoRA/DPO optionnel"]
        GW["MCP lecture seule (/mcp) ·<br/>Passerelle OpenAI (/v1) · API Fraîcheur"]
        ING --> VEC
        VEC --> GW
        LLM <--> GW
    end

    subgraph Consumers["Consommateurs ARGOS &amp; internes"]
        SUP["Argos Supervisor (AS-SUP)<br/>Enquêtes &amp; fraîcheur"]
        EXP["Argos Explorer (AS-EXP)<br/>LLM privé optionnel"]
    end

    DOCS --> ING
    ARC -- "audit_output (:ro)" --> ING
    SUP_FB -- "rag_feedback (:ro)" --> ING
    KAFKA -- "synchro événementielle" --> ING
    GW -- "spectra_search / read / fraîcheur" --> SUP
    GW -- "POST /v1/chat/completions" --> EXP
    GW -. "LLM privé optionnel (/v1)" .-> SUP
```

---

## Captures & démonstrations

Toutes les captures ci-dessous proviennent de l'interface web réelle d'Argos RAG.

**Algorithm Trace** — détail mesuré côté serveur de chaque étape RAG (réécriture de requête, recherche hybride, évaluation corrective, compression et génération).
![Algorithm Trace Argos RAG](docs/assets/playground-trace.png)

**Comparaison A/B en un clic** — comparaison côte à côte de configurations de pipeline (ex. référence vs sans reranker cross-encoder) avec vote opérateur.
![Comparaison A/B Argos RAG](docs/assets/rag-ab-comparison.png)

**RAG Advisor & analyse des retours** — diagnostic qualité du corpus, attribution des votes négatifs par module RAG et recommandations `SPECTRA_*` prêtes à copier.
![RAG Advisor Argos RAG](docs/assets/rag-advisor-feedback.png)

---

## Démarrage rapide

### Prérequis

- **Docker Engine** & **Docker Compose v2**
- **16 Go de RAM** recommandés (fonctionne sur CPU ; un GPU NVIDIA accélère l'inférence et le fine-tuning QLoRA/DPO) et **~4,8 Go** d'espace disque pour les modèles GGUF par défaut au premier démarrage

### Démarrer en autonome depuis les images publiées (sans build)

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
cp .env.example .env        # renseigner SPECTRA_API_KEY
docker compose -f deploy/docker/docker-compose.hub.yml up -d
```

Ouvrez **`http://localhost`** (interface sur `SPECTRA_UI_PORT=80`, API sur `SPECTRA_API_PORT=8080`, liés à `127.0.0.1` par défaut). Dans la pile ARGOS complète (`Argos/compose.rag.yml`), Argos RAG tourne sur **`http://localhost:8088`** (interface) et **`http://localhost:8089`** (API & MCP).

### Déploiement air-gap

```bash
SPECTRA_OFFLINE=true docker compose \
  -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.airgap.yml up -d
```

Voir [`deploy/airgap/egress-allowlist.txt`](deploy/airgap/egress-allowlist.txt) et `scripts/privacy_audit.py`.

---

## Configuration & intégration

- **Authentification :** définir `SPECTRA_API_KEY` (obligatoire sous profil Spring `prod`). Les utilisateurs web se connectent via l'écran de connexion (cookie `HttpOnly`, `SameSite=Strict` 12 h + `X-Requested-With: SpectraUI`) ; les appelants API/MCP/passerelle utilisent `X-API-Key` ou `Authorization: Bearer`.
- **Gouvernance MCP :** activer `SPECTRA_MCP_ENABLED=true` ; configurer clés et collections autorisées par appelant avec `SPECTRA_MCP_CALLERS_JSON` et le débit par appelant (`SPECTRA_MCP_RATE_LIMIT_PER_MINUTE=60`, `BURST=10`).
- **Connecteurs synchronisés :** autoriser les répertoires hôtes dans `SPECTRA_SOURCES_LOCAL_ROOTS` (ex. `/app/sources,/audit-output,/rag-feedback` avec Argos Portal), ou enregistrer des sources S3/MinIO, Web/Sitemap et SharePoint Online dans l'interface.
- **Synchronisation des manifestes ARGOS :** activer `SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED=true` pour déclencher une ré-indexation régulée dès l'arrivée d'un événement `argos.manifests.published` sur Kafka.

---

## Socle technique

| Couche | Technologies vérifiées (`backend/pom.xml` & `frontend/package.json`) |
|---|---|
| **Backend** | Java `25`, Spring Boot `4.1.3`, Spring AI `2.0.3` (MCP Server WebMVC), Resilience4j `2.4.0`, Spring Kafka, H2 fichier, Micrometer Prometheus, Springdoc OpenAPI `3.0.3` |
| **Recherche & parsing** | Qdrant `v1.20.3`, FTS BM25 persisté, ONNX Runtime `1.28.0` + tokenizers DJL (reranker cross-encoder JVM), PDFBox `3.0.8`, Apache POI `5.5.1`, Jsoup `1.23.2`, Avro `1.12.2`, AWS SDK S3 `2.57`, `docparser` optionnel (PyMuPDF4LLM / Docling / OCR) |
| **Inférence & entraînement** | Double `llama.cpp` server (`Qwen2.5-7B-Instruct-Q4_K_M` + `nomic-embed-text-v1.5.Q4_K_M`), `trainer` Python QLoRA/DPO optionnel (Unsloth / PEFT) + export GGUF `llama-quantize` |
| **Frontend** | React `19.2`, TypeScript `6.0`, Vite `8.4`, Tailwind CSS `4.3`, TanStack Query `5`, i18next (EN/FR), Recharts `3.11`, Zod `4` |

---

## Feuille de route

Voir [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md) pour la feuille de route détaillée.

| Statut | Jalon |
|---|---|
| **Implémenté** | RAG hybride 100 % local (Qdrant `v1.20.3`, INT8/TurboQuant, BM25+RRF, hybride natif, cross-encoder ONNX JVM, expansion d'identifiants exacts, 3 stratégies adaptatives + modules composables, `CitationVerifier`, `RagQueryCache`), cycle de vie GED, module « Désherber » lecture seule optionnel (local + SharePoint Online) |
| **Implémenté** | Ingestion multi-formats + OCR PDF + 4 connecteurs synchronisés (Local, S3/MinIO, Web/Sitemap, SharePoint Online), SFT/DPO en streaming & fine-tuning QLoRA/DPO en GGUF quantifié (`Q4_K_M`/`Q5_K_M`/`Q8_0`) avec lignage, Playground Trace / comparaison A/B / RAG Advisor / porte CI RAGAS hors ligne |
| **Implémenté** | Serveur MCP lecture seule (6 outils `spectra_*`, clés/collections/débits par appelant, relais Nginx air-gap), passerelle OpenAI `/v1` gouvernée, parseur `argos-rag-doc/v1`, synchronisation Kafka `argos.manifests.published`, `GET /api/sources/argos-freshness` |
| **En cours** | Calibration des benchmarks retrieval sur corpus réel (`retrieval_eval.py`), exécutions CI RAGAS live (`--mode live`), validation terrain du nettoyage SharePoint & rétention qualité par quantification |
| **Planifié** | Authentification multi-utilisateurs OIDC/JWT, RBAC & ACL par document en RAG et MCP ; connecteurs Confluence, Google Drive & OneDrive ; migrations BDD versionnées (Flyway/Liquibase) |
| **À l'étude** | Montée en charge multi-instances (PostgreSQL en remplacement de H2, index lexical distribué), espaces d'équipe, RAG multi-sauts par graphe de connaissances, indexation multimodale images/schémas, traçage distribué OpenTelemetry |

---

## Documentation

| Guide | Sujet |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Architecture technique complète & référence des paquets (FR) |
| [`docs/user/user-manual.en.md`](docs/user/user-manual.en.md) · [`docs/user/user-manual.fr.md`](docs/user/user-manual.fr.md) | Manuel utilisateur (EN / FR) |
| [`docs/user/cleaning.en.md`](docs/user/cleaning.en.md) · [`docs/user/cleaning.fr.md`](docs/user/cleaning.fr.md) | Guide du module « Désherber » en lecture seule (EN / FR) |
| [`docs/user/data-sources.en.md`](docs/user/data-sources.en.md) · [`docs/user/data-sources.fr.md`](docs/user/data-sources.fr.md) | Guide des sources de données synchronisées (EN / FR) |
| [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md) | Feuille de route détaillée & hors périmètre (FR) |
| [`SECURITY.md`](SECURITY.md) · [`CHANGELOG.md`](CHANGELOG.md) | Posture de sécurité & historique des versions |

---

## Contribuer

Les contributions sont bienvenues — voir [`CONTRIBUTING.md`](CONTRIBUTING.md) et [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md). Pensez que `BilingualManualParityTest` impose une structure de titres identique entre `README.md` et `README.fr.md`, et que `DocumentationLinksTest` vérifie chaque lien relatif.

---

## Licence & statut du projet

- **Statut :** Développement open source actif (dernière version publiée `v0.22.0`, `1.1.0-SNAPSHOT` sur `main`). Images Docker Hub multi-architectures (`amd64` + `arm64`).
- **Licence :** **GNU Affero General Public License v3.0** (`AGPL-3.0`) — voir [`LICENSE`](LICENSE).
