# 📚 Spectra documentation

Everything beyond the [README](../README.md), grouped by what you're trying to do.
New here? Start with **[Getting Started](getting-started.en.md)**.

## Start here

| Guide | For |
|---|---|
| **[Getting Started](getting-started.en.md)** | Install step by step, download models, pick a Docker profile. |
| **[User Manual](user/user-manual.en.md)** ([FR](user/user-manual.fr.md)) | A full walkthrough of the web interface — ingestion, playground, fine-tuning, evaluation. |
| **[Synchronized data sources (FR)](user/data-sources.fr.md)** | Local folders, S3/MinIO and websites: connector setup, schedules, restart checkpoints and deployment. |
| **[Cleanup module (« Désherber »)](user/cleaning.en.md)** ([FR](user/cleaning.fr.md)) | Read-only analysis of local folders and SharePoint Online: exact copies, text near-copies, old versions, atomic undo and `archive.xlsx`. |
| **[How Spectra works](user/documentation-pedagogique.en.md)** ([FR](user/documentation-pedagogique.fr.md)) | The ideas in plain language: embeddings, hybrid search + RRF, the RAG strategies, QLoRA/DPO. |

## Architecture & configuration

| Guide | Inside |
|---|---|
| **[Architecture & Services](architecture.en.md)** | Every container and service in depth: RAG internals, ingestion, GED, evaluation, tech stack. |
| **[RAG pipeline internals](tech/rag-pipeline.en.md)** ([FR](tech/rag-pipeline.fr.md)) | Why each retrieval step exists — chunking, Multi-Query, RRF fusion, reranking, context compression, long-context bypass. |
| **[Configuration](configuration.en.md)** | All environment variables, health endpoints, Prometheus metrics. |
| **[EnterpriseRAG-Bench (FR)](tech/enterprise-rag-bench.fr.md)** | Reproducible Onyx comparisons with fixed question splits, paired retrieval reports, and the official answer judge. |
| **[EnterpriseRAG-Bench baseline v1 (FR)](tech/enterprise-rag-baseline.fr.md)** | Pipeline inventory, retrieval/generation/latency metrics (recall@k, MRR, nDCG, judge scores, citation faithfulness) and the frozen baseline configuration. |
| **[EnterpriseRAG-Bench stage 2 (FR)](tech/enterprise-rag-stage2.fr.md)** | Retrieval track: reranker candidates, multi-query and Qdrant grouping series with an automatic adopt/reject rule. |
| **[EnterpriseRAG-Bench stage 3 (FR)](tech/enterprise-rag-stage3.fr.md)** | Retrieval audit: embeddings (BGE-M3, Qwen3), dense vs hybrid vs reranker, HNSW/quantization/payload-filter settings, recall/latency comparison table. |
| **[EnterpriseRAG-Bench stage 4 (FR)](tech/enterprise-rag-stage4.fr.md)** | Generation audit with Claude Opus 5.5 as judge: correctness, completeness, faithfulness, citation precision and refusals per question category. |
| **[Fine-tuning audit (FR)](tech/finetune-audit.fr.md)** | Base vs QLoRA/DPO on the held-out quality benchmark, out-of-corpus hallucination regressions, GGUF q8_0 vs f16 parity and go/no-go per version. |
| **[Privacy & operations checklist (FR)](process/checklist-confidentialite.fr.md)** | Air-gapped/local egress, log hygiene, dependency advisories and Qdrant data persistence: automated checks, open findings and the host validation procedure. |
| **[Optimisation: synthesis and decision (FR)](process/synthese-optimisation.fr.md)** | Verdict, decisions taken, open findings and the ordered plan to run the measurements; `scripts/optimization_summary.py` builds the figures report from the stage outputs. |
| **[Technical Reference](tech/technical-doc.fr.md)** | Implementation-level detail across the platform. |
| **[Diagrams](tech/)** | C4 container/component views ([level 2](tech/c4-level-2-containers.fr.md), [level 3](tech/c4-level-3-components.fr.md)) and the [technical-stack diagram](tech/technical-stack-architecture.en.md), all in Markdown/Mermaid. |

## Deployment & operations

| Guide | Inside |
|---|---|
| **[Docker Hub images (FR)](tech/docker-hub.fr.md)** | Publishing the Spectra images to Docker Hub, and starting the stack from them without building anything. |
| **[llama.cpp Guide](tech/llama-cpp.fr.md)** | Inference engine details, migration and tuning. |
| **[Reliability](process/reliability.fr.md)** | Operational hardening and the improvements log. |
| **[Security](../SECURITY.md)** | Security policy and how to report vulnerabilities. |

## Deep dives & design notes

| Document | Inside |
|---|---|
| **[Kafka streaming ingestion (FR)](tech/design-kafka-streaming-upsert.fr.md)** | Design of streaming ingestion → RAG with upsert. |
| **[Ingestion test plan (FR)](process/test-plan-ingestion.fr.md)** | Test plan for DOCX and JSON ingestion. |
| **[Ingestion & GED audit (FR)](process/archive/audit-ingestion-ged.fr.md)** | Audit of the ingestion/GED pipeline and its fixes. |
| **[Documentation audit (FR)](process/audit-documentation.fr.md)** | Audit of this documentation set (conformity, completeness). |
| **[Security audit (FR)](process/audit-securite.fr.md)** | Technical security findings (auth model, exposure, DoS) — companion to [SECURITY.md](../SECURITY.md). |
| **[RAG audit (FR)](process/audit-rag.fr.md)** | The RAG pipeline against 2024-2026 practice: embedding instruction prefixes, RAG-Fusion, abstention threshold, indirect prompt injection — fixes and ranked recommendations. |
| **[RAG audit, second pass (FR)](process/audit-rag-passe-2.fr.md)** | Query-path defects in the LLM-driven modules: sampled decisions, ungraded passages dropped, elliptical question in conversations, lexical depth, answer language — fixes and open findings. |
| **[Fine-tuning audit (FR)](process/audit-finetuning.fr.md)** | Technical findings on the fine-tuning chain (deployment, training correctness, DPO wiring). |
| **[Fine-tuning UI tracking audit (FR)](process/audit-suivi-finetuning-ui.fr.md)** | What a running training job actually shows the user: progress, loss curve, telemetry stream, failure reporting, controls. |
| **[Python surface audit (FR)](process/audit-python-java.fr.md)** | Every Python dependency inventoried (docparser, reranker, training scripts, CI), with the findings and the options weighed for each. |
| **[Java migration plan (FR)](process/plan-migration-java.fr.md)** | The execution plan derived from that audit: batches, order, exit criteria, rollback and open decisions to remove Python from the request path. |
| **[Cleanup — SharePoint M365 guide (FR)](process/cleaning-lot3-sharepoint-m365-guide.fr.md)** | Entra ID `Sites.Selected` read-only setup, connection tests and live tenant verification checklist. |
| **[Cleanup — near-copy calibration (FR)](process/cleaning-lot5-calibration.fr.md)** | MinHash LSH threshold calibration (`0.85`), `SAME_TEXT` vs `DIFFERENT_VALUES` precision/recall benchmarks. |
| **[Cleanup — user test checklists (FR)](process/cleaning-user-test-checklist.fr.md)** | Usability validation checklists for exact copies and [versions/archive (Lot 6)](process/cleaning-lot6-user-checklist.fr.md). |

## Direction

| Document | Inside |
|---|---|
| **[Roadmap (FR)](../ROADMAP.fr.md)** | Where Spectra is heading — short / medium / long-term evolutions, grounded in the audits and the changelog. |
| **[Qdrant evolution proposal v1.2 (FR)](tech/evolution-qdrant.fr.md)** | Retrieval evolution plan audited against the as-built code and Qdrant sources: Qdrant 1.20 upgrade, fusion/reranker measurement, calibrated Formula Queries, local embeddings, TurboQuant `bits4`, multimodal POC, separate ACL track. |

---

**Project root:** [README](../README.md) · [Français](../README.fr.md) · [Roadmap](../ROADMAP.fr.md) · [Contributing](../CONTRIBUTING.md) · [Changelog](../CHANGELOG.md) · [License](../LICENSE)

- [Contexte et cockpits de travail](user/workspace-cockpits.fr.md) — collection du Playground, aperçu Documents et Activité.

- [Cohérence des écrans de travail](user/ui-consistency.fr.md) — en-têtes, badges et actions communes.
