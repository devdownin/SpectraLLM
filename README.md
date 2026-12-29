<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/brand/rag-dark.svg">
  <img src="docs/assets/brand/rag.svg" alt="Argos RAG" width="96">
</picture>

# Argos RAG

### Private, Cited Operational Knowledge

**Ask your own documents. Check the source of every answer. Keep everything on your machine.**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-6D4AFF.svg)](LICENSE)

[Website](https://devdownin.github.io/SpectraLLM/) · [What you can do](#what-you-can-do) · [Quick start](#quick-start) · [A guided tour](#a-guided-tour) · [For AI agents](#your-documents-for-your-ai-agents) · [Under the hood](#under-the-hood) · [Documentation](#documentation) · [Français](README.fr.md)

</div>

---

The answer exists. It is on page 47 of a contract, in a runbook nobody has opened since March, or in the third version of a Word file. A public AI has never seen it, and you are not allowed to send it there.

Argos RAG reads those documents on your own hardware and answers questions from them, with the passages it used. When you are ready to go further, it trains a local model on your vocabulary and hands it to you as a single file.

![Argos RAG Playground: a question, the answer, and the three documents it comes from](docs/assets/playground.png)

## What you can do

| You want to… | Argos RAG gives you |
|---|---|
| Find an answer in hundreds of files | Search by meaning and by exact words together, with the source passages listed under each answer |
| Bring in what you already have | PDF, Word, HTML, Markdown, CSV, JSON, XML, Avro, ZIP archives and web addresses |
| Keep it up to date | Synchronised local folders, S3 or MinIO buckets, websites and SharePoint Online |
| Understand a bad answer | The time and effect of each step, side-by-side comparisons, and advice drawn from your users' votes |
| Get a model that speaks your language | A training set built from your documents, then a fine-tuned model exported as one GGUF file |
| Sort out years of copies | An optional read-only analysis that finds duplicates and old versions, and never deletes a file |

## Quick start

You need Docker with Compose v2, 16 GB of RAM and about 5 GB of disk for the default models. A graphics card helps, but is not required.

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
git switch --detach v0.22.0             # the release the published images were built from
./scripts/start.sh --first-run --hub    # downloads the models and images, then opens the browser
```

Drop a PDF on the **Ingestion** page, then ask your first question in the **Playground**. On a processor alone, expect 20 to 60 seconds for an answer.

### Read-Only MCP Server, Governed OpenAI Gateway & ARGOS Integration
- **Read-Only MCP Server (`/mcp`):** opt-in (`SPECTRA_MCP_ENABLED=true`), fail-closed without `SPECTRA_API_KEY` (`503`), `Origin` allowlist protection against DNS rebinding (`SPECTRA_MCP_ALLOWED_ORIGINS`, `403`), per-caller keys & allowed collections (`SPECTRA_MCP_CALLERS_JSON`), per-caller rate limiting, call journal (`GET /api/mcp/calls`), and unbuffered Nginx air-gap proxying:
  - **6 Read-Only Tools:** `spectra_search(question, collection?, maxPassages?, componentId?, docType?)`, `spectra_ask(question, collection?, maxPassages?)`, `spectra_list_documents(collection?)`, `spectra_preview_document(sha256)`, `spectra_read_document(documentId, aroundChunk?, cursor?, maxChars?)`, and `spectra_status()` (all annotated `readOnlyHint=true, idempotentHint=true`).
  - **3 Resources & Templates:** `spectra://status`, `spectra://collections`, `spectra://collections/{collection}/documents` (caller-scoped).
  - **2 Guided Prompts:** `spectra_ground_answer(question, collection?)` and `spectra_argos_lookup(componentId, docType?)`.
- **Governed OpenAI-Compatible Gateway (`/v1`):** `GET /v1/models` and `POST /v1/chat/completions` (blocking + SSE streaming) authenticated via `X-API-Key`/`Bearer`, rate-limited, and metered in Prometheus — never exposing `llama-server` directly.
- **Native ARGOS Sync & Freshness:** safe scalar-only parser for `argos-rag-doc/v1` YAML frontmatter, opt-in Kafka listener on `argos.manifests.published` (`SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED`), and pure-SQL `GET /api/sources/argos-freshness` inventory.

Three features described below are newer than `v0.22.0` and exist only on `main`: SharePoint as a source of answers, the `/v1` gateway, and the history kept with each trained model. To try them, stay on `main` and leave out `--hub`: the images are then built on your machine.

## A guided tour

**See how an answer was built.** The trace shows each step as the server measured it: rewriting the question, searching, filtering, writing.

![Algorithm Trace: the duration of each step and the passages kept](docs/assets/playground-trace.png)

**Change one setting, compare the result.** Two configurations answer the same question side by side, and you vote for the better one.

![Two pipeline configurations answering the same question](docs/assets/rag-ab-comparison.png)

**Let the votes guide the settings.** The advisor links unhelpful answers to the step involved and suggests the setting to change.

![RAG Advisor: corpus analysis, votes by module and recommended settings](docs/assets/rag-advisor-feedback.png)

## Private by design

- **The models run beside the documents.** Questions, documents and answers go to no hosted service.
- **It can run with no way out.** An air-gapped mode puts the containers on a network without internet access, and [`scripts/privacy_audit.py`](scripts/privacy_audit.py) checks it.
- **Citations are checked.** Argos RAG compares what an answer cites with the passages it was given.
- **Sources are only read.** Connectors and the cleanup analysis never change your original files.

For the air-gapped mode, download the models first, then start with:

```bash
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.airgap.yml up -d
```

## A model of your own

Search finds the right passage. Fine-tuning goes further: the model learns your terms and your way of answering.

```mermaid
flowchart LR
    D["Your documents"] --> Q["Questions and answers<br/>generated locally"]
    V["Answers your<br/>users approved"] --> Q
    Q --> T["Fine-tuning<br/>QLoRA or DPO"]
    T --> G["One GGUF file<br/>with its history"]
    G --> P["Try it in the<br/>Playground"]
    P -.-> V
```

Start the training service with `./scripts/start.sh --trainer`. It works on a processor for a first try, and a graphics card makes it practical. The file runs in llama.cpp and compatible tools, and records which documents and settings produced it.

## Your documents, for your AI agents

Two doors, both under your control:

- **An MCP server, read-only and off by default.** Six tools let an assistant search, ask, list and read documents, with their citations. Each caller can have its own key, its own collections and its own rate limit. Turn it on with `SPECTRA_MCP_ENABLED=true` and an API key.
- **An OpenAI-compatible gateway on `/v1`.** Your internal tools use the local model through a rate-limited and measured address, without reaching the model server directly.

## Under the hood

```mermaid
flowchart LR
    SRC["Files, folders, S3,<br/>websites, SharePoint"] --> ING
    subgraph RAG["Argos RAG"]
        UI["React interface<br/>:80"] --- API["Spring Boot API<br/>:8080"]
        ING["Extraction, cleaning,<br/>splitting"] --> IDX["Qdrant vectors<br/>+ BM25 keywords"]
        IDX --> API
        API --- LLM["Two llama.cpp servers<br/>chat and embeddings"]
        API -. "optional" .-> TR["Training service"]
    end
    AG["AI agents"] -- "read-only MCP" --> API
    APP["Internal tools"] -- "/v1" --> API
```

| Layer | Technologies |
|---|---|
| **Backend** | Java 25, Spring Boot 4.1, Spring AI 2.0 (MCP), H2, Micrometer |
| **Search** | Qdrant 1.20, persisted BM25, reciprocal rank fusion, ONNX reranking inside the JVM |
| **Models** | llama.cpp, Qwen2.5-7B-Instruct and nomic-embed-text by default, Unsloth or PEFT for training |
| **Frontend** | React 19, TypeScript, Vite, Tailwind CSS, in English and French |

Hybrid search and reranking are on from the start. The heavier strategies (agentic search, corrective grading, compression, several queries) are optional: measure them on your corpus before keeping them.

**What it leaves to others.** Argos RAG does not train models from scratch, act on your systems or read live metrics. It runs as a single instance.

## Roadmap

| Status | Capability |
|---|---|
| **Implemented** | Everything described above, with the three features noted in the quick start waiting for a release |
| **In Progress** | Measuring search quality on a real corpus; trying the cleanup analysis on a real SharePoint site |
| **Planned** | User accounts, roles and per-document rights; Confluence, Google Drive and OneDrive connectors |
| **Under Consideration** | Several instances, team workspaces, search inside images and diagrams |

Today, one shared key protects the whole instance: there are no user accounts yet. Details in [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md) (French).

## Documentation

| I want to… | Read |
|---|---|
| Use the interface | [`docs/user/user-manual.en.md`](docs/user/user-manual.en.md) |
| Connect folders, S3, a website or SharePoint | [`docs/user/data-sources.en.md`](docs/user/data-sources.en.md) |
| Sort duplicates and old versions | [`docs/user/cleaning.en.md`](docs/user/cleaning.en.md) |
| Understand the design | [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) (French) |
| See every setting | [`.env.example`](.env.example) |
| Run it safely | [`SECURITY.md`](SECURITY.md) · [`CHANGELOG.md`](CHANGELOG.md) |

## Contributing

Start with [`CONTRIBUTING.md`](CONTRIBUTING.md) and the [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md), and run `./scripts/verify.sh` before opening a pull request. The English and French READMEs must keep the same headings: a test checks it.

## License and status

| Status | Milestone |
|---|---|
| **Implemented** | 100% local hybrid RAG (Qdrant `v1.20.3`, INT8/TurboQuant, BM25+RRF, native hybrid, in-JVM ONNX cross-encoder, exact-ID expansion, 3 adaptive routing strategies + composable pipeline modules, `CitationVerifier`, `RagQueryCache`), GED lifecycle, optional read-only Cleanup ("Désherber") for local + SharePoint Online |
| **Implemented** | Multi-format ingestion + PDF OCR + 4 synchronized connectors (Local, S3/MinIO, Web/Sitemap, SharePoint Online), streaming SFT/DPO & QLoRA/DPO fine-tuning to quantized GGUF (`Q4_K_M`/`Q5_K_M`/`Q8_0`) with model lineage, Playground Trace / A/B comparison / RAG Advisor / offline RAGAS CI gate |
| **Implemented** | Read-only MCP server (6 `spectra_*` tools, 3 resources/templates, 2 prompts, `Origin` check, per-caller keys/collections/rate limits, Nginx air-gap proxy), governed OpenAI `/v1` gateway, `argos-rag-doc/v1` frontmatter parser, Kafka `argos.manifests.published` sync, `GET /api/sources/argos-freshness` |
| **In Progress** | Real-corpus retrieval benchmark calibration (`retrieval_eval.py`), live CI RAGAS judge runs (`--mode live`), field validation of SharePoint Cleanup & quantization quality retention |
| **Planned** | Multi-user OIDC/JWT authentication, RBAC & per-document ACLs in RAG and MCP; Confluence, Google Drive & OneDrive connectors; versioned DB migrations (Flyway/Liquibase) |
| **Under Consideration** | Multi-instance horizontal scaling (PostgreSQL replacing H2, distributed lexical index), team workspaces, knowledge-graph multi-hop RAG, multimodal image/diagram indexing, OpenTelemetry distributed tracing |

---

Argos RAG works on its own. Within the [ARGOS suite](https://github.com/devdownin/Argos), it is the document memory: Argos Supervisor searches it during an investigation.

<details>
<summary><strong>Run it with Argos Explorer and Argos Supervisor</strong></summary>

<!-- ecosystem:start -->
### Quick-Launch Docker Hub Stack

Three `compagnonsdudev` MCP images wired together (part of the 6-app [ARGOS suite](https://github.com/devdownin/Argos)):

| Project | What it does | Image | License |
|---|---|---|---|
| [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) | Explore Kafka, query it in Flink SQL, audit it with AI — and serve it to agents as a read-only MCP server | [`compagnonsdudev/kafkaexplorer`](https://hub.docker.com/r/compagnonsdudev/kafkaexplorer) | AGPL-3.0-or-later |
| **Argos RAG** *(this project)* | Turn your documents into a private, fine-tuned AI — local RAG, fine-tuning, and an MCP server over the corpus | [`compagnonsdudev/spectrallm`](https://hub.docker.com/r/compagnonsdudev/spectrallm) | AGPL-3.0-or-later |
| [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) | A governed AI agent that works through MCP tools — supervision, human approvals, audit trail | [`compagnonsdudev/kex-agent-ai`](https://hub.docker.com/r/compagnonsdudev/kex-agent-ai) | GPL-3.0-or-later |

Supervisor reads Kafka via Explorer's MCP and searches docs via RAG's; Explorer can use RAG as its private LLM.

**Launch all three from published images** (no build):

```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \
  -f compose/ecosystem.yml up -d
```

Ports: **8080** Explorer · **8081** Supervisor · **8088**/**8089** RAG UI/API (`SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089`) · **9092** Kafka. Full 6-app stack: [Argos Portal](https://github.com/devdownin/Argos).
<!-- ecosystem:end -->

</details>
