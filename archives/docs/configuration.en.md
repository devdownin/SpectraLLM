# Configuration & Observability

Every setting has a working default — see the essentials note at the top of [.env.example](../.env.example). This reference covers **all** overrides, grouped by concern. The authoritative wiring is [`backend/src/main/resources/application.yml`](../backend/src/main/resources/application.yml) (backend settings) and [`deploy/docker/docker-compose.yml`](../deploy/docker/docker-compose.yml) (container-level settings).

> All shell commands in this document are run from the repository root.

## How `.env` is laid out

`.env` has two zones, and knowing which one you are writing in is the difference between a
setting that sticks and one that silently disappears:

| Zone | Written by | Lifetime |
|---|---|---|
| Auto block, between the `SPECTRA:AUTO:BEGIN` / `SPECTRA:AUTO:END` markers | `scripts/detect-env.sh` (`detect-env.bat`), re-run on every `start.sh` | Regenerated each start — edits here are lost |
| Everything below `SPECTRA:AUTO:END` | You | Never touched by any script |

Compose keeps the **last** assignment of a repeated key, so your zone always wins over the
detected one. That is the whole mechanism: hardware detection stays live across hardware
changes, and your overrides survive it.

Two consequences worth stating outright:

- **Do not copy `.env.example` over `.env`.** It is a commented catalogue that still leaves
  ~39 keys active; copying it pins values that then override both the hardware sizing and
  the container-only defaults in `docker-compose.yml` — including
  `SPECTRA_KAFKA_BOOTSTRAP_SERVERS`, which must be `kafka:29092` inside the Compose network
  and is documented as `localhost:9092` for an external broker. Copy the individual lines
  you need, below the marker.
- **A shell variable beats `.env`.** `SPECTRA_FINE_TUNING_RUNNER=http ./scripts/start.sh`
  wins over any value in the file; the scripts apply the same precedence when they decide
  what to start.

## Configuration Reference

### Core inference

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_LLM_PROVIDER` | `llama-cpp` | Inference provider (`llama-cpp`) |
| `SPECTRA_LLM_BASE_URL` | `http://llm-chat:8081` | Legacy base URL (chat/embedding URLs below take precedence) |
| `SPECTRA_LLM_CHAT_BASE_URL` | `http://llm-chat:8081` | Chat server URL |
| `SPECTRA_LLM_EMBEDDING_BASE_URL` | `http://llm-embed:8082` | Embedding server URL |
| `SPECTRA_LLM_MODEL` | `qwen2.5-7b-instruct` | Model alias for chat |
| `SPECTRA_LLM_EMBEDDING_MODEL` | `nomic-embed-text` | Model alias for embeddings |
| `SPECTRA_LLM_CHAT_FILE` | *(empty)* | GGUF file served by llm-chat (relative to the shared models dir); seeds the local registry |
| `SPECTRA_LLM_EMBEDDING_FILE` | *(empty)* | GGUF file served by llm-embed (same shared volume) |
| `SPECTRA_GENERATION_TIMEOUT` | `120` | Generation timeout (seconds) |
| `SPECTRA_LLM_SWITCH_TIMEOUT` | `300` | Max wait (seconds) for the server to actually serve a newly activated model before an evaluation/benchmark starts measuring — must cover loading the heaviest GGUF |
| `SPECTRA_LLM_SWITCH_POLL_MS` | `2000` | Poll interval (ms) while waiting for that model-switch convergence |
| `SPECTRA_QDRANT_BASE_URL` | `http://qdrant:6333` | Qdrant base URL |
| `SPECTRA_QDRANT_API_KEY` | empty | Optional Qdrant API key for an authenticated server |
| `SPECTRA_QDRANT_INT8` | `false` | Store original vectors on disk and keep an INT8 copy in RAM for new or reindexed collections |
| `SPECTRA_QDRANT_RRF_WEIGHTS` | *(empty)* | Native hybrid RRF weights `dense,lexical` (e.g. `2,1`). Empty keeps equal weights. Tune on half of the evaluation questions, check on the other half |
| `SPECTRA_QDRANT_QUANTIZATION` | *(empty)* | Quantization of new or reindexed collections: `none`, `int8`, `turbo8`, `turbo4`, `turbo2`. Empty follows `SPECTRA_QDRANT_INT8`. TurboQuant (Qdrant ≥ 1.20 here) keeps originals on disk (`memory: cold`) and the compressed copy in RAM (`pinned`); `turbo4` compresses ×8 versus ×4 for `int8` and `turbo8` |
| `SPECTRA_QDRANT_OVERSAMPLING` | `2` | Quantized candidate oversampling factor before rescoring with original vectors |
| `SPECTRA_QDRANT_NATIVE_HYBRID` | `false` | Store sparse lexical vectors and try Qdrant RRF. Existing collections require a rebuild. See the [Qdrant guide](tech/qdrant-pilot.fr.md) |
| `SPECTRA_RANKING_ENABLED` | `false` | Rank bonus from GED signals after fusion or reranking: score `(1 + bonus) / (60 + rank)`. Signals are set per document (`PUT /api/ged/documents/{sha256}/ranking`) or from a confirmed Désherber version family (`POST /api/ged/cleaning/scans/{scanId}/version-families/{familyId}/apply-to-ged`). With the reranker, all candidates are reranked before the cut |
| `SPECTRA_RANKING_CURRENT_WEIGHT` | `0.25` | Bonus for the current version (≈ 15 ranks near the top). 0–5 |
| `SPECTRA_RANKING_APPROVED_WEIGHT` | `0.10` | Bonus for an approved document. 0–5 |
| `SPECTRA_RANKING_FRESHNESS_WEIGHT` | `0.10` | Freshness bonus, halved every half-life after the effective date; none before it. 0–5 |
| `SPECTRA_RANKING_FRESHNESS_HALF_LIFE_DAYS` | `365` | Freshness half-life (days) |
| `SPECTRA_VECTOR_STORE` | `qdrant` | Selects the vector engine. The comparison overlay explicitly sets `chroma` for its baseline |

**Container-level (docker-compose):**

| Environment variable | Default | Description |
|---|---|---|
| `LLM_CHAT_MODEL_FILE` | `Qwen2.5-7B-Instruct-Q4_K_M.gguf` | Chat GGUF filename in `data/models/` |
| `LLM_EMBED_MODEL_FILE` | `embed.gguf` | Embedding GGUF filename in `data/models/` |
| `LLM_PARALLEL` | `2` | Parallel inference slots per server |
| `LLAMA_CPP_IMAGE_TAG` | `server-b12110` | Pinned `ghcr.io/ggml-org/llama.cpp` image tag for llm-chat/llm-embed (the floating `server` tag tracks llama.cpp master and can break without warning) |
| `LLAMA_CPP_CUDA_IMAGE_TAG` | `server-cuda-b12110` | Pinned NVIDIA CUDA image tag for llm-chat/llm-embed when using `docker-compose.gpu.yml` |
| `QDRANT_IMAGE_TAG` | `v1.20.3` | Pinned Qdrant image tag. Storage lives in `./data/qdrant`; Compose checks `/readyz`. Qdrant cannot skip minor versions: `./scripts/qdrant-upgrade.sh` migrates older storage one minor at a time (backup, per-step checks), and `start.sh` refuses to start on a gap of more than one minor |
| `SPECTRA_STARTUP_AUTO_INSTALL_MODELS` | `true` | On boot, download the default chat GGUF via the Model Hub when it is absent. Only the **default** model can be installed this way — the HuggingFace repo is hardcoded, and no repo can be derived from an arbitrary filename. If `LLM_CHAT_MODEL_FILE` names a different model and that file is missing, the API logs a warning and installs nothing rather than fetching several GB of something you did not ask for. Set to `false` in CI and on metered connections |
| `SPECTRA_OFFLINE` | `false` | Offline / air-gapped switch. When `true`, model installation (Model Hub) is refused with a 403 and nothing is downloaded at boot, instead of attempting Hugging Face and waiting for a timeout. It does not isolate the network: use `docker-compose.airgap.yml` for that (see [the privacy checklist](process/checklist-confidentialite.fr.md)). Forwarded to `spectra-api` by Compose |
| `HF_ENDPOINT` | *(unset)* | Hugging Face mirror used by the Model Hub repository lookup and `llmfit download`. Previously the lookup ignored it and always called `huggingface.co`. Forwarded to `spectra-api` by Compose |
| `SPECTRA_LOG_CONTENT` | `false` | Debug only. By default logs carry questions, reformulations and URLs as length + keyed fingerprint (URLs without credentials, query string or fragment). `true` writes them in clear to `data/logs` and the container console |

### Ingestion pipeline

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_CHUNK_MAX_TOKENS` | `512` | Max tokens per chunk |
| `SPECTRA_CHUNK_OVERLAP_TOKENS` | `64` | Token overlap between chunks |
| `SPECTRA_CHUNK_LOCALE` | `fr` | BCP 47 tag for sentence-boundary detection during chunking (`fr`, `en`, `de`…). Does **not** change tokenization |
| `SPECTRA_EMBEDDING_BATCH_SIZE` | `32` | Chunks embedded per HTTP batch (500 chunks = 16 requests instead of 50 with the old default of 10). Lower it on very slow CPUs. Bounded by the LLM clients' 16 MB response buffer (`AppConfig.LLM_MAX_IN_MEMORY_BYTES`) — a batch whose response exceeds it fails as a whole, so raise both together |
| `SPECTRA_EMBEDDING_TIMEOUT` | `60` | Timeout (seconds) of each `/v1/embeddings` request — must cover a full batch on slow hardware |
| `SPECTRA_CONCURRENT_INGESTIONS` | `1` | Parallel ingestion workers (upload, URL and batch paths all share this semaphore) |
| `SPECTRA_MAX_ACTIVE_INGESTIONS` | `0` | Cap on active ingestion tasks (PENDING/PROCESSING). Beyond it, a new submission is rejected with **HTTP 429** before any temp write — backpressure against a flood of submissions piling up temp files and registry entries. `0` = unlimited |
| `SPECTRA_MAX_UNCOMPRESSED_MB` | `0` | Max uncompressed size per file / ZIP entry (MB). `0` = auto-computed from JVM heap and concurrency (OOM guard) |
| `SPECTRA_INGESTION_MAX_ZIP_ENTRIES` | `10000` | Max entries processed per ZIP archive (ZIP-bomb guard) |
| `SPECTRA_INGESTION_MAX_ENTRY_BYTES` | `52428800` | Legacy per-entry byte cap (50 MB) |
| `SPECTRA_INGESTION_BROWSERLESS_URL` | `http://browserless:3000` | Browserless (headless Chrome) URL for JavaScript-rendered HTML pages |

### Kafka streaming ingestion

Disabled by default — no Kafka bean is created unless `SPECTRA_KAFKA_ENABLED=true`. See the [design note (FR)](tech/design-kafka-streaming-upsert.fr.md).

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_KAFKA_ENABLED` | `false` | Enable the streaming consumer |
| `SPECTRA_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Broker list |
| `SPECTRA_KAFKA_TOPICS` | *(empty)* | Comma-separated topics to consume |
| `SPECTRA_KAFKA_GROUP_ID` | `spectra-ingestion` | Consumer group id |
| `SPECTRA_KAFKA_COLLECTION` | `spectra_stream` | Dedicated Qdrant collection for streamed content |
| `SPECTRA_KAFKA_FORMAT` | `json` | Routing extension for the raw payload: `json`, `txt`, `xml`, `avro` |
| `SPECTRA_KAFKA_CONTENT_FIELD` | *(empty)* | (JSON) field to index instead of the raw payload |
| `SPECTRA_KAFKA_METADATA_FIELDS` | *(empty)* | (JSON) comma-separated fields copied into chunk metadata |
| `SPECTRA_KAFKA_CONCURRENCY` | `1` | Listener concurrency |
| `SPECTRA_KAFKA_MAX_POLL_RECORDS` | `20` | Max records per poll |
| `SPECTRA_KAFKA_RETENTION_TTL_DAYS` | `0` | Purge streamed sources older than N days (`0` = keep forever) |
| `SPECTRA_KAFKA_RETENTION_CRON` | `0 30 3 * * *` | Cron of the nightly stream-retention purge |
| `SPECTRA_KAFKA_SECURITY_PROTOCOL` | `PLAINTEXT` | `PLAINTEXT`, `SASL_PLAINTEXT`, `SASL_SSL`… |
| `SPECTRA_KAFKA_SASL_MECHANISM` | *(empty)* | SASL mechanism (e.g. `PLAIN`, `SCRAM-SHA-512`) |
| `SPECTRA_KAFKA_SASL_JAAS_CONFIG` | *(empty)* | JAAS configuration line |

### Retrieval & RAG strategies

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_HYBRID_SEARCH_ENABLED` | `true` | Enable BM25 + vector fusion at query time (the BM25 index itself is always maintained) |
| `SPECTRA_HYBRID_BM25_TOP` | `20` | BM25 candidates before fusion |
| `SPECTRA_HYBRID_BM25_WEIGHT` | `1.0` | BM25 score weight multiplier |
| `SPECTRA_RERANKER_ENABLED` | `false` | Enable Cross-Encoder reranking |
| `SPECTRA_RERANKER_URL` | `http://reranker:8000` | Reranker service URL |
| `SPECTRA_RERANKER_TIMEOUT` | `30` | Reranker timeout (seconds) |
| `SPECTRA_RERANKER_TOP_CANDIDATES` | `20` | Candidates fed to reranker |
| `SPECTRA_RERANKER_MIN_SCORE` | *(empty)* | Minimum reranker score (sigmoid, 0–1) for a chunk to enter the context; empty = no threshold. When no chunk passes, the RAG answers that nothing relevant was found. Tune with `POST /api/ablation` (0.1–0.3 is a sensible start). |
| `SPECTRA_RERANKER_ONNX_MODEL_FILE` | `onnx/model.onnx` | Path of the ONNX graph under `SPECTRA_RERANKER_ONNX_URL` (e.g. `onnx/model_int8.onnx` for `bge-reranker-v2-m3`); always saved locally as `model.onnx`. |
| `SPECTRA_RAG_CONTEXT_PLACEMENT` | `user` | Where retrieved passages go: `user` (user message, below the system instructions) or `system` (legacy form — keep it for a model fine-tuned before this setting). The fine-tuning dataset follows it. |
| `SPECTRA_RAG_CONTEXTUAL_HEADERS` | `true` | Prefix "Document / Section" to the *embedded* text of each chunk (never to the stored or cited text). |
| `SPECTRA_RAG_NEIGHBOR_WINDOW` | `0` | Adjacent chunks (± N, same document) merged into each retained passage; 0 = off. |
| `SPECTRA_RAG_NEIGHBOR_MAX_CHARS` | `4000` | Size cap of an expanded passage. |
| `SPECTRA_RAG_PERSONA` | *(empty)* | Persona served when the active model declares none (empty = Spectra's canonical persona). Never overrides a registered model's own persona, so a fine-tuned model keeps the one it was trained under. |
| `SPECTRA_RAG_ENTITY_EXPANSION` | `false` | Light entity graph: identifiers in the question (ticket keys, `#PR`, `snake_case` names, `CamelCase` products) are looked up as exact substrings, and the chunks that contain them join the candidates before reranking. No re-indexing. |
| `SPECTRA_AGENTIC_TOOLS` | `false` | With agentic RAG, adds the `LOOKUP` (exact identifier) and `OPEN` (whole document of a passage) actions. Each tool call uses one iteration; the model's expected output format changes, so validate it on the served model. |
| `SPECTRA_AGENTIC_ALWAYS` | `false` | Every query goes through the agentic loop, with no prior adaptive classification. Without it, the loop runs only when adaptive routing classifies the question as `AGENTIC`. Each query then costs several model calls. |
| `SPECTRA_AGENTIC_NATIVE_TOOLS` | `false` | The agentic loop offers `search`, `lookup` and `open_document` through the server's native function calling instead of the text `ACTION:` format. Requires llama-server started with `--jinja` (`LLM_CHAT_EXTRA_ARGS=--jinja`). |
| `SPECTRA_RAG_ANSWER_STYLE` | `concise` | `concise`, or `detailed`: direct answer first, then every relevant detail of the context (values, conditions, steps, exceptions). Ignored with `SPECTRA_RAG_CONTEXT_PLACEMENT=system`. |
| `SPECTRA_RAG_RESPONSE_LANGUAGE` | *(empty)* | Answer language of the standard RAG pipeline: `auto` (language of the question), `fr`, `en`. Empty adds no instruction (historical prompt). Appended to the system prompt at serving time only, so the fine-tuning dataset format is unchanged. Avoids writing "Answer in English." in the question, which also went to the embedding, the BM25 query and the reranker |
| `SPECTRA_CORRECTIVE_PREVIEW_CHARS` | `800` | Corrective RAG: characters of each passage shown to the grader (200 to 4000). Automatically reduced above 10 passages so the grading block stays under ~8000 characters. Was a fixed 400 |
| `SPECTRA_RAG_CITATION_CHECK` | `true` | After generation, score each sentence against the passages it cites `[n]` with the cross-encoder; the report is returned in `citations`. Requires the reranker. Measures relevance, not entailment. |
| `SPECTRA_RAG_CITATION_MIN_SCORE` | `0.2` | Minimum cross-encoder score (sigmoid) for a cited passage to support its sentence. |
| `SPECTRA_RAG_CITATION_STRICT` | `false` | Drop unsupported sentences from the answer (not in streaming, where tokens are already sent). |
| `SPECTRA_BENCHMARK_QUALITY_FILE` | — | Curated quality benchmark (JSONL, path inside the container) used by `/api/quality-benchmark` and `/api/ablation`. Takes precedence over the benchmark saved from the Optimization page (`corpus.jsonl`); empty = that one if it exists, else the bundled benchmark (unrelated to your corpus). |
| `SPECTRA_BENCHMARK_DRAFT_DIR` | `./data/benchmarks` | Where drafts (`draft-*.jsonl`) and the reviewed benchmark (`corpus.jsonl`) are written. |
| `SPECTRA_SEMANTIC_DEDUP_STRATEGY` | `jaccard` | `jaccard` (lexical) or `mmr` (Maximal Marginal Relevance on embeddings; the threshold becomes a cosine similarity, ~0.92). |
| `SPECTRA_SEMANTIC_DEDUP_MMR_LAMBDA` | `0.7` | MMR relevance/diversity trade-off (0–1). |
| `SPECTRA_EMBEDDING_MAX_INPUT_TOKENS` | `2048` | Per-request window served by `llm-embed` (`-c 8192` / `LLM_EMBED_PARALLEL`), in *model* tokens. Every embedded text (task prefix + header + chunk) is counted with the served tokenizer (`/tokenize`) and re-split when it exceeds `min(this, model limit)` — 2048 for nomic under llama.cpp. |
| `LLM_EMBED_POOLING` | *(empty)* | `llm-embed` pooling (`mean`, `cls`, `last`); empty = the GGUF's, or `last` inferred for Qwen3-Embedding. |
| `RERANKER_MODEL` | `cross-encoder/mmarco-...` | HuggingFace model ID (compose-level; feeds `SPECTRA_RERANKER_MODEL`) |
| `SPECTRA_RERANKER_ENGINE` | `http` | `http` = Python microservice (compose profile `reranker`); `onnx` = Cross-Encoder run **inside the JVM** via ONNX Runtime — no container, no Python |
| `SPECTRA_RERANKER_ONNX_PATH` | `./data/models/reranker` | Directory holding `model.onnx` and `tokenizer.json` (`engine=onnx` only). Same convention as GGUF files: an artifact dropped into the models volume, not a versioned file |
| `SPECTRA_RERANKER_ONNX_ACTIVATION` | `sigmoid` | Score scale. `sigmoid` matches `sentence-transformers` (and therefore the Python service); `logit` publishes the raw logit. **Never changes the ranking** — sigmoid is monotonic — only the scale of the `rerankScores` the API exposes, hence their comparability across benchmark runs |
| `SPECTRA_RERANKER_ONNX_MAX_LENGTH` | `512` | Max pair length in tokens (`longest_first` truncation, as in `CrossEncoder.predict`) |
| `SPECTRA_RERANKER_ONNX_BATCH_SIZE` | `16` | Pairs scored per forward pass |
| `HF_ENDPOINT` | *(unset)* | HuggingFace mirror for the `reranker` container (corporate proxy). Only passed through when set on the host — an empty value would be read as an endpoint URL |
| `HF_HUB_OFFLINE` | *(unset)* | Set to `1` to forbid any Hub access: the model is served exclusively from the persistent `reranker-model-cache` volume |
| `HF_TOKEN` | *(unset)* | Authentication for a private/gated model repository |

> **Air-gapped or proxied installs.** The `reranker` container mounts
> `reranker-model-cache:/root/.cache/huggingface`, so the model (~500 MB) survives image rebuilds.
> The build-time pre-download is best-effort: if the Hub is unreachable the image still builds, and
> the model is loaded at startup from that volume. With a populated cache, `HF_HUB_OFFLINE=1` runs
> the service with no network at all. The same cache is what lets you export the ONNX artifact
> offline for `SPECTRA_RERANKER_ENGINE=onnx` — see
> [the Python-to-Java migration audit](process/audit-python-java.fr.md).

> **`engine=onnx` — two things to know.** The model is loaded into the API process, so its
> footprint moves from the reranker container into `spectra-api`: `mmarco-mMiniLMv2` is distilled
> from XLM-R, and its ~250 k × 384 embedding matrix dominates (order of 0.5 GB in fp32 — measure
> your artifact). ONNX Runtime allocates natively, so the constraint is the container memory
> limit, not `-Xmx`. Second, the native access warning on Java 25 (`Restricted methods will be
> blocked in a future release`) is silenced with `--enable-native-access=ALL-UNNAMED` in
> `JAVA_OPTS`. If the artifact is missing, the application still starts: `/api/status` reports the
> reranker unavailable with the cause, and RAG runs without reranking.
| `SPECTRA_AGENTIC_RAG_ENABLED` | `false` | Enable ReAct loop |
| `SPECTRA_AGENTIC_MAX_ITERATIONS` | `3` | Max search iterations |
| `SPECTRA_AGENTIC_INITIAL_TOP_K` | `5` | Chunks retrieved per iteration |
| `SPECTRA_AGENTIC_MAX_CONTEXT_TOKENS` | `3000` | Context budget of the agentic loop |
| `SPECTRA_AGENTIC_LANGUAGE` | `fr` | Response language (`fr`/`en`/`auto`) |
| `SPECTRA_MULTI_QUERY_ENABLED` | `false` | Enable multi-query retrieval fusion |
| `SPECTRA_MULTI_QUERY_COUNT` | `2` | Number of query variants to generate |
| `SPECTRA_CONTEXT_COMPRESSION_ENABLED` | `false` | Enable LLM-based passage extraction |
| `SPECTRA_SEMANTIC_DEDUP_ENABLED` | `false` | Enable near-duplicate removal (see `SPECTRA_SEMANTIC_DEDUP_STRATEGY`) |
| `SPECTRA_SEMANTIC_DEDUP_THRESHOLD` | `0.85` | Similarity threshold for dedup (0–1) |
| `SPECTRA_LONG_CONTEXT_RAG_ENABLED` | `false` | Load full corpus when small enough |
| `SPECTRA_LONG_CONTEXT_MAX_CHUNKS` | `100` | Max chunks before switching to vector search |
| `SPECTRA_CONVERSATIONAL_RAG_ENABLED` | `false` | Enable history-aware query rewriting |
| `SPECTRA_CORRECTIVE_RAG_ENABLED` | `false` | Enable LLM chunk relevance grading |
| `SPECTRA_CORRECTIVE_MIN_RELEVANT_CHUNKS` | `1` | Min relevant chunks before corrective retrieval kicks in |
| `SPECTRA_ADAPTIVE_RAG_ENABLED` | `false` | Enable automatic strategy selection |
| `SPECTRA_SELF_RAG_ENABLED` | `false` | Enable self-reflection and refinement |
| `SPECTRA_SELF_RAG_MAX_REFLECTIONS` | `1` | Max self-reflection iterations |

### Layout-aware PDF parsing (docparser)

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_LAYOUT_PARSER_ENABLED` | `false` | Enable the docparser service |
| `SPECTRA_LAYOUT_PARSER_URL` | `http://docparser:8001` | docparser service URL |
| `SPECTRA_LAYOUT_PARSER_TIMEOUT` | `120` | docparser timeout (seconds) |
| `SPECTRA_LAYOUT_PARSER_BUFFER_MB` | `100` | Max in-memory buffer for parsed responses |
| `USE_DOCLING` | `false` | (compose-level) Use Docling instead of PyMuPDF inside docparser |

### GED

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_GED_ARCHIVE_DIR` | `./data/archive` | Archive manifest directory |
| `SPECTRA_GED_AUTO_QUALIFY_THRESHOLD` | `0.0` | Auto-qualify threshold (0 = disabled) |
| `SPECTRA_GED_ARCHIVE_AFTER_DAYS` | `0` | Auto-archive INGESTED docs after N days (0 = disabled). Archived documents are excluded from RAG, new fine-tuning datasets and benchmark drafts |
| `SPECTRA_GED_PURGE_AFTER_DAYS` | `0` | Auto-purge ARCHIVED docs N days after their **archival date** (0 = disabled) |
| `SPECTRA_GED_AUTO_RETRAIN_THRESHOLD` | `5` | Approved AI comments per auto fine-tuning trigger (0 = disabled) |
| `SPECTRA_GED_AUDIT_KEEP_FILE_NAME` | `true` | Keep original filename in `ged_audit_log` `DELETED` events (set `false` if filenames may contain personal data) |
| `SPECTRA_GED_AUDIT_RETENTION_YEARS` | `10` | Retention period (years) for deleted-document audit entries before scheduled batch purge (`0` = keep forever) |
| `SPECTRA_GED_AUDIT_RETENTION_CRON` | `0 50 3 * * *` | Cron expression for the deleted-document audit retention purge |

### Cleanup module (« Désherber »)

Disabled by default and strictly **read-only** on source files and GED records. See the [Cleanup guide](user/cleaning.en.md) ([FR](user/cleaning.fr.md)).

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_CLEANING_ENABLED` | `false` | Enable the `/cleanup` read-only analysis module |
| `SPECTRA_CLEANING_MAX_FOLDERS` | `20` | Maximum folders per scan |
| `SPECTRA_CLEANING_MAX_FILES` | `200000` | Maximum files per scan |
| `SPECTRA_CLEANING_MAX_EXTRACTION_SIZE_MB` | `50` | Maximum file size (MB) for text extraction |
| `SPECTRA_CLEANING_EXTRACTION_TIMEOUT_SECONDS` | `60` | Per-file text extraction timeout (seconds) |
| `SPECTRA_CLEANING_CONCURRENCY` | `2` | Worker concurrency for hashing and text extraction (stuck extractions are capped at twice this value) |
| `SPECTRA_CLEANING_SIMILARITY_THRESHOLD` | `0.85` | MinHash LSH Jaccard threshold for text near-copies |
| `SPECTRA_CLEANING_MIN_WORDS` | `50` | Minimum word count to participate in text near-copy detection |
| `SPECTRA_CLEANING_VERSION_SIMILARITY_THRESHOLD` | `0.50` | Minimum text similarity used when grouping version families |
| `SPECTRA_CLEANING_MAX_FAMILY_SIZE` | `30` | Maximum files grouped in a single version family |
| `SPECTRA_CLEANING_SCAN_RETENTION_DAYS` | `30` | Days before old scan results are purged (`0` = keep forever) |
| `SPECTRA_CLEANING_LLM_ASSIST_ENABLED` | `false` | Enable optional user-triggered LLM suggestions on ambiguous Cleanup cases only (advisory only; never auto-confirms) |
| `SPECTRA_CLEANING_LLM_ASSIST_MAX_PROMPT_CHARS` | `6000` | Maximum prompt size (characters) for differing passages sent to the LLM |
| `SPECTRA_CLEANING_LLM_ASSIST_CACHE_MAX_ENTRIES` | `2000` | Maximum in-memory cached LLM verdicts keyed by `(leftSha, rightSha, model, promptVersion)` |
| `SPECTRA_CLEANING_SP_VERSION_ALERT_THRESHOLD` | `100` | Flag SharePoint version-family files with at least this many native versions (`0` = disabled) |

Named local roots (`spectra.cleaning.roots[]`) and SharePoint Online connections (`spectra.cleaning.sharepoint.*`) are configured in `application.yml` (or a YAML override). `secret-env` and `certificate-env` always hold **environment variable names**, never raw secrets:

```yaml
spectra:
  cleaning:
    enabled: true
    roots:
      - path: /app/sources/shared
        label: Shared Drive
        display-path: \\fileserver\shared
    sharepoint:
      enabled: true
      concurrency: 2   # simultaneous Microsoft Graph calls (downloads for hashing, retention label reads)
      connections:
        - id: m365-prod
          label: Corporate SharePoint
          tenant-id: "00000000-0000-0000-0000-000000000000"
          client-id: "11111111-1111-1111-1111-111111111111"
          secret-env: SPECTRA_SP_PROD_SECRET
          sites:
            - url: https://contoso.sharepoint.com/sites/Corporate
              label: Corporate
```

### Evaluation & fine-tuning

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_EVALUATION_JUDGE_MODEL` | *(empty)* | Neutral judge model for LLM-as-a-judge scoring. Empty = the evaluated model judges itself (possible bias) |
| `SPECTRA_EVALUATION_MAX_COMPLETED_REPORTS` | `200` | Max COMPLETED evaluation reports kept (oldest evicted) |
| `SPECTRA_FINE_TUNING_DEFAULT_BASE_MODEL` | `phi3` | Default base model when a request names none (catalog alias or full HF repo) |
| `SPECTRA_FINE_TUNING_RUNNER` | `process` | Where training runs. `process` shells out to `scripts/train.sh` on the host; `http` delegates to the `spectra-trainer` service — the only option that works from a container, since the `spectra-api` image is a JRE with no Python |
| `SPECTRA_TRAINER_URL` | `http://trainer:8000` | Trainer service endpoint, used when the runner is `http` |

Setting the runner alone is not enough: the `trainer` compose profile has to be started too, or
submissions fail with *"training service unreachable"*. `./scripts/start.sh --trainer` sets both
together and is the recommended way in.

### Model Hub (llmfit)

| Environment variable | Default | Description |
|---|---|---|
| `LLMFIT_PATH` | `llmfit` | Path to the `llmfit` binary |
| `LLMFIT_MODELS_DIR` | `./data/models` | Target directory for downloaded models — must match the volume shared with llm-chat |
| `LLMFIT_CACHE_DIR` | `~/.llmfit` | llmfit download cache (inventoried by the storage report; safe duplicates purgeable) |
| `LLMFIT_INSTALL_RETENTION_DAYS` | `0` | Purge terminal installation jobs older than N days (0 = keep forever) |

### Network exposure & API authentication

| Environment variable | Default | Description |
|---|---|---|
| `SPECTRA_BIND_ADDR` | `127.0.0.1` | Host address the stack's ports are published on. The default reaches this machine only. Set to `0.0.0.0` for a deliberate multi-host deployment |
| `SPECTRA_UI_PORT` | `80` | Host port of the web UI. `8088` beside Kafka SQL Explorer and Kex-anHarness |
| `SPECTRA_API_PORT` | `8080` | Host port of the API (scripts, Swagger, `/mcp`). `8089` beside Kafka SQL Explorer, which owns 8080 |
| `SPECTRA_LLM_CHAT_PORT` | `8091` | Host port of the chat llama-server, diagnostics only. Not 8081: Kex-anHarness owns it |
| `SPECTRA_LLM_EMBED_PORT` | `8092` | Host port of the embedding llama-server, diagnostics only |
| `SPECTRA_API_KEY` | *(empty)* | Required in the `X-API-Key` header on every `/api/**` route when set. Empty = no authentication. `/actuator` is always exempt so health checks work without a key |
| `SPECTRA_MCP_ENABLED` | `false` | Serves a read-only MCP server on `/mcp` (Streamable HTTP, port 8080): `spectra_search`, `spectra_ask`, `spectra_list_documents`, `spectra_preview_document`, `spectra_read_document`, `spectra_status`. Requires `SPECTRA_API_KEY` — without a key `/mcp` answers 503 rather than exposing the corpus unauthenticated. The last 500 tool calls (tool, truncated arguments, outcome, duration) are readable on `GET /api/mcp/calls?limit=50` and timed as `spectra_mcp_calls_seconds{tool,outcome}`; they are kept in memory and lost on restart |
| `SPECTRA_MCP_CALLERS_JSON` | *(empty)* | Optional JSON map of caller names to distinct `key` values and allowed `collections`. When set, send the caller's key in `X-API-Key` on every MCP request. The instance key still protects the REST API and is required separately. |
| `SPECTRA_MCP_RATE_LIMIT_PER_MINUTE` / `SPECTRA_MCP_RATE_LIMIT_BURST` | `60` / `10` | Rate limit on MCP tool calls, one token bucket for the whole instance, including in scoped mode. A refused call says how long to wait and is journaled as `RATE_LIMITED`. `0` calls per minute turns the limit off |

Example caller configuration with placeholders for secrets

```json
{"analyst":{"key":"REPLACE_WITH_A_DISTINCT_SECRET","collections":["research"]}}
```

Search and answer passages provide a `documentId` when their indexed revision is known.
Pass it to `spectra_read_document`, optionally with `aroundChunk` or the returned
`nextCursor`. A removed or replaced revision may require a new search.
Collection grants cover search, answer, listing, document reading and GED preview.
Keep the instance key separate from MCP-only caller credentials.

Containers do **not** need the published ports to reach each other — they talk over the
Compose network using service names. Publishing exists only for host access: the browser on
port 80, scripts and Swagger on 8080, diagnostics for the rest. That is why loopback is the
default.

Setting `SPECTRA_BIND_ADDR=0.0.0.0` exposes the published ports, including llama-server
(8091 and 8092). Qdrant stays on the internal Compose network. For a separate Qdrant server, set
`SPECTRA_QDRANT_BASE_URL` and configure `SPECTRA_QDRANT_API_KEY` in the backend environment if required.

> Setting `SPECTRA_API_KEY` in `.env` is enough today. It was not always: `docker-compose.yml`
> did not pass the variable into the container, and Compose does not inject `.env` into
> containers — it only uses it to interpolate the Compose file. The key never reached
> `ApiKeyFilter`, which stayed on an empty string and let every request through.

---

## Health & Observability

```bash
# System status (LLM + Qdrant + optional services)
GET /api/status

# BM25 index stats
GET /api/status/fts
GET /api/status/fts?collection=spectra_documents

# Spring Boot health (used by Docker healthcheck)
GET /actuator/health
GET /actuator/health/readiness    # what the Compose healthcheck actually probes

# Prometheus metrics (HTTP + RAG latency histograms, tag application=spectrallm)
GET /actuator/prometheus

# Hardware profile and recommended llama-server params
GET /api/config/resources

# Personalization cycle metrics (approved comments, DPO pairs, fine-tuning jobs, eval scores)
GET /api/metrics/personalization

# OpenAPI spec
GET /api-docs
GET /swagger-ui.html
```

**`llmChat` health component** — `/actuator/health` reports whether the chat server is actually serving, with a `state` of `ready`, `loading` (server up, model still loading) or `unreachable`. It exists because the stack can be healthy end to end while llama-server is still loading a multi-gigabyte GGUF: `spectra-api` only waits for Qdrant, `frontend` only waits for `spectra-api`, and the LLM servers are deliberately independent. The UI already surfaced this through `ServiceHealthBanner`; this covers operators on the command line and monitoring.

It **never reports DOWN** — a model still loading is a normal startup state, not an outage, and a DOWN would flip the aggregate status that monitoring alerts on. It is also **not part of the `readiness` group**, which the Compose healthcheck probes and `frontend` gates on: putting the LLM there would make frontend startup wait for the model to load, reinstating the blocking dependency that removing `model-init` got rid of.

**Consistency metrics** — hourly reconciliation between H2, Qdrant and the BM25 index. Covers the default collection, every collection referenced by the GED, and the Kafka stream collection when enabled:

- `spectra.consistency.chroma.chunks`, `spectra.consistency.fts.chunks`, `spectra.consistency.db.chunks`, `spectra.consistency.fts_chroma_divergence` — default collection (legacy dashboards);
- `spectra.consistency.collection.chroma.chunks{collection=…}`, `spectra.consistency.collection.fts.chunks{collection=…}`, `spectra.consistency.collection.fts_chroma_divergence{collection=…}` — per collection.

---
