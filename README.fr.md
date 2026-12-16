<div align="center">

<img src="docs/assets/logo.png" alt="Spectra LLM — transformez n'importe quel document en IA experte" width="360">

### Transformez vos documents en IA privée et fine-tunée avec une application tout en un.

**100 % local · Sans cloud · Sans clé API · Sans abonnement**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](https://www.gnu.org/licenses/agpl-3.0)

[Site web](https://devdownin.github.io/SpectraLLM/) · [Démarrage rapide](#-démarrage-rapide) · [Pourquoi Spectra](#-pourquoi-spectra) · [Comment ça marche](#-comment-ça-marche) · [Documentation](#-documentation) · [Écosystème](#-écosystème) · [English](./README.md)

<img src="docs/assets/dashboard.png" alt="Spectra — l'atelier local pour transformer vos documents en modèle" width="100%">

</div>

---

Le savoir de votre organisation vit dans des PDF, des documents Word, des wikis et des exports. Les LLM généralistes n'en connaissent rien — et envoyer vos documents internes à une API cloud est souvent exclu.

> **Spectra lit vos documents, y répond à vos questions, puis fine-tune un modèle local qui connaît définitivement votre domaine — exporté en un fichier unique, exécutable partout, même hors ligne.**

La plupart des outils vous donnent le RAG *ou* le fine-tuning, et vous laissent l'intégration. Spectra fait tout le parcours — automatiquement, sur votre matériel :

<img src="docs/assets/spectraflux.png" alt="Architecture et Workflow Spectra" width="100%">

Un seul `docker compose up`. Une interface web pour tout le parcours. Vos données ne quittent jamais votre machine.

## 🚀 Démarrage rapide

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
./scripts/start.sh --first-run --hub      # Windows : scripts\start.bat --first-run --hub
```

Spectra télécharge les modèles par défaut (**~4,8 Go** — 4,7 Go pour le modèle de chat, 81 Mo pour l'embedding), démarre la stack et ouvre l'interface sur **http://localhost**. Déposez un PDF sur la page Ingestion et posez vos questions. Un téléchargement interrompu reprend où il s'est arrêté : relancez la même commande.

> **`--hub` tire les images publiées** ([`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) et [`spectrallm-frontend`](https://hub.docker.com/r/compagnonsdudev/spectrallm-frontend), `amd64` + `arm64`) au lieu de les construire : ni `mvn package`, ni build Vite sur votre machine — et plus d'échec derrière un réseau qui filtre Maven Central ou le registre npm. Retirez le drapeau pour construire depuis les sources, ce qu'il faut faire dès que vous modifiez le code.

> **Prérequis :** Docker Engine 25+ (Compose v2) et 16 Go de RAM. GPU optionnel — NVIDIA, AMD/ROCm et Vulkan supportés, détection automatique. Vous préférez le pas-à-pas ? → **[Getting Started](docs/getting-started.en.md)**

> **Fine-tuning :** ajoutez `--trainer` pour qu'il soit disponible (`./scripts/start.sh --trainer`). Le moteur d'entraînement vit dans une image dédiée — plusieurs Go, torch compris — que la stack par défaut ne démarre pas. Sans ce drapeau, une soumission est refusée avec la marche à suivre.

## 🏆 Pourquoi Spectra

| | Spectra | LangChain | Haystack | Open WebUI |
|---|:--------:|:---------:|:---------:|:---------:|
| Plateforme de bout en bout | ✅ | ❌ | ❌ | ❌ |
| RAG hybride avancé | ✅ | ⚠️ | ✅ | ❌ |
| RAG agentique | ✅ | ⚠️ | ⚠️ | ❌ |
| Génération de dataset synthétique | ✅ | ❌ | ❌ | ❌ |
| Fine-tuning QLoRA | ✅ | ❌ | ❌ | ❌ |
| DPO / apprentissage continu | ✅ | ❌ | ❌ | ❌ |
| Évaluation de modèles intégrée | ✅ | ❌ | ❌ | ❌ |
| Déploiement GGUF en un fichier | ✅ | ❌ | ❌ | ⚠️ |
| 100 % local | ✅ | ✅ | ✅ | ✅ |

> ✅ Intégré &nbsp; ⚠️ Intégration à développer &nbsp; ❌ Indisponible

Construire cela vous-même, c'est assembler un framework d'orchestration, une base vectorielle, un chunker, un serveur d'embeddings, un pipeline de fine-tuning, un harnais d'évaluation et un frontend — chacun avec sa configuration et ses modes de panne. Spectra livre le tout, intégré.

## ⚙️ Comment ça marche

Quatre étapes, un flux continu — le tout piloté par une interface web guidée (FR/EN) :

- **📥 Ingestion** — PDF, DOCX, HTML, Markdown, CSV, JSON, XML, Avro, TXT, ZIP, URLs, et même des flux Kafka en continu. Le parsing préserve tableaux et titres.
- **🔌 Sources synchronisées** — dossiers locaux, buckets S3/MinIO et sites web/sitemaps, avec configuration guidée, planification, suivi des documents et reprise persistante. Voir le [guide des connecteurs](docs/user/data-sources.fr.md).
- **🔍 Questions** — Recherche hybride (mots-clés + vecteurs) avec re-ranking et **sources citées**. Six stratégies de récupération choisies adaptativement par question — jusqu'à une boucle agentique ReAct pour le raisonnement multi-étapes. **Voyez exactement comment chaque réponse a été construite** : étapes du pipeline en direct, timeline mesurée côté serveur, interrupteurs par module et comparaison A/B d'un module en un clic.
- **🎓 Fine-tuning** — Spectra construit un dataset d'entraînement à partir de votre corpus, puis grave le savoir dans les poids du modèle (QLoRA/DPO, CPU ou GPU). Les réponses approuvées alimentent une boucle d'apprentissage continu.
- **📦 Déploiement** — En sortie, un fichier GGUF unique, exécutable partout (llama.cpp, Ollama, LM Studio…). Évaluation intégrée, comparaison A/B et benchmarks d'ablation prouvent le gain à chaque étape.
- **🧹 Désherber (Cleanup)** — Module optionnel 100 % lecture seule (`/cleanup`) analysant les dossiers locaux du serveur et **SharePoint Online** pour repérer copies exactes, quasi-copies texte (MinHash LSH) et anciennes versions, avec révision sécurisée, annulation atomique et export streaming `archive.xlsx`. Voir le [guide Désherber](docs/user/cleaning.fr.md) ([EN](docs/user/cleaning.en.md)).

| | |
|:---:|:---:|
| <img src="docs/assets/playground.png" alt="Dialoguer avec vos documents, réponses sourcées" width="100%"> | <img src="docs/assets/training.png" alt="Fine-tuner un modèle local sur votre corpus" width="100%"> |
| **Interrogez** vos documents — réponses avec sources citées | **Fine-tunez** un modèle local qui garde le savoir |

*Curieux du fonctionnement réel de la fusion hybride, du re-ranking et de la compression de contexte — et du **pourquoi** ? → **[Les internes du pipeline RAG](docs/tech/rag-pipeline.fr.md)** · **[Architecture](docs/architecture.en.md)***

Comparez les réglages RAG sur [Onyx EnterpriseRAG-Bench](docs/tech/enterprise-rag-bench.fr.md#comparaison-reproductible-sur-120-questions) avec des lots de réglage et de validation fixes, des mesures appariées et le juge officiel.

## 📚 Documentation

Tout est accessible depuis l'**[index de la documentation](docs/README.md)**, ou allez directement au but :

| Guide | Contenu |
|---|---|
| **[Getting Started](docs/getting-started.en.md)** | Installation pas-à-pas, téléchargement des modèles, profils Docker |
| **[Architecture & Services](docs/architecture.en.md)** | Chaque service en détail : internals RAG, ingestion, évaluation, stack technique |
| **[Configuration](docs/configuration.en.md)** | Toutes les variables d'environnement, endpoints de santé, métriques Prometheus |
| **[Manuel utilisateur](docs/user/user-manual.fr.md)** ([EN](docs/user/user-manual.en.md)) | Parcours complet de l'interface web |
| **[Module « Désherber »](docs/user/cleaning.fr.md)** ([EN](docs/user/cleaning.en.md)) | Analyse lecture seule : doublons, quasi-copies, anciennes versions et SharePoint Online |
| **[Référence technique](docs/tech/technical-doc.fr.md)** | Détail au niveau implémentation |
| **[Comment marche Spectra](docs/user/documentation-pedagogique.fr.md)** ([EN](docs/user/documentation-pedagogique.en.md)) | Les idées en clair : embeddings, BM25 + RRF, les stratégies RAG, DPO/QLoRA |
| **[Guide llama.cpp](docs/tech/llama-cpp.fr.md)** | Détails et réglages du moteur d'inférence |
| **[Fiabilité](docs/process/reliability.fr.md)** · **[Sécurité](SECURITY.md)** | Garanties opérationnelles et politique de sécurité |

**Stack :** Java 25 / Spring Boot 4 · React 19 · llama.cpp · Qdrant · Python (fine-tuning, parsing, re-ranking) — détaillée dans [Architecture](docs/architecture.en.md#technology-stack).

Qdrant conserve les vecteurs dans `data/qdrant`. Voir le [guide Qdrant](docs/tech/qdrant-pilot.fr.md) pour démarrer avec un index neuf et comparer les moteurs.

## Cycle de vie GED, archivage et conservation de l'audit

- **Archivage (`ARCHIVED`) :** un document archivé conserve sa fiche et ses chunks, mais est **exclu de toutes les réponses RAG** (dense, BM25, hybride, long contexte, agentique), des **nouveaux datasets de fine-tuning** et des **brouillons de benchmark**. Sa réactivation (`ARCHIVED → INGESTED`) le rend immédiatement visible sans réingestion. Les paires déjà générées et les modèles déjà entraînés ne changent pas (régénérer le dataset ou réentraîner si nécessaire).
- **Audit conservé après suppression :** la suppression d'un document conserve son historique `ged_audit_log` et enregistre un événement `DELETED` (avec le nom de fichier par défaut, désactivable via `SPECTRA_GED_AUDIT_KEEP_FILE_NAME=false` — attention aux données personnelles éventuelles dans les noms de fichiers). L'audit d'un document supprimé est conservé **10 ans** après son dernier événement `DELETED` (`SPECTRA_GED_AUDIT_RETENTION_YEARS`, `0` = sans limite) puis purgé par lots. Tant que les comptes utilisateurs ne sont pas activés, l'acteur enregistré reste indicatif.
- **Purge automatique par ancienneté (`RetentionPolicyService`) :** désactivée par défaut (`0`). Lorsqu'elle est activée, elle ne purge que la fiche GED et les index — elle **ne touche jamais aux fichiers sources** et **n'a aucune valeur de règle légale**. Avec l'exclusion de `ARCHIVED`, l'archivage automatique retire aussi les documents des réponses RAG.

## Accès MCP pour les agents

Activez `SPECTRA_MCP_ENABLED=true` et configurez `SPECTRA_API_KEY` pour exposer le serveur Streamable HTTP en lecture seule sur `/mcp`. Les résultats de recherche fournissent une référence que l’agent peut passer à `spectra_read_document` pour relire la révision citée et continuer avec un curseur. `spectra_ask` fournit le rapport de citations lorsqu’il est disponible.

Sur une instance partagée, `SPECTRA_MCP_CALLERS_JSON` attribue à chaque appelant une clé et des collections autorisées. Consultez le [guide de configuration MCP](docs/configuration.en.md#network-exposure--api-authentication).

<!-- ecosystem:start -->
## 🧩 Écosystème

Trois projets open source, publiés sous le même espace Docker Hub, utilisables seuls et branchés entre eux par MCP :

| Projet | Ce qu'il fait | Image | Licence |
|---|---|---|---|
| [Kafka SQL Explorer](https://github.com/devdownin/Kafkaexplorer) | Explorer Kafka, l'interroger en Flink SQL, l'auditer avec l'IA — et le servir aux agents en serveur MCP en lecture seule | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **SpectraLLM** *(ce projet)* | Transformer vos documents en IA privée et fine-tunée — RAG local, fine-tuning, et un serveur MCP sur le corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Kex-anHarness](https://github.com/devdownin/Kex-anHarness) | Un agent IA gouverné qui agit par des outils MCP — supervision, validations humaines, piste d'audit | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

Comment ils s'emboîtent : Kex-anHarness lit Kafka par le serveur MCP de Kafka SQL Explorer et cherche dans les documents par celui de SpectraLLM ; Kafka SQL Explorer peut prendre SpectraLLM comme fournisseur de LLM privé.

**Les trois ensemble**, depuis les images publiées — rien n'est construit :

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Les ports, un seul plan pour les trois : **8080** Kafka SQL Explorer · **8081** Kex-anHarness · **8088** / **8089** interface / API SpectraLLM · **9092** Kafka. La stack propre de SpectraLLM garde 80 / 8080 quand elle tourne seule ; `SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089` la place à côté des deux autres.
<!-- ecosystem:end -->

## 🤝 Contribuer

Issues et pull requests bienvenues — voir [CONTRIBUTING.md](CONTRIBUTING.md). Curieux de la suite ? → **[Roadmap](ROADMAP.fr.md)**. Si Spectra vous est utile, une ⭐ aide les autres à le découvrir.

## 📄 Licence

**GNU AGPL-3.0** — utilisez, modifiez et auto-hébergez librement, en production, sur site ou hors ligne. L'AGPL est un copyleft fort : si vous exploitez une version modifiée comme service réseau, vous devez rendre les sources correspondantes accessibles à ses utilisateurs. Texte complet dans [LICENSE](LICENSE).

---

<div align="center">

*De vos documents bruts à l'expertise métier — le tout sur votre matériel.*

</div>
