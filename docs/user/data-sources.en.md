# Synchronized Data Sources

> Part of the [ARGOS suite](https://devdownin.github.io/Argos/) (`AS-RAG`): [Argos Portal](https://github.com/devdownin/Argos) · [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) · [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) · [Argos Architect](https://github.com/devdownin/myarchitect) · **Argos RAG** · [Argos Pocket](https://github.com/devdownin/kex-pocket)

The **Data → Connectors** (`/sources`) page feeds the RAG corpus from a server folder, an S3/MinIO bucket, a website/sitemap, or a SharePoint Online library. One-off file and URL uploads remain available under **Ingestion**.

## Connecting a Source

1. Choose **Local folder**, **S3 / MinIO**, **Website / sitemap**, or **SharePoint Online**.
2. Name the source, select the target collection (3–63 alphanumeric characters, hyphens, or underscores), and define its scope.
3. Configure the schedule (manual, or at least every 5 minutes), file extensions, exclusion globs, and limits.
4. Test the connection, review the summary, and save. Trigger the first run manually with **Synchronize**; scheduled sources also start at their next interval.

Each source detail page displays indexed documents, last sync timestamps, errors, and the 20 most recent runs. Clicking a `source://…` citation in the Playground opens this page. Cancel an active run before editing, pausing, or deleting its source.

## Local Folder

The path is evaluated on the **Argos RAG server**, not on the browser host. In containers, mount documents read-only. Administrators allowlist roots via `SPECTRA_SOURCES_LOCAL_ROOTS` (comma-separated, default `/app/sources`). Real paths are verified and symbolic links are not traversed.

```bash
mkdir -p data/sources
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.sources.yml up -d --build
```

Drop files in `data/sources` and point the wizard to `/app/sources` (use `SPECTRA_SOURCES_HOST_DIR` for another host folder). Depth `0` reads only top-level files; depth `2` traverses two subfolder levels.

## S3-Compatible & MinIO

Provide the bucket, optional prefix, and region (default `us-east-1`). Leave endpoint empty for AWS; a MinIO endpoint such as `http://minio:9000` uses path-style addressing and must include origin only.

Authentication fields accept server **environment variable names**, never raw secrets (`SPECTRA_S3_ACCESS_KEY`, `SPECTRA_S3_SECRET_KEY`, optional `SPECTRA_S3_SESSION_TOKEN`; leave blank for the default AWS credential chain). Private endpoints must be explicitly allowlisted by exact hostname in `SPECTRA_SOURCES_ALLOWED_HOSTS` (e.g., `minio`).

## Website & Sitemap

Provide a start URL and, when available, an XML sitemap URL on the same origin. Crawling stays under the starting path (`/docs` includes `/docs/guide`, never `/admin`). The connector honors `robots.txt` (`SpectraBot`) as well as HTML `noindex`/`nofollow` directives, never follows redirects, and blocks private hosts unless listed in `SPECTRA_SOURCES_ALLOWED_HOSTS`.

## SharePoint Online

Read-only connector using Microsoft Graph and Entra ID (`Sites.Selected`) permissions configured on the server; never modifies or deletes source documents.

## Synchronization Guarantees

| Scenario | Behavior |
|---|---|
| Unchanged document | Checkpoint avoids recomputing embeddings after verifying content hash. |
| Modified content or provenance | New version is prepared in both vector and lexical indexes, published, and the prior version removed. |
| Server restart | Active run becomes Interrupted; completed per-document checkpoints persist on resume. |
| Single document failure | Previous published version remains searchable; error is surfaced on the source detail view. |
| Incomplete discovery or limit reached | Partial/failed result — missing documents are **never** deleted by reconciliation. |
| Complete error-free discovery | Removed or newly excluded documents are purged from both indexes. |
| HTTP 404/410 on known web document | Confirmed removal; 403/429/5xx are never treated as deletions. |
| Deleting a source | Removes indexed chunks, history, and configuration; original source files are never touched. |

Default limits: `1,000` documents, `25 MiB` per file, depth `2` (caps: `10,000`, `50 MiB`, depth `8`). Supported formats: PDF, DOC/DOCX, HTML, Markdown, TXT, CSV, JSON, XML, and Avro. Concurrency is bounded by `SPECTRA_SOURCES_MAX_CONCURRENT` (default 2).

## Corpus Access

Synchronized connectors populate the shared **Argos RAG** corpus and do not synchronize per-user ACLs from filesystems, S3, or SharePoint. Configure `SPECTRA_API_KEY` to protect all endpoints.

## API

| Endpoint | Purpose |
|---|---|
| `GET /api/sources/catalog` | Connector catalog |
| `GET/POST /api/sources` | List / create source instances |
| `GET/PUT/DELETE /api/sources/{id}` | Read / update / delete a source |
| `POST /api/sources/test` · `POST /api/sources/{id}/test` | Test configuration or saved source |
| `POST /api/sources/{id}/sync` · `POST /api/sources/{id}/cancel` | Start (202) or cancel a sync run |
| `GET /api/sources/{id}/runs` | Latest 20 runs |
| `GET /api/sources/{id}/documents?page=0&size=25` | Paginated indexed documents |
| `GET /api/sources/{id}/documents/{documentId}` · `/preview` | Provenance & bounded preview |
| `GET /api/sources/argos-freshness` | Pure-SQL ARGOS `argos-rag-doc/v1` freshness inventory |
