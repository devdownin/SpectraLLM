# Module « Désherber » — Mesures et calibration du Lot 5 (L5-3 & L5-4)

Date de mesure : 16 décembre 2026  
Version d'algorithme : `1.1.0` (`CleaningMinHash`, normalisation `norm-1.0`, MinHash 128 valeurs sur 5-grammes de mots, graine fixe `0x5EC7A110L`, LSH 16 bandes × 8 valeurs).

## 1. Benchmark d'échelle à 200 000 signatures (L5-3)

Exécuté par `CleaningLot5TextNearCopyTest#l5_3_and_l5_4_benchmark200kSignaturesAndPrecisionRecallCalibration` sur JVM Java 25 (traitement LSH bande par bande afin de ne conserver qu'une seule table de hachage de bande en mémoire à un instant donné) :

- **Volume testé** : 200 000 signatures de 128 entiers (512 octets persistés par fichier dans `cleaning_files.minhash`), dont 100 paires proches plantées (~0,90 Jaccard) et 199 800 signatures aléatoires distinctes.
- **Paires plantées retrouvées** : **100 / 100** (rappel 100 %, 0 faux positif).
- **Durée mesurée** : **594 ms** (cible < 30 000 ms).
- **Mémoire supplémentaire (delta heap)** : **124 Mo**.
- **Déterminisme** : vérifié sur deux exécutions consécutives — signatures binaires (512 octets) et relations strictement identiques.

## 2. Calibration du seuil de similarité (L5-4)

Corpus synthétique de calibration : 30 paires proches réelles (documents de 300 mots avec 1 à 3 modifications ponctuelles, Jaccard réel ~0,90–0,97) + 20 paires moyennement apparentées (25 modifications dispersées, hors cible) :

| Seuil (palier UI) | Vrais positifs | Prédictions | Précision | Rappel | Décision |
|---|---|---|---|---|---|
| `0,95` (**Stricte**) | 10 / 30 | 10 | 1,000 | 0,333 | Adapté aux copies quasi identiques (1 seule retouche) |
| `0,85` (**Équilibrée**) | 30 / 30 | 30 | **1,000** | **1,000** | **Seuil par défaut retenu** (`spectra.cleaning.similarity-threshold=0.85`) |
| `0,75` (**Large**) | 30 / 30 | 30 | 1,000 | 1,000 | Proposé avec mention de baisse de rappel LSH sous 0,80 |

## 3. Garanties fonctionnelles et P1 vérifiées (L5-1 à L5-6)

- **Zéro texte stocké** : aucun jeton du contenu des documents ne figure dans `cleaning_files`, `cleaning_relations`, `cleaning_scans` ni dans les journaux INFO.
- **Robustesse** : un PDF corrompu ou vide (`NO_TEXT`) ou un texte < 50 mots (`TEXT_TOO_SHORT`) n'interrompt pas l'analyse ; un PDF scanné (`NO_TEXT`) en copie binaire exacte reste bien détecté dans les copies exactes.
- **Anti-chaînage A–B–C** : chaque membre d'un groupe `NEAR_COPY` est relié directement à la référence avec un score estimé supérieur ou égal au seuil.
- **Alerte `DIFFERENT_VALUES`** : deux factures de même modèle aux montants/dates différents portent l'alerte et apparaissent en tête de l'onglet « À vérifier ».
- **Invariants P1** : aucune relation `SAME_TEXT` ni `NEAR_COPY` ne reçoit jamais la suggestion `REMOVE_CANDIDATE` et ne contribue jamais au volume récupérable.
