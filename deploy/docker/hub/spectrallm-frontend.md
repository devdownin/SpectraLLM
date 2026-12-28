<!-- short: Argos RAG (formerly SpectraLLM) web interface — React UI for the local RAG stack -->
<!--
  Page de présentation Docker Hub de compagnonsdudev/spectrallm-frontend.
  Poussée par .github/workflows/docker-publish.yml (job « describe »).
  Éditez CE fichier, jamais la description dans l'interface Docker Hub.

  Volontairement plus courte que celle de l'image principale : c'est un composant, pas
  un produit. Elle dit ce qu'il est, ce qu'il exige, et renvoie à la page qui présente
  le projet — plutôt que d'en dupliquer le contenu, qui divergerait.
-->

<img src="https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/brand/rag.svg" alt="Argos RAG" width="96">

### The web interface of Argos RAG (formerly SpectraLLM) — React 19, served by Nginx.

[GitHub](https://github.com/devdownin/SpectraLLM) · [Argos suite](https://devdownin.github.io/Argos/) · [**compagnonsdudev/spectrallm** (the backend, and the project's main page)](https://hub.docker.com/r/compagnonsdudev/spectrallm) · AGPL-3.0

![Argos RAG Playground](https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/playground.png)

---

## What this image is

The guided FR/EN interface for the whole journey — ingestion, playground with cited sources, fine-tuning, evaluation, and the optional read-only Cleanup page for duplicates and old versions. Static assets built with Vite and served by Nginx on **port 80**, which also reverse-proxies `/api` to the backend.

**This image does not run alone.** It needs `compagnonsdudev/spectrallm` (the backend), a vector store (Qdrant on the current source branch) and two llama.cpp servers. Everything is wired by the project's Compose file:

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
git switch --detach "$(git tag --list 'v[0-9]*' --sort=-version:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1)"
./scripts/setup.sh --download-embed --download-chat

docker compose --project-directory . \
  -f deploy/docker/docker-compose.yml -f deploy/docker/docker-compose.hub.yml pull

docker compose --project-directory . \
  -f deploy/docker/docker-compose.yml -f deploy/docker/docker-compose.hub.yml \
  up -d --wait --no-build
```

Then open **http://localhost**. The full walkthrough lives on the [backend image's page](https://hub.docker.com/r/compagnonsdudev/spectrallm).

---

Use the Compose files from the same Git release tag as the Docker images. The vector service
and its storage layout depend on that release. Qdrant uses `data/qdrant` on a fresh instance.

## Tags

| Tag | Meaning |
|---|---|
| `latest` | The most recent release. |
| `0.22` | The 0.22 series. |
| `0.22.0` | An exact version. **Pin this in production.** |

**Architectures:** `linux/amd64` and `linux/arm64`.

Keep this image and `compagnonsdudev/spectrallm` on the **same tag**: they are built from the same commit by the same workflow, and are only ever tested together.

---

## Documentation

- [Architecture (FR)](https://github.com/devdownin/SpectraLLM/blob/main/docs/ARCHITECTURE.md)
- [User Manual](https://github.com/devdownin/SpectraLLM/blob/main/docs/user/user-manual.en.md) · [FR](https://github.com/devdownin/SpectraLLM/blob/main/docs/user/user-manual.fr.md)

Part of the [Argos suite](https://devdownin.github.io/Argos/) (`AS-RAG`) and published under `compagnonsdudev` alongside [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) and [Argos Supervisor](https://github.com/devdownin/Kex-anHarness): see the [backend image's page](https://hub.docker.com/r/compagnonsdudev/spectrallm).

**License:** GNU AGPL-3.0 — [full text](https://github.com/devdownin/SpectraLLM/blob/main/LICENSE).

