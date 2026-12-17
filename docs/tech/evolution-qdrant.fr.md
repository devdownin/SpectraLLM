# SpectraLLM — Dossier d’évolution technique

**Fichier :** `evolspectra_v1.2.md`
**Version :** 1.2 *(amendée suite à l’audit de l’existant du dépôt et à la relecture des sources Qdrant)*
**Date :** 17 décembre 2026
**Statut :** proposition d’évolution consolidée, à instruire et à valider par benchmark
**Base fonctionnelle :** dépôt SpectraLLM (branche `main` au 17/12/2026) et spécification `Specification_SpectraLLM_Nettoyage_Qualification_v5.md` (version 3.1, analyse multi-dossiers)
**Sources techniques :** cinq ressources Qdrant fournies par le demandeur, relues dans leur source officielle (voir § 18).

---

## 0. Ce qui change par rapport à la v1.1

| Sujet | v1.1 | v1.2 |
|---|---|---|
| Point de départ | Architecture décrite, sans audit du dépôt | **Relevé de l’existant** (§ 2.2) : l’hybride dense + lexical, la fusion RRF/DBSF, l’INT8, les collections versionnées par alias, le contrat d’embedding et le reranker existent déjà |
| Version de Qdrant | Non relevée | **v1.16.3 déployée** : TurboQuant (≥ 1.18), `bits8` (≥ 1.20), RRF pondéré (≥ 1.17) et le paramètre `memory` (≥ 1.19) sont **indisponibles**. Ajout d’une phase de montée de version |
| ACL | Filtre supposé disponible | **Aucune authentification par utilisateur ni ACL** dans SpectraLLM : c’est un chantier préalable, séparé |
| GED | « GED externe, source de vérité » | La GED est **interne** à SpectraLLM ; les champs de version, validité et autorité **n’existent pas encore** |
| Reranker | « À n’ajouter que si le gain est démontré » | Un cross-encoder tourne **déjà par défaut** (20 candidats) : la question est de le **garder, le réduire à 10 ou le retirer** |
| « Oracle nDCG@10 » | Présenté comme méthode Qdrant | Renommé **plafond de classement** ; l’« oracle » existant du banc est un oracle de *génération*, pas de classement |
| Multimodal local | ColModernVBERT / ColPali prioritaires | **Écartés pour le français** : FastEmbed les décrit comme anglais uniquement (ColPali sous licence `gemma`) |
| Quantification | TurboQuant 8 bits comme première étape | `bits8` = même ×4 que l’INT8 déjà disponible : **le gain mémoire vient de `bits4` (×8)** |
| Vertex AI | « Vertex AI + Batch API −50 % » | Renommé **Gemini Enterprise Agent Platform** ; une entrée par requête via le SDK ; la remise de 50 % n’est documentée que pour la Batch API de l’API Gemini |
| Formula Queries | Bonus fixes ajoutés au score fusionné | **Poids calibrés sur l’échelle du score fusionné** (un score RRF vaut environ 0,016) |
| Multivecteur | Rescoring `mLateOn` sans chiffrage | **Coût de stockage chiffré** (~×85 par passage) avant toute décision |

---

## 1. Synthèse exécutive

SpectraLLM dispose déjà d’une base de recherche avancée sur Qdrant. L’évolution proposée ne consiste donc pas à construire une recherche hybride, mais à :

1. **Mesurer et régler l’existant** : comparer la fusion applicative actuelle (BM25 Java + dense), l’hybride natif Qdrant (RRF, DBSF) et le reranker en place, sur des requêtes de référence et contre le plafond de classement.
2. **Lever deux prérequis** : monter Qdrant de 1.16.3 à 1.20.x (indispensable pour TurboQuant et le RRF pondéré) et modéliser dans la GED les métadonnées de version, de validité et d’autorité que les Formula Queries doivent lire.
3. **Classer par étapes dans Qdrant** : filtres, fusion, Formula Queries calibrées, puis rescoring éventuel, et ne garder un reranker externe que s’il bat la fusion réglée sur des requêtes tenues à l’écart.
4. **Évaluer des embeddings locaux** (`Qwen3-Embedding-0.6B` via `llama-server`, déjà pris en charge) dans une collection séparée, sans migration brutale ; les API externes (Jina v5, Gemini) restent optionnelles et encadrées.
5. **Réduire la mémoire** avec TurboQuant `bits4` face à l’INT8 actuel, après la montée de version.
6. **Traiter à part l’authentification et les ACL par utilisateur**, sans lesquelles aucune promesse de filtrage par droits n’est tenable.

### Décisions recommandées

| Décision | Recommandation | Motif |
|---|---|---|
| Moteur vectoriel | Conserver Qdrant, **monter en 1.20.x** | Filtres, fusion, Formula Queries et rescoring dans une même requête ; TurboQuant exige ≥ 1.18, `bits8` ≥ 1.20 |
| Recherche hybride | **Mesurer avant de changer** : fusion applicative actuelle vs hybride natif (RRF, DBSF, RRF pondéré) | Les deux scénarios sont déjà codés |
| Embedding | Garder `nomic-embed-text` comme référence ; candidat prioritaire `Qwen3-Embedding-0.6B` local | Souveraineté, Apache-2.0, déjà servi par `llama-server` |
| Reranker | Mesurer le cross-encoder actuel à 20 puis 10 candidats contre la fusion réglée | Il tourne déjà ; le garder seulement s’il gagne sur des requêtes tenues à l’écart |
| Règles métier | Formula Queries **après** modélisation GED des champs nécessaires | Les champs n’existent pas encore dans le payload |
| Quantification | TurboQuant `bits4` vs INT8, après montée de version | `bits8` n’apporte pas de gain mémoire face à l’INT8 |
| Multimodal | POC page par page avec un modèle **multilingue** ou une API sur périmètre autorisé | ColModernVBERT et ColPali sont anglais uniquement |
| ACL | Chantier séparé, préalable aux filtres par droits | Une seule clé d’API aujourd’hui |
| Migration | Collections versionnées par alias (mécanisme existant) | Pas de mélange d’espaces vectoriels |

---

## 2. Périmètre, existant et limites

### 2.1 Architecture de référence

- Spring Boot 4 / Java 25 comme couche applicative et orchestrateur ;
- Docling (service `docparser`) pour l’extraction et la structuration ;
- **Qdrant v1.16.3** (`QDRANT_IMAGE_TAG`, stockage `data/qdrant`) pour la recherche vectorielle ;
- `nomic-embed-text` servi en GGUF par `llama-server` (`llm-embed`), fenêtre vérifiée par le tokenizer servi (`SPECTRA_EMBEDDING_MAX_INPUT_TOKENS=2048`) ;
- `llama-server` (`llm-chat`) pour la génération ;
- index BM25 Java (français : mots vides, accents, pluriels) ;
- reranker cross-encoder ONNX `cross-encoder/mmarco-mMiniLMv2-L12-H384-v1` ;
- **GED interne** (cycle de vie, archivage exclu du RAG, audit) ;
- module Désherber pour l’analyse multi-dossiers (copies exactes, quasi-copies, familles de versions).

### 2.2 Relevé de l’existant (as-built)

| Capacité | État | Réglages |
|---|---|---|
| Hybride dense + BM25, fusion dans l’application | **Actif par défaut** | `SPECTRA_HYBRID_SEARCH_ENABLED=true`, `SPECTRA_HYBRID_BM25_TOP=20` |
| Hybride natif Qdrant (vecteur sparse calculé en Java avec la tokenisation du BM25, pondération IDF par Qdrant) | **Codé, désactivé par défaut** ; collection à reconstruire | `SPECTRA_QDRANT_NATIVE_HYBRID=false` |
| Fusion native RRF ou DBSF, constante `k`, profondeur lexicale | Codé | `SPECTRA_QDRANT_HYBRID_STRATEGY=rrf\|dbsf\|dense\|sparse`, `SPECTRA_QDRANT_RRF_K=60`, `SPECTRA_QDRANT_LEXICAL_CANDIDATES` |
| Filtres dans chaque recherche préalable (dense et lexicale) et au niveau final | Codé | — |
| Quantification INT8 scalar (originaux sur disque, rescoring, suréchantillonnage) | Codé, désactivé par défaut | `SPECTRA_QDRANT_INT8=false`, `SPECTRA_QDRANT_OVERSAMPLING=2` |
| Réglages HNSW, recherche exacte, ACORN, regroupement par document | Codé | `SPECTRA_QDRANT_HNSW_*`, `SPECTRA_QDRANT_ACORN`, `SPECTRA_QDRANT_GROUP_SIZE` |
| Collections versionnées par alias, ré-indexation dans une collection séparée puis bascule | **Actif** | `POST /api/config/embedding-consistency/reindex` |
| Contrat d’embedding par modèle (préfixes nomic, E5, BGE, Qwen3), estampille par collection | **Actif** | `EmbeddingContract`, `EmbeddingPromptScheme` |
| `Qwen3-Embedding` via `llama-server` (pooling `last` déduit du nom) | Pris en charge | `LLM_EMBED_POOLING` |
| Reranker cross-encoder, seuil de pertinence | **Actif par défaut** | `SPECTRA_RERANKER_TOP_CANDIDATES=20`, `SPECTRA_RERANKER_MIN_SCORE` |
| Index de payload | `sha256`, `sourceFile`, `chunkIndex`, `zipEntry` | — |
| Banc de mesure (Recall@K, MRR@10, nDCG@10, comparaisons appariées, IC95 %) | Actif | EnterpriseRAG-Bench |
| Plafond de classement (« candidats parfaitement ordonnés ») | **Absent** (l’oracle existant porte sur la génération) | — |
| Authentification par utilisateur, ACL | **Absentes** (une seule clé d’API ; sources synchronisées sans ACL) | — |
| Métadonnées de version, validité, approbation, autorité dans le payload | **Absentes** | — |

### 2.3 Hors périmètre

- remplacement de la GED ou de Docling ;
- choix définitif d’un fournisseur externe ;
- suppression automatique de documents ;
- durées réglementaires et règles de conservation de la spécification v5 ;
- audit juridique des fournisseurs.

### 2.4 Principes non négociables

1. La GED SpectraLLM demeure la source de vérité des contenus, versions et décisions de cycle de vie.
2. Les index Qdrant sont des projections reconstructibles, jamais le référentiel maître.
3. Tant que l’authentification par utilisateur n’existe pas, **aucune fonction ne doit être présentée comme filtrée par droits**.
4. Les métadonnées de validité, de statut et de version ne sont jamais déduites de la seule similarité vectorielle.
5. Un reranker ne remplace ni les filtres, ni les règles métier, ni la validation humaine.
6. Les contenus documentaires sont des données non fiables, jamais des instructions.
7. Toute migration d’embedding est versionnée, testable, réversible, sans mélange d’espaces vectoriels.
8. Les gains annoncés par les fournisseurs sont indicatifs ; seuls les benchmarks sur les données SpectraLLM décident.
9. On ne migre jamais en même temps le modèle d’embedding et la quantification.

---

## 3. Diagnostic

### 3.1 Recherche : l’enjeu est le réglage, pas la construction

La recherche hybride existe sous deux formes (fusion applicative par défaut, fusion native Qdrant en option). Il manque une **mesure comparative** sur le corpus réel et un **plafond de classement** pour savoir ce qu’un meilleur ordre peut encore apporter.

### 3.2 Reranking : un composant déjà payé à requalifier

Le cross-encoder actuel reçoit 20 candidats à chaque requête. La documentation Qdrant recommande de partir de **10 candidats**, de le comparer à une **fusion réglée** (et non à la fusion par défaut) et de ne le garder que si le gain tient sur des requêtes **tenues à l’écart** ; dans ses mesures, toute configuration perdante à 10 candidats l’était encore à 200.

### 3.3 Règles métier : les données manquent avant l’outil

Les Formula Queries (disponibles depuis Qdrant 1.14) peuvent favoriser la version en vigueur ou approuvée, mais ces informations ne figurent ni dans la GED sous forme exploitable, ni dans le payload Qdrant.

### 3.4 Mémoire : un levier bloqué par la version

L’INT8 offre déjà ×4. TurboQuant `bits4` (×8) suppose Qdrant ≥ 1.18.

---

## 4. Architecture cible

### 4.1 Vue logique

Les règles déterministes et le rescoring s’exécutent **dans Qdrant**, avant la troncature, afin qu’un document en vigueur ne soit pas éliminé avant d’atteindre Spring Boot.

```text
                         ┌──────────────────────────┐
                         │       Client / API       │
                         └────────────┬─────────────┘
                                      │
                         ┌────────────▼─────────────┐
                         │ Spring Boot / RagService │
                         └────────────┬─────────────┘
                                      │
                   ┌──────────────────▼──────────────────┐
                   │ Compréhension de la requête         │
                   │ normalisation, filtres explicites   │
                   │ (périmètre, catégories, période),   │
                   │ droits : cible, après chantier ACL  │
                   └──────────────────┬──────────────────┘
                                      │
              ┌───────────────────────▼───────────────────────┐
              │ Retrieval                                     │
              │ EmbeddingProvider (dense)   Sparse BM25 Java  │
              └───────────────┬─────────────────┬─────────────┘
                              │                 │
                         ┌────▼─────────────────▼────┐
                         │      Qdrant ≥ 1.20        │
                         │ 1. Prefetch dense+sparse  │
                         │    (filtres à chaque      │
                         │     branche)              │
                         │ 2. Fusion RRF / RRF       │
                         │    pondéré / DBSF         │
                         │ 3. Rescoring (option)     │
                         │ 4. Formula Queries        │
                         │    calibrées              │
                         └────────────┬──────────────┘
                                      │ shortlist (10)
                         ┌────────────▼─────────────┐
                         │ Reranker cross-encoder   │
                         │ conservé seulement s’il  │
                         │ bat la fusion réglée     │
                         └────────────┬─────────────┘
                                      │
                         ┌────────────▼─────────────┐
                         │ Contexte : dédoublonnage,│
                         │ citations vérifiées      │
                         └────────────┬─────────────┘
                                      │
                         ┌────────────▼─────────────┐
                         │ llama-server (génération)│
                         └──────────────────────────┘
```

### 4.2 Responsabilités

| Composant | Responsabilité | Existant |
|---|---|---|
| `EmbeddingProvider` | Vecteurs selon un contrat versionné et une tâche explicite | À extraire de `EmbeddingContract` / `EmbeddingPromptScheme` |
| Fournisseur sparse | Vecteur lexical cohérent avec le BM25 Java | `QdrantStore.sparseVector()` |
| Service de recherche | Requêtes Qdrant (prefetch, fusion, formules) | `QdrantStore`, `FilteredVectorSearch` |
| Reranker | Réordonner une shortlist bornée si le gain est démontré | `RerankerClient` |
| Construction du contexte | Dédoublonner, citer, revalider les droits (cible) | Pipeline RAG existant |
| Projection d’index | Synchroniser Qdrant depuis la GED | Ingestion, sources synchronisées, ré-indexation |
| Évaluation | Qualité, plafond de classement, latence, coûts | Banc EnterpriseRAG, à compléter |

---

## 5. Prérequis techniques

### 5.1 Montée de version Qdrant (1.16.3 → 1.20.x)

- Qdrant impose de **monter une version mineure à la fois**, en passant par le dernier correctif de chacune : 1.16.3 → 1.17.x → 1.18.x → 1.19.x → 1.20.x (1.20.4 au 17/12/2026).
- Garder le client dans un écart d’une version mineure avec le serveur.
- Lire les notes de version de chaque étape ; sauvegarder `data/qdrant` avant chaque saut ; rejouer les tests d’intégration Qdrant (`Vector store integration`).
- Remplacer le réglage hérité `always_ram` par le paramètre **`memory`** (1.19). Correspondance : `always_ram: true` équivaut à `pinned`.
- Ce que la montée débloque : RRF pondéré (1.17), TurboQuant (1.18), `memory` (1.19), `bits8` (1.20).

### 5.2 Métadonnées GED pour le classement

Modéliser dans la GED, puis propager au payload, les champs nécessaires aux Formula Queries : version en vigueur, statut d’approbation, date d’effet et de fin, autorité de la source, type documentaire. Les familles de versions du module Désherber peuvent alimenter des propositions, mais **seule une décision humaine** fixe la version en vigueur.

### 5.3 Authentification et ACL (chantier séparé)

Comptes utilisateurs, groupes, droits par document, import des droits des sources synchronisées (SharePoint, S3, dossiers), puis filtre obligatoire sur chaque branche de recherche et revalidation dans la construction du contexte. Tant que ce chantier n’est pas livré, le filtrage reste limité au périmètre (collections, catégories, sources, période).

---

## 6. Recherche hybride

### 6.1 Recommandation

Comparer, sur le même corpus et le même prétraitement :

1. **la fusion applicative actuelle** (BM25 Java + dense) ;
2. **l’hybride natif Qdrant** en RRF (`k` à régler) ;
3. **l’hybride natif en DBSF** ;
4. **le RRF pondéré** (après montée en 1.17+).

Paramètres : profondeur dense, profondeur lexicale (50 à 100 candidats par branche pour le POC), méthode de fusion, constante `k`, poids, limite après fusion.

### 6.2 Représentation sparse

- Le vecteur sparse natif réutilise déjà la tokenisation du BM25 Java : c’est l’option « BM25 en Java » que la v1.1 recommandait d’évaluer.
- `Qdrant/bm25` (FastEmbed) gère le français (racinisation Snowball et mots vides). Pour le comparer, **figer le même prétraitement**, sinon on mesure la tokenisation et non la méthode.
- SPLADE (`prithivida/Splade_PP_en_v1`) est anglais ; miniCOIL et BM42 sont à mesurer sur les textes français, les références et l’OCR avant toute adoption.

### 6.3 Filtres et critères de classement

**Filtres bloquants (chaque branche)** : périmètre (collection, dossiers, sources), documents archivés ou en quarantaine, statut non publiable ; **droits par utilisateur après le chantier ACL**.

**Critères de classement (Formula Queries)** : version en vigueur, approbation, autorité, fraîcheur par décroissance sur la date d’effet, type documentaire. Une version approuvée et applicable prime sur un document plus récent non approuvé.

### 6.4 Calibration des Formula Queries

Un score RRF vaut environ 1/(k + rang), soit **≈ 0,016** pour k = 60. Des bonus fixes de l’ordre de 1 écraseraient la pertinence. Les poids doivent être **exprimés à l’échelle du score fusionné** (ou appliqués après une fusion DBSF, dont les scores sont normalisés), testés sur des requêtes portant sur la version en vigueur et sur l’historique.

```text
query_points:
  prefetch:
    - query: <dense>   using: dense    limit: K_dense   filter: <périmètre>
    - query: <sparse>  using: lexical  limit: K_sparse  filter: <périmètre>
  query: { fusion: rrf | dbsf }
  # étape suivante, en prefetch imbriqué :
  formula:
    sum:
      - $score
      - mult: [w_current,  { key: is_current_version,  match: true }]
      - mult: [w_approved, { key: approval_status,     match: APPROVED }]
      - mult: [w_recency,  gauss_decay(valid_from)]
  # w_* calibrés sur l’échelle de $score (≈ 0,01–0,05 en RRF)
  limit: 10
```

---

## 7. Embeddings et gouvernance des modèles

### 7.1 Contrat applicatif

Extraire de `EmbeddingContract` / `EmbeddingPromptScheme` un contrat `EmbeddingProvider` explicite, en ajoutant les tâches `CLUSTERING` et `CLASSIFICATION` pour les usages GED :

```java
public enum EmbeddingTask { RETRIEVAL_DOCUMENT, RETRIEVAL_QUERY, CLUSTERING, CLASSIFICATION }

public interface EmbeddingProvider {
    EmbeddingModelDescriptor descriptor();
    List<EmbeddingVector> embed(List<EmbeddingInput> inputs, EmbeddingTask task);
}
```

Le descripteur porte : identifiant et révision du modèle, dimension, métrique, modalité, correspondance des tâches, normalisation, fenêtre et troncature, exécution locale ou distante, version du prétraitement et du découpage, licence.

### 7.2 Profils

```yaml
embeddingProfiles:
  nomic-local-v1:            # référence actuelle
    provider: llama-server-local
    model: nomic-embed-text   # révision GGUF à épingler
    dimensions: 768
    distance: Cosine
    license: Apache-2.0
    status: baseline

  qwen3-embed-0.6b-local:    # candidat prioritaire
    provider: llama-server-local   # pooling last, déjà pris en charge
    model: Qwen/Qwen3-Embedding-0.6B
    dimensions: 1024               # +33 % de mémoire vecteurs vs 768
    distance: Cosine
    license: Apache-2.0
    query_prefix: "Instruct: {task}\nQuery:{query}"   # documents sans préfixe
    status: evaluation

  jina-v5-text-small:        # API, périmètre autorisé seulement
    provider: jina-api
    model: jina-embeddings-v5-text-small
    dimensions: 1024          # Matryoshka : réductible jusqu’à 32
    truncate: true            # sinon erreur au-delà de la fenêtre
    tasks: { RETRIEVAL_DOCUMENT: retrieval.passage, RETRIEVAL_QUERY: retrieval.query,
             CLUSTERING: clustering, CLASSIFICATION: classification }
    status: evaluation

  gemini-embedding-2:        # API, périmètre autorisé seulement
    provider: gemini-api | gemini-enterprise-agent-platform
    model: gemini-embedding-2
    dimensions: 768 | 1536 | 3072   # valeurs recommandées par Google
    tasks:
      RETRIEVAL_DOCUMENT: "title: {title} | text: {content}"   # "title: none" sans titre
      RETRIEVAL_QUERY:    "task: search result | query: {content}"
      CLUSTERING:         "task: clustering | query: {content}"
      CLASSIFICATION:     "task: classification | query: {content}"
    status: evaluation
```

### 7.3 Compatibilité des espaces vectoriels

Jamais deux modèles dans le même vecteur nommé, même à dimension égale. Chaque profil candidat va dans **une collection séparée derrière un alias** (mécanisme existant), comparée puis basculée ou abandonnée.

### 7.4 Jina v5 (API)

- `text-small` : 1024 dimensions, 32 768 tokens ; `text-nano` : 768 dimensions, 8 192 tokens.
- Les modèles `omni` renvoient **le même vecteur texte** que le modèle `text` de même taille : on peut ajouter des images à une collection texte sans la ré-encoder.
- Tâche par défaut `text-matching` : **toujours** fixer `retrieval.passage` / `retrieval.query`.
- Erreur au-delà de la fenêtre sans `truncate: true`. PDF : un par requête, 8 Mo maximum ; images : 5 Mo.
- Aucun SDK officiel : appel REST via `RestClient`.
- Jina fait désormais partie d’Elastic : vérifier la licence et les conditions de v5 (la page Qdrant ne les précise pas).
- Jina indique qu’un modèle dense v5 suivi d’un reranker donne en général une meilleure précision pour le coût qu’un multivecteur.

### 7.5 Gemini Embedding 2 (API)

- 3072 dimensions, réductibles de 128 à 3072 (768, 1536 ou 3072 recommandés) ; 8 192 tokens, **troncature sans erreur** : contrôler le découpage en amont.
- Pas de `task_type` : la tâche s’écrit dans le texte ; pas de préfixe sur la partie texte d’une entrée multimodale.
- Une liste de chaînes est agrégée en **un seul vecteur** : un objet `Content` par document.
- PDF : un fichier par requête, 6 pages maximum, 258 tokens par page plus le texte ; Google recommande une page par PDF.
- **Gemini Enterprise Agent Platform** (ex-Vertex AI) : même SDK, **une entrée par requête**. La Batch API à moitié prix est documentée pour l’API Gemini ; son équivalent sur la plateforme entreprise reste à vérifier avant tout chiffrage.
- `gemini-embedding-001` et `gemini-embedding-2` ont des espaces incompatibles.

### 7.6 Exécution locale

1. Modèles denses (`nomic-embed-text`, `Qwen3-Embedding-0.6B`) : **`llama-server` en GGUF**, déjà en place.
2. Modèles ONNX (multivecteur, vision) : évaluer **ONNX Runtime en Java** (le reranker ONNX tourne déjà en Java), conformément au plan de migration « full Java », avant d’ajouter un service Python FastEmbed.
3. Tailles indicatives (FastEmbed) : `Qwen3-Embedding-0.6B` 2,38 Go (variante quantifiée `-Q` disponible), `mLateOn` 1,25 Go.

---

## 8. Reranking et classement par étapes

### 8.1 Ordre des étapes

1. filtres de périmètre (et de droits, après le chantier ACL) dans chaque recherche préalable ;
2. recherches dense et lexicale en parallèle ;
3. fusion RRF, RRF pondéré ou DBSF ;
4. rescoring des vecteurs quantifiés si nécessaire ;
5. rescoring multivecteur éventuel (§ 8.4) ;
6. Formula Queries calibrées ;
7. reranker cross-encoder sur **10 candidats**, s’il est conservé ;
8. construction du contexte et citations vérifiées.

### 8.2 Plafond de classement

Ajouter au banc le calcul du **plafond nDCG@10** : noter les candidats du pool comme s’ils étaient parfaitement ordonnés et comparer au nDCG@10 obtenu.
- Écart faible : un meilleur ordre n’apportera presque rien, il faut améliorer le rappel.
- Écart fort : un reranker ou des formules peuvent valoir l’effort.

### 8.3 Requalification du reranker actuel

1. Régler la fusion (§ 6.1) ; elle devient la référence à battre.
2. Mesurer le cross-encoder actuel sur **10 candidats** (au lieu de 20).
3. Valider sur des requêtes **tenues à l’écart** (tirages en deux moitiés).
4. Vérifier que les paires requête + passage tiennent dans la fenêtre du modèle (95e centile), sinon la troncature biaise la mesure.
5. Conserver, réduire ou retirer selon le gain, le Recall@K et la latence p95.

### 8.4 Rescoring multivecteur (`mLateOn`)

- Multilingue et code, 8 192 tokens, 128 dimensions **par token**, Apache-2.0.
- **Coût de stockage** : un passage de 512 tokens représente 512 × 128 valeurs, soit environ **256 Ko en float32, contre 3 Ko** pour un vecteur nomic (~×85). Le blog Qdrant recommande le rescoring « quand le stockage le permet ».
- À n’évaluer qu’après le § 8.3, sur un échantillon, avec TurboQuant sur le multivecteur et chiffrage de la mémoire et du disque.
- `jina-colbert-v2` est exclu (licence `cc-by-nc-4.0`).

---

## 9. Quantification et mémoire

### 9.1 Méthodes (Qdrant ≥ 1.20)

| Méthode | Compression | Remarques |
|---|---:|---|
| Scalar INT8 (déjà disponible) | ×4 | Option `SPECTRA_QDRANT_INT8` |
| TurboQuant `bits8` (≥ 1.20) | ×4 | Rappel égal ou meilleur que l’INT8 à compression égale ; **pas de gain mémoire** face à l’INT8 ; pas de rescoring par défaut |
| TurboQuant `bits4` (défaut, ≥ 1.18) | ×8 | Rappel et vitesse comparables à l’INT8 selon Qdrant ; pas de rescoring par défaut |
| TurboQuant `bits2` / `bits1_5` / `bits1` | ×16 / ~×21 / ×32 | Rescoring activé par défaut |
| Binaire | jusqu’à ×32 | Plus rapide que TurboQuant, rappel moindre |
| Product Quantization | jusqu’à ×64 | Si la mémoire prime sur la précision et la vitesse |

TurboQuant est asymétrique (requêtes en pleine précision) et accéléré en SIMD pour Cosine, Dot et Euclidienne ; Manhattan (L1) est nettement plus lent.

### 9.2 Stratégie

1. Mesurer la mémoire réelle (vecteurs, HNSW, payload, cache) et le rappel sans quantification.
2. Mesurer l’INT8 existant.
3. Après la montée de version : **TurboQuant `bits4`** face à l’INT8 ; `bits8` seulement comme référence de qualité.
4. Placer les vecteurs avec le paramètre **`memory`** (≥ 1.19) : quantifiés en RAM (`pinned`), originaux sur disque ; mesurer les lectures disque du rescoring sur la latence p99.
5. N’activer le rescoring et le suréchantillonnage (point de départ ×3) que pour les niveaux plus agressifs ou si `bits4` perd trop de rappel.
6. Jamais en même temps qu’une migration d’embedding.

---

## 10. Multimodalité

### 10.1 Cas d’usage

Compléter Docling là où l’OCR échoue : schémas, plans, graphiques, tableaux en image, pages scannées dégradées.

### 10.2 Options

| Option | Statut | Raison |
|---|---|---|
| `Qdrant/colmodernvbert` (MIT) | **Écarté pour le français** | Anglais uniquement selon FastEmbed |
| `Qdrant/colpali-v1.3-fp16` | **Écarté** | Anglais, licence `gemma`, requête tronquée à 50 tokens |
| `nomic-ai/nomic-embed-vision-v1.5` (Apache-2.0) | À évaluer | Couverture linguistique à vérifier sur la fiche du modèle |
| Jina v5 omni (API) | À évaluer sur périmètre autorisé | Même vecteur texte que `text` : ajout d’images sans ré-encodage |
| Gemini Embedding 2 (API) | À évaluer sur périmètre autorisé | Espace commun texte, image, PDF |

### 10.3 Règles du POC

- **Une page = un point** (découpage du PDF ou rendu en image), cohérent avec les limites Gemini (1 page recommandée) et Jina (1 PDF de 8 Mo maximum).
- Provenance par point : document, version, numéro de page, méthode d’extraction, modèle, date.
- Par défaut, aucun document ne sort vers une API : classification, liste blanche, validation contractuelle et RGPD, désactivation par catégorie. Les hôtes ajoutés doivent être déclarés dans `deploy/airgap/egress-allowlist.txt`.

---

## 11. Analyse multi-dossiers et rationalisation

Le module Désherber couvre déjà l’essentiel :

| Question | Mécanisme existant |
|---|---|
| Fichiers identiques | SHA-256 (QuickXorHash pour SharePoint) |
| Même contenu Office, métadonnées différentes | Empreinte de contenu Office |
| Textes quasi identiques | MinHash LSH, détection des valeurs différentes |
| Versions liées | Familles de versions (nom, dates, références, similarité), validation humaine |
| Sémantiquement proches | **À ajouter** : embeddings avec tâche `CLUSTERING`, en signal de revue seulement |

Une forte similarité vectorielle ne prouve jamais un doublon ni une substituabilité ; les scores servent uniquement à ordonner une revue humaine.

---

## 12. Payload Qdrant cible

Champs **existants** : `sha256`, `sourceFile`, `chunkIndex`, `zipEntry`, métadonnées d’ingestion et de catégories.
Champs **à ajouter** (après § 5.2) :

```json
{
  "document_version_id": "…",
  "is_current_version": true,
  "approval_status": "APPROVED",
  "source_authority": "OFFICIAL",
  "valid_from": "2025-01-01",
  "valid_to": null,
  "document_type": "CONTRACT",
  "embedding_profile_id": "nomic-local-v1",
  "chunking_version": "…",
  "page_number": 4
}
```

Champs **reportés au chantier ACL** : `tenant_id`, `acl_principals`.
Créer un index de payload pour chaque champ filtré ou lu par une formule.

---

## 13. API

| Besoin | Proposition | Existant |
|---|---|---|
| Profils d’embedding | `GET /api/v1/embedding-profiles` | Contrat exposé par `GET /api/config/embedding-consistency` |
| Évaluations | `POST /api/v1/search-evaluations` avec plafond de classement | `/api/ablation`, `/api/quality-benchmark`, scripts du banc |
| Recherche | `POST /api/v1/search` | `/api/query`, endpoint de retrieval seul |
| Campagnes multi-dossiers | — | `/api/ged/cleaning/scans` (Désherber) |

Privilégier l’extension des endpoints existants plutôt qu’une nouvelle famille `/api/v1`.

---

## 14. Migration et coexistence

1. Geler et documenter le profil de référence `nomic-local-v1` (révision GGUF épinglée).
2. Mesurer la référence et le plafond de classement.
3. Créer chaque profil candidat dans une collection séparée derrière un alias.
4. Ré-encoder un échantillon représentatif, comparer.
5. Si la bascule est validée : ré-indexation complète en collection séparée, bascule de l’alias, retour arrière testé, suppression de l’ancienne collection après vérification.
6. Propager les événements GED vers Qdrant avec un numéro de séquence pour empêcher le retour d’un état obsolète.

---

## 15. Benchmark et critères d’acceptation

### 15.1 Métriques

- **Qualité** : Recall@20/50/100, Precision@5/10, MRR@10, nDCG@10, **plafond nDCG@10**, taux de correspondance exacte (références, identifiants), fidélité des citations.
- **Robustesse** : gain confirmé sur requêtes tenues à l’écart (tirages en deux moitiés).
- **Opérationnel** : latence p50/p95/p99, RAM et disque Qdrant, CPU/GPU, temps de ré-indexation, coût pour 1 000 pages ou requêtes (API).
- **Droits** : nombre de violations d’ACL = 0, **mesurable seulement après le chantier ACL**.

### 15.2 Matrice d’expérimentation

| Expérience | Variante A | Variante B | Mesure principale | Prérequis |
|---|---|---|---|---|
| Fusion | Fusion applicative actuelle | Hybride natif RRF | nDCG@10, Recall@50, correspondance exacte | — |
| Fusion | RRF | DBSF | nDCG@10, stabilité | — |
| Fusion | RRF | RRF pondéré | nDCG@10 | Qdrant ≥ 1.17 |
| Reranker | Fusion réglée | + cross-encoder actuel, 10 candidats | Gain vs plafond, p95, tenue hors échantillon | — |
| Reranker | 20 candidats | 10 candidats | nDCG@10, p95 | — |
| Règles métier | Sans formule | Formula Queries calibrées | nDCG@10 sur requêtes « version en vigueur » | Champs GED |
| Embedding local | nomic | `Qwen3-Embedding-0.6B` | Recall@50, nDCG@10, latence, mémoire | — |
| Embedding API | nomic | Jina v5 small / nano | Recall@50, nDCG@10, coût | Périmètre autorisé |
| Embedding API | nomic | Gemini Embedding 2 | Qualité, coût, confidentialité | Périmètre autorisé |
| Rescoring | Fusion + formules | + `mLateOn` | Gain vs plafond, p95, **stockage** | Échantillon chiffré |
| Quantification | Float | INT8 (existant) | Recall@K, RAM, p95 | — |
| Quantification | INT8 | TurboQuant `bits4` | Recall@K, RAM, p95 | Qdrant ≥ 1.18 |
| Multimodal | OCR / texte seul | + modèle multilingue local ou API | Rappel sur PDF visuels et scans | Périmètre autorisé |

---

## 16. Observabilité, sécurité et licences

- **Traces par requête** : identifiant de corrélation, profils actifs, candidats par branche, latence par étape, versions de modèles ; jamais le contenu documentaire.
- **Sorties réseau** : toute API ajoutée est déclarée dans `deploy/airgap/egress-allowlist.txt` (contrôle CI `privacy_audit.py egress`) et désactivable ; le mode hors ligne doit rester fonctionnel.
- **Licences** : vérifiées par version exacte. Exclues : `jina-colbert-v2`, `jina-embeddings-v3` (`cc-by-nc-4.0`) ; à examiner : `colpali` et `embeddinggemma` (`gemma`), Jina v5 (non précisée par la page Qdrant).
- **Injection de prompt** : les passages restent des données non fiables.

---

## 17. Plan de réalisation

| Phase | Contenu | Prérequis | Effort relatif |
|---|---|---|---|
| **0 — Mesure** | Plafond nDCG@10 dans le banc ; comparaison fusion applicative / RRF natif / DBSF ; requalification du reranker (20 → 10, contre fusion réglée, hors échantillon) | — | Faible |
| **0 bis — Qdrant 1.20** | Montée 1.16.3 → 1.17 → 1.18 → 1.19 → 1.20.x par étapes ; `always_ram` → `memory` ; tests d’intégration | Sauvegarde `data/qdrant` | Moyen |
| **1 — Fusion** | Choix de la fusion par défaut (RRF, RRF pondéré, DBSF) ; activation éventuelle de l’hybride natif par défaut | Phase 0, 0 bis pour le RRF pondéré | Faible |
| **2 — Règles métier** | Champs GED (version, approbation, validité, autorité), payload, index, Formula Queries calibrées | Décisions fonctionnelles GED | Moyen à fort |
| **3 — Embedding local** | Contrat `EmbeddingProvider` avec tâches GED ; `Qwen3-Embedding-0.6B` via `llama-server` en collection séparée | Phase 0 | Moyen |
| **4 — Quantification** | TurboQuant `bits4` vs INT8, placement `memory` | Phase 0 bis ; pas en même temps que la phase 3 | Faible à moyen |
| **5 — Rescoring et API** | `mLateOn` sur échantillon chiffré ; Jina v5 / Gemini sur périmètre autorisé | Phases 1 à 3 | Moyen |
| **6 — Multimodal** | POC une page = un point, modèle multilingue ou API | Classification documentaire | Moyen |
| **Séparé — Identité et ACL** | Comptes, groupes, droits par document, import des droits des sources, filtres obligatoires | Décision d’architecture | Fort |

---

## 18. Références

Les pages ont été lues le 17 décembre 2026 dans leur source officielle, le dépôt `qdrant/landing_page` (commit `806602e`), complétée par le catalogue `fastembed_models.json` (FastEmbed 0.9.1), le code source de FastEmbed (commit `f4cf05e`) et les étiquettes de version du dépôt `qdrant/qdrant`.

1. **Qdrant — Gemini** (`https://qdrant.tech/documentation/embeddings/gemini/`) : `gemini-embedding-2` (3072 dimensions, 128 à 3072, 8 192 tokens, troncature sans erreur), préfixes de tâche, pas de préfixe en multimodal, agrégation des listes, PDF 6 pages (1 recommandée), Batch API à moitié prix, Gemini Enterprise Agent Platform (ex-Vertex AI, une entrée par requête).
2. **Qdrant — Quantization** (`https://qdrant.tech/documentation/manage-data/quantization/`) : TurboQuant (1.18, `bits4` par défaut, `bits8` en 1.20), rescoring par défaut selon les bits, SIMD Cosine/Dot/L2 et lenteur L1, paramètre `memory` (1.19), suréchantillonnage ×3 comme point de départ.
3. **Qdrant — Rethink Reranking** (`https://qdrant.tech/blog/rethink-reranking/`, 30 novembre 2026, Meina Ghafouri) : étapes dans la requête, filtres à chaque étape, RRF ou DBSF, rescoring par vecteur nommé ou multivecteur, formules calibrées sur le score fusionné, 10 candidats pour un reranker, mesure de l’écart à un ordre parfait.
4. **Qdrant — FastEmbed** (`https://qdrant.tech/documentation/embeddings/fastembed/`) : catalogue 0.9.1 (modèles, dimensions, licences) ; langues et tailles d’après le code de FastEmbed.
5. **Qdrant — Jina AI** (`https://qdrant.tech/documentation/embeddings/jina-embeddings/`) : Jina v5 text et omni, tâches, `truncate`, limites PDF et image, Matryoshka jusqu’à 32 dimensions, intégration à Elastic.
6. **Qdrant — pages connexes** : *When a Reranker Is Worth It* (10 candidats, validation hors échantillon), *Hybrid Queries* (RRF `k` en 1.16, RRF pondéré en 1.17, DBSF en 1.11), *Search Relevance* (Score Boosting en 1.14), *Upgrades* (une version mineure à la fois).
