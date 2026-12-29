<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/brand/rag-dark.svg">
  <img src="docs/assets/brand/rag.svg" alt="Argos RAG" width="96">
</picture>

# ARGOS RAG (`AS-RAG`)

### Private, Cited Operational Knowledge — Local RAG, Fine-Tuning & Governed AI Gateway

**100% local · No cloud · No API keys · No subscriptions · Air-gap ready**

[![Java CI with Maven](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml/badge.svg)](https://github.com/devdownin/SpectraLLM/actions/workflows/ci.yml)
[![Code Coverage](https://codecov.io/gh/devdownin/SpectraLLM/branch/main/graph/badge.svg)](https://codecov.io/gh/devdownin/SpectraLLM)
[![OpenSSF Scorecard](https://api.securityscorecards.dev/projects/github.com/devdownin/SpectraLLM/badge)](https://securityscorecards.dev/viewer/?uri=github.com/devdownin/SpectraLLM)
[![Docker Hub](https://img.shields.io/docker/v/compagnonsdudev/spectrallm?logo=docker&logoColor=white&label=Docker%20Hub&sort=semver)](https://hub.docker.com/r/compagnonsdudev/spectrallm)
[![Java 25](https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white)](backend/pom.xml)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-6D4AFF.svg)](LICENSE)

[Website](https://devdownin.github.io/SpectraLLM/) · [Product Overview](#product-overview) · [Key Capabilities](#key-capabilities) · [ARGOS Ecosystem](#argos-ecosystem) · [Screenshots](#screenshots--demonstrations) · [Quick Start](#quick-start) · [Roadmap](#roadmap) · [Documentation](#documentation) · [Français](README.fr.md)

</div>

---

> **Argos RAG** (code `AS-RAG`) is the product name of **SpectraLLM** within the [ARGOS suite](#argos-ecosystem). Only the display name changes: the `devdownin/SpectraLLM` repository, the `compagnonsdudev/spectrallm` and `compagnonsdudev/spectrallm-frontend` images, the `spectra_*` MCP tools, and the `SPECTRA_*` configuration keys keep their technical identifiers.

---

## Product Overview

**ARGOS RAG (`AS-RAG`)** is the **private knowledge, retrieval, and local model fine-tuning** pillar of the **ARGOS** suite. It turns your organization's internal documents — architecture dossiers, runbooks, post-mortems, PDFs, Word files, wikis, S3 buckets, and SharePoint sites — into:

1. **A 100% local hybrid RAG engine** with verified source citations and full pipeline observability.
2. **A fine-tuned domain model** (QLoRA / DPO) exported as a single quantized **GGUF** file with versioned lineage, runnable anywhere including air-gapped environments.
3. **A read-only MCP server (`/mcp`) and governed OpenAI-compatible gateway (`/v1`)** that deliver cited operational knowledge and private LLM inference to **Argos Supervisor**, **Argos Explorer**, and internal AI tools.

![Argos RAG Playground — cited hybrid RAG chat with active pipeline modules and feedback controls](docs/assets/playground.png)

---

## The Challenge

Engineering, architecture, and operations teams hold decades of critical knowledge locked inside unstructured repositories:

- **Cloud LLM APIs are often a non-starter.** Architecture dossiers, incident post-mortems, security policies, and internal runbooks cannot leave corporate networks or air-gapped environments.
- **Generic RAG pipelines remain black boxes.** Teams struggle to tell why an answer missed an exact identifier, which optimization stage slowed down latency, or whether retrieved citations actually match the underlying passage.
- **Operational documentation rots silently.** When code and supervision manifests change, teams lack automated signals showing which indexed runbooks or architecture dossiers have gone `STALE` or `MISSING`.

---

## Product Vision

**ARGOS Philosophy: Understand systems. Anticipate incidents. Master complexity.**

ARGOS RAG unifies **document governance, transparent hybrid retrieval, local fine-tuning, and agent interoperability** on your own hardware:

- **Zero external data egress:** runs completely offline (`SPECTRA_OFFLINE=true` + air-gap Docker overlay verified by `scripts/privacy_audit.py`).
- **Explainable retrieval over guesswork:** every answer exposes server-measured pipeline stages (`Algorithm Trace`), verified citations (`CitationVerifier`), one-click A/B optimization tests, and corpus-driven tuning recommendations (`RAG Advisor`).
- **Closed knowledge loop across ARGOS:** automatically indexes **Argos Architect** dossiers (`argos-rag-doc/v1`) and **Argos Supervisor** `CLOSED` post-mortems / `APPROVED` runbooks, syncs on Kafka `argos.manifests.published`, and reports freshness to Supervisor.

---

## Key Capabilities

### Hybrid Local RAG, Reranking & Verified Citations
- **Qdrant v1.20.3 + Persisted BM25 + Exact-ID Expansion:** alias-based zero-downtime re-indexing, optional INT8 / TurboQuant (`turbo8`/`turbo4`/`turbo2`), in-memory persisted BM25 fused via RRF (`k=60`) or Qdrant native hybrid (`RRF`/`DBSF`), exact-identifier substring expansion, and **in-JVM ONNX cross-encoder reranking** (`mmarco-mMiniLMv2-L12-H384-v1`).
- **3 Adaptive Routing Strategies + Composable Pipeline Modules:** dynamically routes queries across `DIRECT`, `STANDARD`, and `AGENTIC` strategies, combining Conversational RAG, Long-Context (≤ 100 chunks), Multi-Query, Corrective RAG, Context Compression, ReAct `LOOKUP`/`OPEN`, Self-RAG, Jaccard/MMR deduplication, GED business ranking, and `CitationVerifier`.
- **Transparent Tuning & Quality Gates:** interactive **Playground** with live SSE stages, server-measured **Algorithm Trace**, one-click **A/B Comparison**, **RAG Advisor** feedback breakdown by module, ablation benchmarks, `retrieval_eval.py`, and CI offline RAGAS regression gate (`ragas_ci_eval.py`).

### Multi-Format Ingestion, Connectors, GED & Read-Only Cleanup
- **Rich Formats & OCR:** `.pdf` (PDFBox or optional `docparser` PyMuPDF4LLM/Docling + upstream `ocrmypdf`/`pytesseract` FR/EN OCR), `.docx`, `.doc`, `.html`, `.md`, `.csv`, `.txt`, `.json`, `.xml`, `.avro`, `.zip`, URLs (SSRF-filtered), and live Kafka streams.
- **4 Synchronized Connectors:** Local folders (allowlisted via `SPECTRA_SOURCES_LOCAL_ROOTS`), **S3 / MinIO**, **Websites / sitemaps** (respecting `robots.txt`), and **SharePoint Online** (Entra ID `Sites.Selected`, read-only).
- **Document Lifecycle (GED) & Optional Cleanup ("Désherber"):** SHA-256 idempotence, `INGESTED → QUALIFIED → TRAINED`, `ARCHIVED` exclusion from RAG/datasets, 10-year deletion audit log, plus an opt-in 100% read-only Cleanup module (`SPECTRA_CLEANING_ENABLED=false`) detecting exact copies, near-copies (MinHash LSH), and version families across local folders and SharePoint with hard retention guards.

### Local QLoRA / DPO Fine-Tuning & Model Lineage
- **End-to-End Pipeline:** streaming synthetic SFT (`sft_pairs.jsonl`) and DPO pair generation plus continuous learning from approved answers/comments; QLoRA 4-bit (Unsloth GPU / PEFT CPU) & DPO via host runner or dedicated `trainer` container.
- **Single-File GGUF Export & Lineage:** exports quantized GGUF (`Q8_0` default, `Q5_K_M`, `Q4_K_M`) with `<model>.gguf.lineage.json` version lineage, served locally by dual `llama-server` (`Qwen2.5-7B-Instruct-Q4_K_M` + `nomic-embed-text-v1.5.Q4_K_M`, `q8_0` KV cache).

### Read-Only MCP Server, Governed OpenAI Gateway & ARGOS Integration
- **Read-Only MCP Server (`/mcp`):** opt-in (`SPECTRA_MCP_ENABLED=true`), fail-closed without `SPECTRA_API_KEY` (`503`), `Origin` allowlist protection against DNS rebinding (`SPECTRA_MCP_ALLOWED_ORIGINS`, `403`), per-caller keys & allowed collections (`SPECTRA_MCP_CALLERS_JSON`), per-caller rate limiting, call journal (`GET /api/mcp/calls`), and unbuffered Nginx air-gap proxying:
  - **6 Read-Only Tools:** `spectra_search(question, collection?, maxPassages?, componentId?, docType?)`, `spectra_ask(question, collection?, maxPassages?)`, `spectra_list_documents(collection?)`, `spectra_preview_document(sha256)`, `spectra_read_document(documentId, aroundChunk?, cursor?, maxChars?)`, and `spectra_status()` (all annotated `readOnlyHint=true, idempotentHint=true`).
  - **3 Resources & Templates:** `spectra://status`, `spectra://collections`, `spectra://collections/{collection}/documents` (caller-scoped).
  - **2 Guided Prompts:** `spectra_ground_answer(question, collection?)` and `spectra_argos_lookup(componentId, docType?)`.
- **Governed OpenAI-Compatible Gateway (`/v1`):** `GET /v1/models` and `POST /v1/chat/completions` (blocking + SSE streaming) authenticated via `X-API-Key`/`Bearer`, rate-limited, and metered in Prometheus — never exposing `llama-server` directly.
- **Native ARGOS Sync & Freshness:** safe scalar-only parser for `argos-rag-doc/v1` YAML frontmatter, opt-in Kafka listener on `argos.manifests.published` (`SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED`), and pure-SQL `GET /api/sources/argos-freshness` inventory.

---

## Use Cases

- **Instant incident context for Argos Supervisor** — During an alert investigation, Argos Supervisor calls `spectra_search(componentId, docType)` to retrieve cited `DEX`, `DAT`, `PR_IMPACT`, `POSTMORTEM`, and `RUNBOOK` passages in milliseconds with zero cloud calls.
- **Building a sovereign, air-gapped corporate AI assistant** — Ingest internal PDFs, SharePoint libraries, and wikis, validate retrieval quality with Algorithm Trace & A/B comparisons, and fine-tune a portable GGUF model deployed inside an isolated network.
- **Replacing unmanaged local LLM endpoints with a governed `/v1` gateway** — Route **Argos Explorer** (`CLAUDE_PROVIDER=SPECTRA`) and **Argos Supervisor** through Argos RAG's authenticated, rate-limited, Prometheus-monitored OpenAI gateway.
- **Keeping operational documentation aligned with production commits** — Automatically re-index newly exported **Argos Architect** dossiers on `argos.manifests.published` and surface `STALE`/`MISSING` docs via `/api/sources/argos-freshness`.

---

## Why ARGOS

Most open-source AI tools provide **either** a RAG toolkit **or** a fine-tuning script and leave ingestion, citation verification, observability, and agent governance to you. **Argos RAG** delivers the full local lifecycle in one application — and plugs directly into the **ARGOS** operational loop.

### Scope Boundaries — What ARGOS RAG (`AS-RAG`) Does and Does Not Do

| ARGOS RAG (`AS-RAG`) **does** | ARGOS RAG (`AS-RAG`) **does not** |
|---|---|
| Ingest, index, verify citations, and serve hybrid RAG over private documents 100% locally | Depend on hosted SaaS or proprietary cloud LLM APIs on the critical path |
| Fine-tune local QLoRA/DPO models to quantized GGUF with lineage and serve a governed `/v1` gateway | Train foundation models from scratch |
| Expose 6 read-only `spectra_*` MCP tools, `argos-rag-doc/v1` sync, and freshness checks | Execute operational actions, query live Kafka/Prometheus telemetry, or audit source code (handled by **Supervisor**, **Explorer**, **Architect**) |
| Protect endpoints with `SPECTRA_API_KEY`, HttpOnly UI sessions, and per-caller MCP keys/collection filters | Provide multi-user OIDC/RBAC accounts or per-document ACLs yet (*Planned* — see Roadmap) |

---

## ARGOS Ecosystem

Argos RAG is one of the **six** applications in the [ARGOS suite](https://devdownin.github.io/Argos/), designed to verify that what runs in production matches what the architecture intended. Each application also works standalone.

| Application | Code | Role in the Suite | Links |
|---|---|---|---|
| **Argos Portal** | `AS-PTL` | **Entry point.** Showcases the suite, hosts shared UI & canonical contracts, and starts the Compose stack | [Site](https://devdownin.github.io/Argos/) · [Repo](https://github.com/devdownin/Argos) |
| **Argos Architect** | `AS-ARC` | **Design.** Documents and audits architecture from code, exports supervision manifests & `argos-rag-doc/v1` corpora | [Site](https://devdownin.github.io/myarchitect/) · [Repo](https://github.com/devdownin/myarchitect) |
| **Argos Explorer** | `AS-EXP` | **Observation.** Explores Kafka in Flink SQL, traces flows, forecasts metrics, and serves read-only MCP | [Site](https://devdownin.github.io/Kafkaexplorer/) · [Repo](https://github.com/devdownin/Kafkaexplorer) |
| **Argos Supervisor** | `AS-SUP` | **Supervision.** Human-governed AI supervision agent, investigation engine, manifest reconciliation, and **AMIS** integration | [Site](https://devdownin.github.io/Kex-anHarness/) · [Repo](https://github.com/devdownin/Kex-anHarness) |
| **Argos RAG** *(this repo)* | `AS-RAG` | **Knowledge.** 100% local cited document RAG, QLoRA/DPO fine-tuning, governed OpenAI gateway, and read-only MCP | [Site](https://devdownin.github.io/SpectraLLM/) · [Repo](https://github.com/devdownin/SpectraLLM) |
| **Argos Pocket** | `AS-PKT` | **Mobile SRE cockpit.** Native Android 15+ client for Argos Supervisor (REST & A2A v1.0) | [Site](https://devdownin.github.io/kex-pocket/) · [Repo](https://github.com/devdownin/kex-pocket) |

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

---

## Architecture Overview

```mermaid
flowchart LR
    subgraph Sources["Document &amp; ARGOS Knowledge Sources"]
        DOCS["PDF · DOCX · MD · Web<br/>S3/MinIO · SharePoint Online"]
        ARC["Argos Architect (AS-ARC)<br/>rag-export (argos-rag-doc/v1)"]
        SUP_FB["Argos Supervisor (AS-SUP)<br/>CLOSED postmortems &amp; runbooks"]
        KAFKA["Apache Kafka<br/>argos.manifests.published"]
    end

    subgraph RAG["Argos RAG (AS-RAG) — Java 25 · Spring Boot 4.1 · React 19"]
        ING["Ingestion · GED · ONNX Reranker<br/>ArgosFrontmatterParser"]
        VEC["Qdrant v1.20.3 + BM25 RRF"]
        LLM["Dual llama-server (GGUF)<br/>+ Optional QLoRA/DPO Trainer"]
        GW["Read-only MCP (/mcp) ·<br/>OpenAI Gateway (/v1) · Freshness API"]
        ING --> VEC
        VEC --> GW
        LLM <--> GW
    end

    subgraph Consumers["ARGOS &amp; Internal Consumers"]
        SUP["Argos Supervisor (AS-SUP)<br/>Investigations &amp; Freshness"]
        EXP["Argos Explorer (AS-EXP)<br/>Optional Private LLM"]
    end

    DOCS --> ING
    ARC -- "audit_output (:ro)" --> ING
    SUP_FB -- "rag_feedback (:ro)" --> ING
    KAFKA -- "event-driven sync" --> ING
    GW -- "spectra_search / read / freshness" --> SUP
    GW -- "POST /v1/chat/completions" --> EXP
    GW -. "Optional private LLM (/v1)" .-> SUP
```

---

## Screenshots & Demonstrations

All images below are authentic captures of the running Argos RAG web interface.

**Algorithm Trace** — server-measured breakdown of every RAG stage (query rewrite, hybrid retrieval, corrective grading, compression, and generation).
![Argos RAG Algorithm Trace](docs/assets/playground-trace.png)

**One-Click A/B Comparison** — side-by-side comparison of pipeline configurations (e.g., baseline vs without cross-encoder reranker) with operator voting.
![Argos RAG A/B Comparison](docs/assets/rag-ab-comparison.png)

**RAG Advisor & Feedback Analysis** — corpus quality diagnostics, thumbs-down attribution by RAG module, and copyable `SPECTRA_*` tuning recommendations.
![Argos RAG Advisor](docs/assets/rag-advisor-feedback.png)

---

## Quick Start

### Prerequisites

- **Docker Engine** & **Docker Compose v2**
- **16 GB RAM** recommended (CPU works out of the box; NVIDIA GPU accelerates inference and QLoRA/DPO fine-tuning) and **~4.8 GB** disk space for default GGUF models on first boot

### Start Standalone from Published Images (No Build)

```bash
git clone https://github.com/devdownin/SpectraLLM.git && cd SpectraLLM
cp .env.example .env        # set SPECTRA_API_KEY
docker compose -f deploy/docker/docker-compose.hub.yml up -d
```

Open **`http://localhost`** (UI on `SPECTRA_UI_PORT=80`, API on `SPECTRA_API_PORT=8080`, bound to `127.0.0.1` by default). Inside the full ARGOS stack (`Argos/compose.rag.yml`), Argos RAG runs on **`http://localhost:8088`** (UI) and **`http://localhost:8089`** (API & MCP).

### Air-Gap Deployment

```bash
SPECTRA_OFFLINE=true docker compose \
  -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.airgap.yml up -d
```

See [`deploy/airgap/egress-allowlist.txt`](deploy/airgap/egress-allowlist.txt) and `scripts/privacy_audit.py`.

---

## Configuration & Integration

- **Authentication:** set `SPECTRA_API_KEY` (mandatory under Spring profile `prod`). Web users sign in via the login screen (12 h `HttpOnly`, `SameSite=Strict` session cookie + `X-Requested-With: SpectraUI`); API/MCP/gateway callers pass `X-API-Key` or `Authorization: Bearer`.
- **MCP Governance:** enable `SPECTRA_MCP_ENABLED=true`; configure per-caller keys and allowed collections with `SPECTRA_MCP_CALLERS_JSON` and per-caller throttling (`SPECTRA_MCP_RATE_LIMIT_PER_MINUTE=60`, `BURST=10`).
- **Synchronized Connectors:** allowlist host paths in `SPECTRA_SOURCES_LOCAL_ROOTS` (e.g., `/app/sources,/audit-output,/rag-feedback` when wired with Argos Portal), or register S3/MinIO, Web/Sitemap, and SharePoint Online sources from the UI.
- **ARGOS Manifest Sync:** enable `SPECTRA_ARGOS_MANIFEST_SYNC_ENABLED=true` to trigger cooldown-guarded re-syncs when `argos.manifests.published` arrives on Kafka.

---

## Technology Stack

| Layer | Verified Technologies (`backend/pom.xml` & `frontend/package.json`) |
|---|---|
| **Backend** | Java `25`, Spring Boot `4.1.3`, Spring AI `2.0.3` (MCP Server WebMVC), Resilience4j `2.4.0`, Spring Kafka, H2 file DB, Micrometer Prometheus, Springdoc OpenAPI `3.0.3` |
| **Retrieval & Parsing** | Qdrant `v1.20.3`, persisted BM25 FTS, ONNX Runtime `1.28.0` + DJL tokenizers (in-JVM cross-encoder reranker), PDFBox `3.0.8`, Apache POI `5.5.1`, Jsoup `1.23.2`, Avro `1.12.2`, AWS SDK S3 `2.57`, optional `docparser` (PyMuPDF4LLM / Docling / OCR) |
| **Inference & Training** | Dual `llama.cpp` server (`Qwen2.5-7B-Instruct-Q4_K_M` + `nomic-embed-text-v1.5.Q4_K_M`), optional Python QLoRA/DPO `trainer` (Unsloth / PEFT) + `llama-quantize` GGUF export |
| **Frontend** | React `19.2`, TypeScript `6.0`, Vite `8.4`, Tailwind CSS `4.3`, TanStack Query `5`, i18next (EN/FR), Recharts `3.11`, Zod `4` |

---

## Roadmap

See [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md) for the detailed roadmap.

| Status | Milestone |
|---|---|
| **Implemented** | 100% local hybrid RAG (Qdrant `v1.20.3`, INT8/TurboQuant, BM25+RRF, native hybrid, in-JVM ONNX cross-encoder, exact-ID expansion, 3 adaptive routing strategies + composable pipeline modules, `CitationVerifier`, `RagQueryCache`), GED lifecycle, optional read-only Cleanup ("Désherber") for local + SharePoint Online |
| **Implemented** | Multi-format ingestion + PDF OCR + 4 synchronized connectors (Local, S3/MinIO, Web/Sitemap, SharePoint Online), streaming SFT/DPO & QLoRA/DPO fine-tuning to quantized GGUF (`Q4_K_M`/`Q5_K_M`/`Q8_0`) with model lineage, Playground Trace / A/B comparison / RAG Advisor / offline RAGAS CI gate |
| **Implemented** | Read-only MCP server (6 `spectra_*` tools, 3 resources/templates, 2 prompts, `Origin` check, per-caller keys/collections/rate limits, Nginx air-gap proxy), governed OpenAI `/v1` gateway, `argos-rag-doc/v1` frontmatter parser, Kafka `argos.manifests.published` sync, `GET /api/sources/argos-freshness` |
| **In Progress** | Real-corpus retrieval benchmark calibration (`retrieval_eval.py`), live CI RAGAS judge runs (`--mode live`), field validation of SharePoint Cleanup & quantization quality retention |
| **Planned** | Multi-user OIDC/JWT authentication, RBAC & per-document ACLs in RAG and MCP; Confluence, Google Drive & OneDrive connectors; versioned DB migrations (Flyway/Liquibase) |
| **Under Consideration** | Multi-instance horizontal scaling (PostgreSQL replacing H2, distributed lexical index), team workspaces, knowledge-graph multi-hop RAG, multimodal image/diagram indexing, OpenTelemetry distributed tracing |

---

## Documentation

| Guide | Topic |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Complete technical architecture & package reference (FR) |
| [`docs/user/user-manual.en.md`](docs/user/user-manual.en.md) · [`docs/user/user-manual.fr.md`](docs/user/user-manual.fr.md) | End-user manual (EN / FR) |
| [`docs/user/cleaning.en.md`](docs/user/cleaning.en.md) · [`docs/user/cleaning.fr.md`](docs/user/cleaning.fr.md) | Read-only Cleanup ("Désherber") guide (EN / FR) |
| [`docs/user/data-sources.en.md`](docs/user/data-sources.en.md) · [`docs/user/data-sources.fr.md`](docs/user/data-sources.fr.md) | Synchronized data sources guide (EN / FR) |
| [`docs/EVOLUTIONS.md`](docs/EVOLUTIONS.md) | Detailed roadmap & out-of-scope boundaries (FR) |
| [`SECURITY.md`](SECURITY.md) · [`CHANGELOG.md`](CHANGELOG.md) | Security posture & release history |

---

## Contributing

Contributions are welcome — see [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md). Remember that `BilingualManualParityTest` enforces identical heading structure between `README.md` and `README.fr.md`, and `DocumentationLinksTest` checks every relative link.

---

## License & Project Status

- **Status:** Active open-source development (latest release `v0.22.0`, `1.1.0-SNAPSHOT` on `main`). Multi-arch Docker Hub images (`amd64` + `arm64`).
- **License:** **GNU Affero General Public License v3.0** (`AGPL-3.0`) — see [`LICENSE`](LICENSE).
