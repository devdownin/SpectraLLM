<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/brand/rag-dark.svg">
  <img src="docs/assets/brand/rag.svg" alt="Argos RAG" width="96">
</picture>

# Argos RAG

### Une connaissance privée, avec ses sources

**Interrogez vos propres documents. Vérifiez la source de chaque réponse. Gardez tout sur votre machine.**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![Licence : AGPL v3](https://img.shields.io/badge/License-AGPL_v3-6D4AFF.svg)](LICENSE)

[Site web](https://devdownin.github.io/SpectraLLM/) · [Ce que vous pouvez faire](#ce-que-vous-pouvez-faire) · [Démarrage rapide](#démarrage-rapide) · [Visite guidée](#visite-guidée) · [Pour vos agents IA](#vos-documents-pour-vos-agents-ia) · [Sous le capot](#sous-le-capot) · [Documentation](#documentation) · [English](README.md)

</div>

---

La réponse existe. Elle est page 47 d'un contrat, dans un mode opératoire que personne n'a ouvert depuis mars, ou dans la troisième version d'un fichier Word. Une IA publique ne l'a jamais vue, et vous n'avez pas le droit de la lui envoyer.

Argos RAG lit ces documents sur votre propre matériel et répond à vos questions en citant les passages utilisés. Pour aller plus loin, il entraîne un modèle local à votre vocabulaire et vous le remet en un seul fichier.

![Playground d'Argos RAG : une question, la réponse et les trois documents dont elle provient](docs/assets/playground.png)

## Ce que vous pouvez faire

| Vous voulez… | Argos RAG vous donne |
|---|---|
| Trouver une réponse dans des centaines de fichiers | Une recherche par le sens et par les mots exacts à la fois, avec les passages sources sous chaque réponse |
| Reprendre l'existant | PDF, Word, HTML, Markdown, CSV, JSON, XML, Avro, archives ZIP et adresses web |
| Garder le tout à jour | Des dossiers locaux, espaces S3 ou MinIO, sites web et sites SharePoint Online synchronisés |
| Comprendre une mauvaise réponse | La durée et l'effet de chaque étape, des comparaisons côte à côte et des conseils tirés des votes |
| Obtenir un modèle qui parle votre langue | Un jeu d'entraînement issu de vos documents, puis un modèle spécialisé exporté en un seul fichier GGUF |
| Trier des années de copies | Une analyse facultative, en lecture seule, qui repère doublons et anciennes versions sans jamais supprimer un fichier |

## Démarrage rapide

Il faut Docker avec Compose v2, 16 Go de mémoire et environ 5 Go de disque pour les modèles par défaut. Une carte graphique aide, sans être obligatoire.

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
git switch --detach v0.22.0             # la version dont sont issues les images publiées
./scripts/start.sh --first-run --hub    # télécharge modèles et images, puis ouvre le navigateur
```

Déposez un PDF sur la page **Ingestion**, puis posez votre première question dans le **Playground**. Sur processeur seul, comptez 20 à 60 secondes par réponse.

Les ports restent sur votre machine par défaut. Avant de partager l'instance, renseignez `SPECTRA_API_KEY` dans `.env` : sans cette clé, il n'y a aucune authentification. Sous Windows, utilisez `scripts\start.bat`.

Trois fonctions décrites plus bas sont plus récentes que `v0.22.0` et n'existent que sur `main` : SharePoint comme source de réponses, la passerelle `/v1` et l'historique conservé avec chaque modèle entraîné. Pour les essayer, restez sur `main` et retirez `--hub` : les images sont alors construites sur votre machine.

## Visite guidée

**Voir comment une réponse a été construite.** La trace montre chaque étape, mesurée par le serveur : reformulation de la question, recherche, tri, rédaction.

![Algorithm Trace : durée de chaque étape et passages retenus](docs/assets/playground-trace.png)

**Changer un réglage, comparer le résultat.** Deux configurations répondent à la même question côte à côte, et vous votez pour la meilleure.

![Deux configurations répondent à la même question](docs/assets/rag-ab-comparison.png)

**Laisser les votes guider les réglages.** Le conseiller relie les réponses mal notées à l'étape en cause et propose le réglage à changer.

![RAG Advisor : analyse du corpus, votes par module et réglages conseillés](docs/assets/rag-advisor-feedback.png)

## Privé par conception

- **Les modèles tournent à côté des documents.** Questions, documents et réponses ne partent vers aucun service hébergé.
- **Il peut fonctionner sans aucune sortie.** Un mode isolé place les conteneurs sur un réseau sans accès à internet, et [`scripts/privacy_audit.py`](scripts/privacy_audit.py) le vérifie.
- **Les citations sont contrôlées.** Argos RAG compare ce que cite une réponse aux passages qui lui ont été fournis.
- **Les sources sont seulement lues.** Les connecteurs et l'analyse de tri ne modifient jamais vos fichiers d'origine.

Pour le mode isolé, téléchargez d'abord les modèles, puis démarrez avec :

```bash
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.airgap.yml up -d
```

## Un modèle à vous

La recherche trouve le bon passage. Le fine-tuning va plus loin : le modèle apprend vos termes et votre façon de répondre.

```mermaid
flowchart LR
    D["Vos documents"] --> Q["Questions et réponses<br/>générées en local"]
    V["Réponses approuvées<br/>par vos utilisateurs"] --> Q
    Q --> T["Fine-tuning<br/>QLoRA ou DPO"]
    T --> G["Un fichier GGUF<br/>avec son historique"]
    G --> P["Essai dans le<br/>Playground"]
    P -.-> V
```

Démarrez le service d'entraînement avec `./scripts/start.sh --trainer`. Un processeur suffit pour un premier essai, une carte graphique le rend praticable. Le fichier s'utilise dans llama.cpp et les outils compatibles, et garde la trace des documents et réglages qui l'ont produit.

## Vos documents, pour vos agents IA

Deux portes, toutes deux sous votre contrôle :

- **Un serveur MCP, en lecture seule et désactivé par défaut.** Six outils permettent à un assistant de chercher, interroger, lister et lire les documents, avec leurs citations. Des ressources donnent l'état du service et les collections, et deux prompts guident une réponse sourcée. Chaque appelant peut avoir sa clé, ses collections et sa limite de débit, et une page de navigateur est refusée tant que vous n'autorisez pas son origine. Activez-le avec `SPECTRA_MCP_ENABLED=true` et une clé d'API.
- **Une passerelle compatible OpenAI sur `/v1`.** Vos outils internes utilisent le modèle local par une adresse limitée en débit et mesurée, sans atteindre directement le serveur de modèles.

## Sous le capot

```mermaid
flowchart LR
    SRC["Fichiers, dossiers, S3,<br/>sites web, SharePoint"] --> ING
    subgraph RAG["Argos RAG"]
        UI["Interface React<br/>:80"] --- API["API Spring Boot<br/>:8080"]
        ING["Extraction, nettoyage,<br/>découpage"] --> IDX["Vecteurs Qdrant<br/>+ mots-clés BM25"]
        IDX --> API
        API --- LLM["Deux serveurs llama.cpp<br/>dialogue et embeddings"]
        API -. "facultatif" .-> TR["Service d'entraînement"]
    end
    AG["Agents IA"] -- "MCP en lecture seule" --> API
    APP["Outils internes"] -- "/v1" --> API
```

| Couche | Technologies |
|---|---|
| **Backend** | Java 25, Spring Boot 4.1, Spring AI 2.0 (MCP), H2, Micrometer |
| **Recherche** | Qdrant 1.21, BM25 persisté, fusion RRF, reclassement ONNX dans la JVM |
| **Modèles** | llama.cpp, Qwen2.5-7B-Instruct et nomic-embed-text par défaut, Unsloth ou PEFT pour l'entraînement |
| **Interface** | React 19, TypeScript, Vite, Tailwind CSS, en français et en anglais |

La recherche hybride et le reclassement sont actifs dès le départ. Les stratégies plus lourdes (recherche agentique, évaluation corrective, compression, requêtes multiples) sont facultatives : mesurez-les sur votre corpus avant de les garder.

**Ce qu'il laisse aux autres.** Argos RAG n'entraîne pas de modèle à partir de zéro, n'agit pas sur vos systèmes et ne lit pas de métriques en direct. Il tourne en une seule instance.

## Feuille de route

| Statut | Capacité |
|---|---|
| **Implémenté** | Tout ce qui est décrit ci-dessus ; les trois fonctions signalées au démarrage rapide attendent une version |
| **En cours** | Mesure de la qualité de recherche sur un corpus réel ; essai de l'analyse de tri sur un vrai site SharePoint |
| **Planifié** | Comptes, rôles et droits par document ; connecteurs Confluence, Google Drive et OneDrive |
| **À l'étude** | Plusieurs instances, espaces d'équipe, recherche dans les images et les schémas |

Aujourd'hui, une seule clé partagée protège toute l'instance : il n'y a pas encore de comptes. Détail dans [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md).

## Documentation

| Je veux… | Lire |
|---|---|
| Utiliser l'interface | [`docs/user/user-manual.fr.md`](docs/user/user-manual.fr.md) |
| Brancher des dossiers, S3, un site ou SharePoint | [`docs/user/data-sources.fr.md`](docs/user/data-sources.fr.md) |
| Trier doublons et anciennes versions | [`docs/user/cleaning.fr.md`](docs/user/cleaning.fr.md) |
| Comprendre la conception | [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) |
| Voir tous les réglages | [`.env.example`](.env.example) |
| L'exploiter sans risque | [`SECURITY.md`](SECURITY.md) · [`CHANGELOG.md`](CHANGELOG.md) |

## Contribuer

Commencez par [`CONTRIBUTING.md`](CONTRIBUTING.md) et le [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md), et lancez `./scripts/verify.sh` avant d'ouvrir une pull request. Les README français et anglais doivent garder les mêmes titres : un test le vérifie.

## Licence et statut

Développement actif, dernière version `v0.22.0`, images pour `linux/amd64` et `linux/arm64`. [GNU Affero General Public License v3.0](LICENSE). Argos RAG s'appelait SpectraLLM : le dépôt, les images `spectrallm`, les outils `spectra_*` et les réglages `SPECTRA_*` gardent ce nom.

---

Argos RAG fonctionne seul. Dans la [suite ARGOS](https://github.com/devdownin/Argos), il est la mémoire documentaire : Argos Supervisor l'interroge pendant une enquête.

<details>
<summary><strong>Le lancer avec Argos Explorer et Argos Supervisor</strong></summary>

<!-- ecosystem:start -->
### Pile rapide Docker Hub

Trois images MCP `compagnonsdudev` reliées entre elles (au sein de la [suite ARGOS](https://github.com/devdownin/Argos) à 6 applications) :

| Projet | Ce qu'il fait | Image | Licence |
|---|---|---|---|
| [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) | Explorer Kafka, l'interroger en Flink SQL, l'auditer avec l'IA — et le servir aux agents en serveur MCP en lecture seule | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **Argos RAG** *(ce projet)* | Transformer vos documents en IA privée et fine-tunée — RAG local, fine-tuning, et un serveur MCP sur le corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) | Un agent IA gouverné qui agit par des outils MCP — supervision, validations humaines, piste d'audit | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

Supervisor lit Kafka via le MCP d'Explorer et interroge les documents via celui de RAG ; Explorer peut utiliser RAG comme LLM privé.

**Lancer les trois depuis les images publiées** (sans build) :

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Ports : **8080** Explorer · **8081** Supervisor · **8088**/**8089** RAG UI/API (`SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089`) · **9092** Kafka. Pile complète : [Argos Portal](https://github.com/devdownin/Argos).
<!-- ecosystem:end -->

</details>
