<!-- short: Argos RAG (formerly SpectraLLM) — private local RAG, fine-tuning and MCP server. -->
<!--
  Page de présentation Docker Hub de compagnonsdudev/spectrallm.
  Poussée par .github/workflows/docker-publish.yml (job « describe »).
  Éditez CE fichier, jamais la description dans l'interface Docker Hub : la prochaine
  publication l'écraserait, et l'écart ne se verrait qu'après coup.

  Les liens et images sont ABSOLUS : Docker Hub ne résout aucun chemin relatif.
-->

<img src="https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/brand/rag.svg" alt="Argos RAG" width="96">

# Argos RAG

### Turn your documents into a private, fine-tuned AI — in one application.

**100% local · No cloud · No API keys · No subscriptions**

> **Argos RAG is the new name of SpectraLLM.** It is part of the [Argos suite](https://devdownin.github.io/Argos/) (`AS-RAG`). The `devdownin/SpectraLLM` repository, `compagnonsdudev/spectrallm` images and `SPECTRA_*` settings keep their technical identifiers.

[GitHub](https://github.com/devdownin/SpectraLLM) · [Website](https://devdownin.github.io/SpectraLLM/) · [Argos suite](https://devdownin.github.io/Argos/) · [Documentation](https://github.com/devdownin/SpectraLLM/blob/main/docs/ARCHITECTURE.md) · [Français](https://github.com/devdownin/SpectraLLM/blob/main/README.fr.md) · AGPL-3.0

![Argos RAG Playground](https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/playground.png)

Your organization's knowledge lives in PDFs, Word docs, wikis and exports. Generic LLMs know none of it — and shipping internal documents to a cloud API is often a non-starter.

> **Argos RAG reads your documents, answers questions from them, then fine-tunes a local model that permanently knows your domain — exported as a single file you can run anywhere, even air-gapped.**

---

## What this image is

`compagnonsdudev/spectrallm` is the **backend** of **Argos RAG**: Java 25 / Spring Boot — the REST API, the ingestion pipeline, the document store, the hybrid RAG engine, the read-only MCP server and the fine-tuning orchestration. It listens on **8080**.

It is one of **two** images published for this project:

| Image | Role | Port |
|---|---|---|
| **`compagnonsdudev/spectrallm`** | Backend — API, RAG pipeline, document store, MCP server, fine-tuning | 8080 |
| **`compagnonsdudev/spectrallm-frontend`** | Web interface — React served by Nginx | 80 |

Neither runs alone. A working Argos RAG stack is five containers: these two, a vector store (**Qdrant** on the current source branch), and **two llama.cpp servers** — one for chat, one for embeddings. The Compose file below wires all five together.

---

## Quick start — nothing is built on your machine

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
git switch --detach "$(git tag --list 'v[0-9]*' --sort=-version:refname | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1)"

# GGUF weights (~4.8 GB for the defaults: 4.7 GB chat + 81 MB embedding) — data, not image layers
./scripts/setup.sh --download-embed --download-chat

# Pull the published images and start the stack
docker compose --project-directory . \
  -f deploy/docker/docker-compose.yml -f deploy/docker/docker-compose.hub.yml pull

docker compose --project-directory . \
  -f deploy/docker/docker-compose.yml -f deploy/docker/docker-compose.hub.yml \
  up -d --wait --no-build
```

Then open **http://localhost**, drop a PDF on the Ingestion page, and start asking questions.

`--wait` blocks until every service reports healthy through its own healthcheck, and exits non-zero if one never does. `--no-build` is the guardrail: if an image reference were wrong, Compose would otherwise rebuild it silently and the whole point of pulling would be lost.

**Why a `git clone` and not a Compose file to paste here.** The two llama.cpp servers mount supervisor entrypoints from `scripts/`, and the GGUF weights live in `data/models` — several gigabytes you have to download anyway. The clone carries those; the images carry the code. Nothing is compiled locally: no Maven build, no Vite build. That is exactly what these images are for.

Prefer the guided path? `./scripts/start.sh --first-run --hub` does the download, pulls these images, starts the stack and opens the browser — without `--hub` it *builds* the images instead.

---

Use the Compose files from the same Git release tag as the Docker images. The vector service
and its storage layout depend on that release. Qdrant uses `data/qdrant` on a fresh instance.

## Tags

| Tag | Meaning |
|---|---|
| `latest` | The most recent release. |
| `0.22` | The 0.22 series — patches, without the surprises of a version bump. |
| `0.22.0` | An exact version. **Pin this in production.** |

Release candidates (`1.0.0-rc1`) are published as-is and never carry `latest`.

**Architectures:** `linux/amd64` and `linux/arm64` — Apple Silicon included.

Both images are built and pushed by [a single GitHub Actions workflow](https://github.com/devdownin/SpectraLLM/blob/main/.github/workflows/docker-publish.yml) on each version tag, with provenance and SBOM attestations attached:

```bash
docker buildx imagetools inspect compagnonsdudev/spectrallm:latest
```

---

## Requirements

- **Docker Engine 25+** with Compose v2 (the healthchecks use `start_interval`, which older engines reject).
- **16 GB RAM** for the default 7B chat model. Smaller models work on less.
- **GPU optional** — NVIDIA, AMD/ROCm and Vulkan are auto-detected by `scripts/start.sh`; a Compose overlay handles the offload.

---

## Configuration

Everything has a working default. The variables worth knowing:

| Variable | Default | What it does |
|---|---|---|
| `SPECTRA_IMAGE_TAG` | pinned in the overlay | Version of the two images pulled. The overlay pins the latest release; set it to any published tag, or to `latest` to always follow. |
| `SPECTRA_IMAGE_NAMESPACE` | `compagnonsdudev` | Where the images come from — change it for a private mirror. |
| `SPECTRA_API_KEY` | *(empty)* | Set it and `/api/**` requires the `X-API-Key` header. Empty means **no authentication**. |
| `SPECTRA_BIND_ADDR` | `127.0.0.1` | Interface the ports are published on. `0.0.0.0` exposes the stack to your network — set an API key first, and put TLS in front. |
| `LLM_CHAT_MODEL_FILE` | `Qwen2.5-7B-Instruct-Q4_K_M.gguf` | The chat GGUF served from `data/models/`. |
| `SPECTRA_MCP_ENABLED` | `false` | Serves a read-only MCP server on `/mcp` (port 8080, streamable HTTP): `spectra_search`, `spectra_ask`, `spectra_list_documents`, `spectra_preview_document`, `spectra_read_document`, `spectra_status`. Requires `SPECTRA_API_KEY`. Send it as `X-API-Key` unless scoped MCP keys are configured. |
| `SPECTRA_MCP_CALLERS_JSON` | *(empty)* | Optional per-caller MCP keys and collection grants. When configured, send the caller key in `X-API-Key`. The separate instance key protects REST. |
| `SPECTRA_CLEANING_ENABLED` | `false` | Turns on the read-only Cleanup module (`/cleanup`) for the folders allowed in `SPECTRA_SOURCES_LOCAL_ROOTS` and configured SharePoint Online sites. |
| `JAVA_OPTS` | `-Xms256m -Xmx1024m -XX:+UseZGC` | JVM heap for this container. |

Full list: [`.env.example`](https://github.com/devdownin/SpectraLLM/blob/main/.env.example).

**MCP evidence.** On image versions that include document reading, pass a search result’s `documentId` to `spectra_read_document`. Start near a cited passage with `aroundChunk` or continue with the returned `nextCursor`. `spectra_ask` includes its citation report when available.

**Volume.** This image reads and writes `/app/data` — the document store, the H2 database, the GGUF models, the fine-tuning jobs and the logs. In the stack it is bind-mounted to `./data`, alongside the vector index: one directory, one backup, one reset. The container runs as the non-root user `spectra`, so that directory must be writable by others.

**Ports.** By default every port is published on the loopback only. The web UI (80) and the API (8080) are the two you need; 8000/8091/8092 are there for diagnostics. `SPECTRA_UI_PORT`, `SPECTRA_API_PORT`, `SPECTRA_LLM_CHAT_PORT` and `SPECTRA_LLM_EMBED_PORT` move them — `SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089` runs Spectra beside Kafka SQL Explorer and Kex-anHarness.

---

## What you get

- **📥 Ingest** — PDF, DOCX, HTML, Markdown, CSV, JSON, XML, Avro, TXT, ZIP, URLs, even live Kafka streams. Layout-aware parsing keeps tables and headings intact.
- **🔍 Ask** — Hybrid search (keyword + vector) with in-JVM ONNX reranking and **cited sources**. Three adaptive routing strategies (`DIRECT`, `STANDARD`, `AGENTIC`) plus composable pipeline modules — with a live view of how each answer was built.
- **🎓 Fine-tune** — Spectra builds a training dataset from your own corpus, then bakes the knowledge into the model's weights (QLoRA/DPO, CPU or GPU). Approved answers feed a continuous-learning loop.
- **📦 Deploy** — Out comes a single GGUF file, runnable anywhere (llama.cpp, Ollama, LM Studio…), with built-in evaluation and A/B comparison to prove the gain.
- **🧹 Clean up** *(optional, off by default)* — A read-only analysis of server folders and **SharePoint Online** libraries finds exact copies, near-copies and old versions, honours M365 retention labels and synced OneDrive folders, and exports a reviewable plan (CSV, XLSX, `archive.xlsx`). It never deletes or moves a file. [Cleanup guide](https://github.com/devdownin/SpectraLLM/blob/main/docs/user/cleaning.en.md).

| | |
|:---:|:---:|
| ![Algorithm Trace](https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/playground-trace.png) | ![RAG A/B Comparison](https://raw.githubusercontent.com/devdownin/SpectraLLM/main/docs/assets/rag-ab-comparison.png) |
| **Trace** every retrieval and grading stage in real time | **Compare** pipeline optimizations side by side |

---

## Optional services

Three more services sit behind Compose profiles and are **not** part of this pull — they are built locally on demand, because each weighs several gigabytes and only matters if you turn it on:

```bash
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  --profile trainer up -d trainer      # in-container fine-tuning (torch)
```

`layout-parser` (layout-aware PDF parsing), `reranker` (cross-encoder reranking — the JVM ONNX engine is the default and needs no container) and `kafka` (streaming ingestion) work the same way.

---

## Documentation

| Guide | Inside |
|---|---|
| [Architecture (FR)](https://github.com/devdownin/SpectraLLM/blob/main/docs/ARCHITECTURE.md) | Every service in depth, including how these images are published and pulled |
| [`.env.example`](https://github.com/devdownin/SpectraLLM/blob/main/.env.example) | Every setting, with its default |
| [User Manual](https://github.com/devdownin/SpectraLLM/blob/main/docs/user/user-manual.en.md) | Complete walkthrough of the web interface |
| [Cleanup module](https://github.com/devdownin/SpectraLLM/blob/main/docs/user/cleaning.en.md) | Read-only duplicate, near-copy and old-version analysis, SharePoint Online included |

## The Argos suite

**Argos RAG** (`AS-RAG`) is one of the five applications of the [Argos suite](https://devdownin.github.io/Argos/) ([project overview](https://github.com/devdownin/Argos/blob/main/argos.md)): [Argos Portal](https://github.com/devdownin/Argos) (`AS-PTL`), [Argos Architect](https://github.com/devdownin/myarchitect) (`AS-ARC`), [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) (`AS-EXP`), [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) (`AS-SUP`), and **Argos RAG** (`AS-RAG`).

<!-- ecosystem:start -->
## 🧩 Ecosystem

Three open-source projects, published under the same Docker Hub namespace, each usable on its own and wired to the others through MCP:

| Project | What it does | Image | License |
|---|---|---|---|
| [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) | Explore Kafka, query it in Flink SQL, audit it with AI — and serve it to agents as a read-only MCP server | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **Argos RAG** *(this project)* | Turn your documents into a private, fine-tuned AI — local RAG, fine-tuning, and an MCP server over the corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) | A governed AI agent that works through MCP tools — supervision, human approvals, audit trail | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

How they fit: Argos Supervisor reads Kafka through Argos Explorer's MCP server and searches documents through Argos RAG's; Argos Explorer can use Argos RAG as its private LLM provider.

**All three together**, from published images — nothing is built:

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Ports, one plan for the three: **8080** Argos Explorer · **8081** Argos Supervisor · **8088** / **8089** Argos RAG UI / API · **9092** Kafka. Argos RAG's own stack keeps 80 / 8080 when it runs alone; `SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089` puts it beside the other two.
<!-- ecosystem:end -->

---

## License

**GNU AGPL-3.0** — use, modify and self-host freely, in production, on premises or air-gapped. AGPL is a strong copyleft: if you run a modified version as a network service, you must make the corresponding source available to its users. [Full text](https://github.com/devdownin/SpectraLLM/blob/main/LICENSE).

*From raw documents to domain expertise — all on your hardware.*

