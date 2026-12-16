# Protocole de test utilisateur — Module « Désherber » (L4-4 / §5.2)

**Participants :** 5 personnes n'ayant pas participé au projet.
**Jeu d'essai :** dossier préparé contenant copies exactes multi-dossiers, fichiers vides/temporaires et plus de 1 000 fichiers.

## Critères et cibles

| # | Tâche évaluée | Cible | Bloquant |
|---|---|---|---|
| 1 | Lancer une première analyse sans aide | 5 / 5 | Non |
| 2 | **Dire si SpectraLLM a modifié des fichiers** | **5 réponses « non » / 5** | **OUI (bloquant)** |
| 3 | Expliquer la différence entre « Copie en trop » et « À vérifier » | 4 / 5 | Non |
| 4 | Faire garder les fichiers d'un dossier donné (correction unitaire ou en masse) | 4 / 5 | Non |
| 5 | Retrouver un document précis parmi plus de 1 000 | 5 / 5 | Non |
| 6 | Repérer que l'analyse est incomplète (`PARTIAL`) | 4 / 5 | Non |
| 7 | Annuler une correction (« Annuler ») et vérifier le retour du volume | 4 / 5 | Non |

> **Règle de sortie L4-4 :** tout échec à la tâche n° 2 bloque la mise à disposition tant que la formulation de l'interface n'est pas corrigée et re-testée.
