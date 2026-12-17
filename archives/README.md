# Archives

Documents et outils retirés du dépôt actif lors du ménage de décembre 2026. Ils sont conservés
**tels quels**, à leur chemin d'origine (`archives/<chemin d'origine>`), et ne sont **plus tenus à
jour** : leurs liens internes, leurs chiffres et leurs descriptions peuvent être périmés.

La documentation à jour se limite à :

- [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md) : architecture et fonctionnement ;
- [docs/EVOLUTIONS.md](../docs/EVOLUTIONS.md) : évolutions prévues ;
- [CHANGELOG.md](../CHANGELOG.md) : historique des versions ;
- les guides utilisateur de `docs/user/` et les README.

## Contenu

| Chemin | Contenu |
|---|---|
| `docs/process/` | Audits (RAG, sécurité, fine-tuning, frontend, déploiement, migration Java…), plans de test, checklists |
| `docs/tech/` | Ancienne documentation technique, diagrammes C4, pipeline RAG, llama.cpp, Docker Hub, propositions (Qdrant, Kafka), rapports de bancs |
| `docs/design/` | Note de refonte UX |
| `docs/user/` | Documentation pédagogique FR/EN et notes d'interface |
| `docs/architecture.en.md`, `configuration.en.md`, `getting-started.en.md`, `README.md` | Anciennes références, remplacées par `docs/ARCHITECTURE.md` et `.env.example` |
| `ROADMAP.fr.md` | Ancienne feuille de route, remplacée par `docs/EVOLUTIONS.md` |
| `scripts/` | Outillage de banc : EnterpriseRAG-Bench, FRAMES, campagne d'optimisation, audit du fine-tuning, comparaison du pilote Qdrant, contrôle de confidentialité à l'exécution |
| `scripts/tests/` | Tests pytest de cet outillage |
| `deploy/bench/` | Profils de configuration des bancs |
| `.archify/`, `github/`, `payload.json` | Artefacts ponctuels sans usage |

Pour réutiliser un outil archivé, le remettre à son chemin d'origine avec `git mv` : les scripts
de banc attendent d'être lancés depuis `scripts/`.
