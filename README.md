<div align="center">

<img src="docs/assets/logo.png" alt="Spectra LLM — turn any document into an expert AI" width="360">

### Turn your documents into a private, fine-tuned AI — in one application.

**100% local · No cloud · No API keys · No subscriptions**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](https://www.gnu.org/licenses/agpl-3.0)

[Website](https://devdownin.github.io/SpectraLLM/) · [Quick start](#-quick-start) · [Why Spectra](#-why-spectra) · [How it works](#-how-it-works) · [Documentation](#-documentation) · [Ecosystem](#-ecosystem) · [Français](./README.fr.md)

<img src="docs/assets/dashboard.png" alt="Spectra — the local document-to-model workspace" width="100%">

</div>

---

Your organization's knowledge lives in PDFs, Word docs, wikis and exports. Generic LLMs know none of it — and shipping internal documents to a cloud API is often a non-starter.

> **Spectra reads your documents, answers questions from them, then fine-tunes a local model that permanently knows your domain — exported as a single file you can run anywhere, even air-gapped.**

Most tools give you RAG *or* fine-tuning and leave the wiring to you. Spectra does the whole journey — automatically, on your own hardware:

<img src="docs/assets/spectraflux.png" alt="Spectra Workflow Architecture" width="100%">

One `docker compose up`. One web interface for the whole journey. Your data never leaves your machine.

## 🚀 Quick start

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
./scripts/start.sh --first-run --hub      # Windows: scripts\start.bat --first-run --hub
```

Spectra downloads the default models (**~4.8 GB** — a 4.7 GB chat model plus an 81 MB embedding model), starts the stack, and opens the web UI at **http://localhost**. Drop a PDF on the Ingestion page and start asking questions. An interrupted download resumes where it stopped: re-run the same command.

> **`--hub` pulls the published images** ([`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) and [`spectrallm-frontend`](https://hub.docker.com/r/compagnonsdudev/spectrallm-frontend), `amd64` + `arm64`) instead of building them: no Maven build, no Vite build on your machine — and no failure behind a network that filters Maven Central or the npm registry. Drop the flag to build from source, which is what you want when you're modifying the code.

> **Requirements:** Docker Engine 25+ (Compose v2) and 16 GB RAM. GPU optional — NVIDIA, AMD/ROCm and Vulkan supported, auto-detected. Prefer step-by-step control? → **[Getting Started](docs/getting-started.en.md)**

> **Fine-tuning:** add `--trainer` to make it available (`./scripts/start.sh --trainer`). The training engine ships as a dedicated image — several GB, torch included — that the default stack does not start. Without the flag, a submission is rejected with instructions.

## 🏆 Why Spectra

| | Spectra | LangChain | Haystack | Open WebUI |
|---|:--------:|:---------:|:---------:|:---------:|
| End-to-end platform | ✅ | ❌ | ❌ | ❌ |
| Advanced hybrid RAG | ✅ | ⚠️ | ✅ | ❌ |
| Agentic RAG | ✅ | ⚠️ | ⚠️ | ❌ |
| Synthetic dataset generation | ✅ | ❌ | ❌ | ❌ |
| QLoRA fine-tuning | ✅ | ❌ | ❌ | ❌ |
| DPO / continuous learning | ✅ | ❌ | ❌ | ❌ |
| Built-in model evaluation | ✅ | ❌ | ❌ | ❌ |
| One-file GGUF deployment | ✅ | ❌ | ❌ | ⚠️ |
| 100% local | ✅ | ✅ | ✅ | ✅ |

> ✅ Built-in &nbsp; ⚠️ Requires custom integration &nbsp; ❌ Not available

Building this yourself means stitching together an orchestration framework, a vector database, a chunker, an embedding server, a fine-tuning pipeline, an evaluation harness and a frontend — each with its own config and failure modes. Spectra ships all of it, integrated.

## ⚙️ How it works

Four stages, one continuous flow — all driven from a guided web interface (FR/EN):

- **📥 Ingest** — PDF, DOCX, HTML, Markdown, CSV, JSON, XML, Avro, TXT, ZIP, URLs, even live Kafka streams. Layout-aware parsing keeps tables and headings intact.
- **🔍 Ask** — Hybrid search (keyword + vector) with reranking and **cited sources**. Six retrieval strategies, picked adaptively per question — up to an agentic ReAct loop for multi-hop reasoning. **See exactly how each answer was built**: live pipeline steps, a server-measured timeline, per-module toggles, and one-click A/B comparison of any module.
- **🎓 Fine-tune** — Spectra builds a training dataset from your own corpus, then bakes the knowledge into the model's weights (QLoRA/DPO, CPU or GPU). Approved answers feed a continuous-learning loop.
- **📦 Deploy** — Out comes a single GGUF file, runnable anywhere (llama.cpp, Ollama, LM Studio…). Built-in evaluation, A/B comparison and ablation benchmarks prove the gain at every step.
- **🧹 Cleanup (« Désherber »)** — Optional, 100% read-only analysis (`/cleanup`) of local server folders and **SharePoint Online** libraries to surface exact copies, text near-copies (MinHash LSH), and old versions, with safe review workflows, atomic undo, and streaming `archive.xlsx` export. See the [Cleanup guide](docs/user/cleaning.en.md) ([FR](docs/user/cleaning.fr.md)).

| | |
|:---:|:---:|
| <img src="docs/assets/playground.png" alt="Chat over your documents with cited sources" width="100%"> | <img src="docs/assets/training.png" alt="Fine-tune a local model on your corpus" width="100%"> |
| **Ask** your documents — answers with cited sources | **Fine-tune** a local model that keeps the knowledge |

*Curious how the hybrid fusion, reranking and context compression actually work — and **why**? → **[RAG pipeline internals](docs/tech/rag-pipeline.en.md)** · **[Architecture](docs/architecture.en.md)***

Run a reproducible [Onyx EnterpriseRAG-Bench comparison](docs/tech/enterprise-rag-bench.fr.md#comparaison-reproductible-sur-120-questions) with fixed development and validation sets, paired retrieval metrics, and the official answer judge.

Synchronized local folders, S3/MinIO buckets and websites are managed from **Data → Connectors**, with schedules, connection tests and persistent document checkpoints. See the [connector guide (FR)](docs/user/data-sources.fr.md).

## 📚 Documentation

Browse everything from the **[documentation index](docs/README.md)**, or jump straight in:

| Guide | What's inside |
|---|---|
| **[Getting Started](docs/getting-started.en.md)** | Step-by-step install, model downloads, Docker profiles |
| **[Architecture & Services](docs/architecture.en.md)** | Every service in depth: RAG internals, ingestion, evaluation, tech stack |
| **[Configuration](docs/configuration.en.md)** | All environment variables, health endpoints, Prometheus metrics |
| **[User Manual](docs/user/user-manual.en.md)** ([FR](docs/user/user-manual.fr.md)) | Complete walkthrough of the web interface |
| **[Cleanup module (« Désherber »)](docs/user/cleaning.en.md)** ([FR](docs/user/cleaning.fr.md)) | Read-only duplicate, near-copy, old-version & SharePoint Online analysis |
| **[Technical Reference](docs/tech/technical-doc.fr.md)** | Implementation-level detail |
| **[How Spectra works](docs/user/documentation-pedagogique.en.md)** ([FR](docs/user/documentation-pedagogique.fr.md)) | The ideas in plain language: embeddings, BM25 + RRF, the RAG strategies, DPO/QLoRA |
| **[llama.cpp Guide](docs/tech/llama-cpp.fr.md)** | Inference engine details and tuning |
| **[Reliability](docs/process/reliability.fr.md)** · **[Security](SECURITY.md)** | Operational guarantees and security policy |

**Stack:** Java 25 / Spring Boot 4 · React 19 · llama.cpp · Qdrant · Python (fine-tuning, parsing, reranking) — detailed in [Architecture](docs/architecture.en.md#technology-stack).

Qdrant stores vectors in `data/qdrant`. For a fresh index and the benchmark procedure, see the [Qdrant guide](docs/tech/qdrant-pilot.fr.md).

## Document lifecycle, archiving & audit retention

- **Archiving (`ARCHIVED`):** Archived documents keep their metadata record and indexed chunks, but are **excluded from all RAG answers** (dense, BM25, hybrid, long-context, agentic), **new fine-tuning datasets**, and **benchmark drafts**. Reactivating a document (`ARCHIVED → INGESTED`) immediately makes it visible again without re-ingestion. Already-generated dataset pairs and already-trained models are not altered; regenerate datasets or retrain models if needed.
- **Audit trail after deletion:** Deleting a document keeps its `ged_audit_log` history and records a `DELETED` event (including file name by default, configurable via `SPECTRA_GED_AUDIT_KEEP_FILE_NAME=false` — note that file names may contain personal data). Deleted document audits are retained for **10 years** after the latest `DELETED` event (`SPECTRA_GED_AUDIT_RETENTION_YEARS`, `0` = unlimited) and purged in batches. Until user authentication is enabled, the recorded `actor` is indicative only.
- **Automatic retention policy (`RetentionPolicyService`):** Disabled by default (`0`). When enabled, it only purges SpectraLLM database records and search indexes — it **never touches original source files** and carries **no legal compliance value**. With `ARCHIVED` excluded from RAG, auto-archiving also removes aged documents from RAG answers.

## MCP access for agents

Enable `SPECTRA_MCP_ENABLED=true` and configure `SPECTRA_API_KEY` to expose the read-only Streamable HTTP endpoint at `/mcp`. Search returns document references that an agent can pass to `spectra_read_document` to read the cited revision and continue with a cursor. `spectra_ask` includes the citation report when available.

For shared instances, set `SPECTRA_MCP_CALLERS_JSON` to grant each caller its own key and allowed collections. See the [MCP configuration guide](docs/configuration.en.md#network-exposure--api-authentication).

<!-- ecosystem:start -->
## 🧩 Ecosystem

Three open-source projects, published under the same Docker Hub namespace, each usable on its own and wired to the others through MCP:

| Project | What it does | Image | License |
|---|---|---|---|
| [Kafka SQL Explorer](https://github.com/devdownin/Kafkaexplorer) | Explore Kafka, query it in Flink SQL, audit it with AI — and serve it to agents as a read-only MCP server | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **SpectraLLM** *(this project)* | Turn your documents into a private, fine-tuned AI — local RAG, fine-tuning, and an MCP server over the corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Kex-anHarness](https://github.com/devdownin/Kex-anHarness) | A governed AI agent that works through MCP tools — supervision, human approvals, audit trail | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

How they fit: Kex-anHarness reads Kafka through Kafka SQL Explorer's MCP server and searches documents through SpectraLLM's; Kafka SQL Explorer can use SpectraLLM as its private LLM provider.

**All three together**, from published images — nothing is built:

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Ports, one plan for the three: **8080** Kafka SQL Explorer · **8081** Kex-anHarness · **8088** / **8089** SpectraLLM UI / API · **9092** Kafka. SpectraLLM's own stack keeps 80 / 8080 when it runs alone; `SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089` puts it beside the other two.
<!-- ecosystem:end -->

## 🤝 Contributing

Issues and pull requests are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md). Curious where Spectra is heading? → **[Roadmap](ROADMAP.fr.md)**. If Spectra is useful to you, a ⭐ helps others find it.

## 📄 License

**GNU AGPL-3.0** — use, modify and self-host freely, in production, on premises or air-gapped. AGPL is a strong copyleft: if you run a modified version as a network service, you must make the corresponding source available to its users. Full text in [LICENSE](LICENSE).

---

<div align="center">

*From raw documents to domain expertise — all on your hardware.*

</div>
