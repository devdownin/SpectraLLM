# Cleanup Module (« Désherber »)

> Part of the [Argos suite](https://devdownin.github.io/Argos/) (`AS-RAG`): [Argos Portal](https://github.com/devdownin/Argos) · [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) · [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) · [Argos Architect](https://github.com/devdownin/myarchitect) · **Argos RAG**

The **Cleanup** page (`/cleanup`) analyzes local server folders and **SharePoint Online** document libraries to surface **exact copies**, **text near-copies**, and **old versions**, then produces an actionable review and export (`CSV`, `XLSX`, `archive.xlsx`).

> 🌍 Version française : **[cleaning.fr.md](cleaning.fr.md)**.

---

## Principles & Guarantees (V1)

- **100% read-only**: the module never deletes, moves, or modifies any source file. Only two actions, always confirmed by the user, update the GED: applying a version family and importing the completed Excel file. Every other decision remains a proposal until exported and applied manually by an operator or document owner.
- **Disabled by default**: opt in explicitly via `SPECTRA_CLEANING_ENABLED=true`.
- **Strict privacy**:
  - No raw document text is persisted in the database, logs, or exports (only SHA-256, QuickXorHash, Office content hashes, and MinHash signatures are stored).
  - No file paths or document contents are logged at `INFO` level in `fr.spectra.cleaning`.
  - Microsoft Entra ID credentials are never stored in clear text: configuration holds **environment variable names only** (`secret-env` / `certificate-env`).

---

## Enabling & Configuration

### 1. Local server folders

1. Enable the module (`SPECTRA_CLEANING_ENABLED=true`).
2. Allow local root directories via `SPECTRA_SOURCES_LOCAL_ROOTS` (shared with [synchronized data sources](data-sources.fr.md)). Symbolic links are never traversed.
3. Declare named roots in `application.yml` (or an override file) with a workstation `display-path` so exported spreadsheets contain directly openable locations:

```yaml
spectra:
  cleaning:
    enabled: true
    roots:
      - path: /app/sources/shared
        label: Shared Drive
        display-path: \\fileserver\shared
```

If `display-path` is missing, Spectra logs a startup warning and shows a notice before export, naming the affected folders. Locations are then full server paths, which cannot be opened from a workstation.

### 2. SharePoint Online (Microsoft Graph, read-only)

SharePoint Online access uses **OAuth2 client-credentials** against an Entra ID app scoped to selected sites (`Sites.Selected` read-only; never grant `Sites.Read.All` or `Files.Read.All`):

```yaml
spectra:
  cleaning:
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

#### Certificate authentication

Instead of a client secret, `certificate-env` names the variable pointing to a certificate and its private key. Spectra then signs a short-lived proof of identity; the key never leaves the server.

```bash
openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=spectra" \
  -keyout sharepoint.key -out sharepoint.crt
cat sharepoint.key sharepoint.crt > data/config/sharepoint.pem
```

1. Upload `sharepoint.crt` (never the key) to the Entra ID app, under **Certificates & secrets**.
2. Set the variable to the PEM path as seen by the server, or to the Base64-encoded PEM. With Docker: `SPECTRA_SP_CERTIFICATE=/app/data/config/sharepoint.pem`.
3. Leave the client secret empty: it takes precedence when set.

The key must be RSA, in PKCS#8 format and without a password. Restrict the file permissions to the container user. **Test connection** reports the cause when the certificate is expired, incomplete or unreadable. A renewed file is picked up without a restart.

### 3. With Docker Compose

The `docker-compose.cleaning.yml` overlay enables the module, mounts the folder to scan read-only, and loads the configuration above from a host file:

```bash
mkdir -p data/config data/sources
cp deploy/docker/cleaning.example.yml data/config/cleaning.yml
```

1. Edit `data/config/cleaning.yml`: named roots, then the SharePoint connection (`enabled: true`). The container user must be able to read the file (`chmod 644`).
2. In `.env`, set `SPECTRA_CLEANING_ENABLED=true` and, for SharePoint, the Entra ID client secret under the name given by `secret-env`: `SPECTRA_SP_SECRET=…`. For a second tenant, add its variable to the overlay.
3. Use `SPECTRA_SOURCES_HOST_DIR` and `SPECTRA_CLEANING_CONFIG_FILE` to pick another folder or file.
4. Start with `./scripts/start.sh --detach` (`scripts\start.bat --detach` on Windows).

`start` and `stop` add the overlay whenever the module is enabled and the configuration file exists; if the file is missing, `start` says so and runs without it.

After editing the file, run `docker restart spectra-api`. After editing `.env`, run `start` again.

Without the scripts:

```bash
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.cleaning.yml up -d --build
```

---

## User Workflow (`/cleanup`)

The UI guides users through 5 steps:

1. **Select folders**: pick one or more allowed local folders and/or SharePoint Online libraries (up to 20 folders and 200,000 files by default). Use **Test connection** to verify Entra ID / Microsoft Graph access before scanning.
2. **Scan**: track real-time progress via SSE in the **Task Center** and on the page: files found during inventory, volume compared during hashing, then a percentage for text comparison, the old-version search and plan preparation. Temporary files (`~$*`, `*.tmp`, `.DS_Store`, `Thumbs.db`), SharePoint shortcuts (`remoteItem`), and OneNote notebooks are skipped and counted.
3. **Review**:
   - **Exact copies**: matched via binary hash (`SHA-256` locally, `QuickXorHash` on SharePoint, cross-source local ↔ SharePoint matching) plus `SAME_OFFICE_CONTENT` for DOCX/XLSX/PPTX files whose XML payload matches after excluding metadata.
   - **Text near-copies**: bounded-size, timeout-guarded text extraction, normalization, **MinHash LSH** indexing (`similarity-threshold=0.85`), separating `SAME_TEXT` (same text in another format) from `DIFFERENT_VALUES` (templates/invoices with differing amounts or dates, protected).
   - **Old versions**: version-family grouping (version naming, dates, `supersedes` mentions, text similarity) and ordered classification (`VERSION_LATEST` / `VERSION_OLDER`).
   - **Yearly editions**: `Budget_2023` and `Budget_2024_final` are grouped when their texts are close. The order stays “probable”: each family is confirmed individually, since the previous year may have to be kept.
   - **Old documents**: in “To review”, the **Not modified for a long time** filter lists documents unchanged for 2, 3, 5 or 10 years. Tick them, or select the whole list, to add them to “To archive”. The date is the file's own: a recent copy can distort it.
   - **Corrections & undo**: set **preferred reference folders**, decide per group (`KEEP_THIS`, `KEEP_ALL`, `IGNORE_GROUP`), run **bulk actions** (asynchronous via SSE above 1,000 groups), and revert any correction or batch atomically (**Undo** button, `undoToken`). Undo also restores saved decisions; the last 20 corrections of each scan are stored in the database and can still be undone after a server restart.
4. **Export**:
   - **CSV** (with spreadsheet formula-injection neutralization) and **XLSX** group exports — including a distinct **Validated plan** (`scope=validated`, `plan-valide-YYYY-MM-DD.*`) containing only human-validated decisions (with indicative-actor and non-legal disclaimers).
   - **`archive.xlsx`** (streaming `SXSSFWorkbook`): the **To archive** tab, limited to the search and filters on screen (noted in the « À lire » sheet), with the exact location of each document, clickable **Open** links for SharePoint items, and a **Retention label** column.
5. **Report what was archived**: after moving the files with your own tools, fill in « Archivé le » (archived on) and, if useful, « Nouvel emplacement » (new location), then choose **Import completed Excel file**. A preview shows what happens to each row. Once confirmed, documents known to SpectraLLM become `ARCHIVED`: they are no longer used in answers or new datasets. The date and new location are kept in the document's audit trail. Rows are matched by SHA-256 fingerprint, so leave that column unchanged.

---

## Human Review Continuity (P2)

- **Cross-scan saved decisions (`cleaning_decisions`)**: decisions (`KEEP`, `REMOVE_PLANNED`, `IGNORE_GROUP`, `VERSION_OF`, `NOT_A_VERSION`) carry over automatically when both real path and SHA-256 are unchanged, even across different folder groups. If a file changed since the prior decision, it is flagged **Modified — review** (`NEEDS_REVIEW`) instead of reusing the stale decision. Use **More actions › Saved decisions** to search and delete them.
- **Confirmed version families & newer versions**: confirmed families carry over automatically; if a newer version appears, it is **proposed at the head of the family** without replacing the current version until explicitly confirmed.
- **On-demand text comparison**: **Compare text** extracts text on the fly, displays diff hunks, and never stores raw text.
- **Optional LLM assistance**: disabled by default (`SPECTRA_CLEANING_LLM_ASSIST_ENABLED=false`) and strictly limited to ambiguous cases (possible/unknown-order version families and unresolved near-copies — rejected on already-established families). Document excerpts are framed as untrusted data, every citation is verified server-side against the source text (any missing citation rejects the response), and results are displayed as **Model suggestion** (advisory only, never auto-confirming). The module remains 100% usable without an LLM.

---

## Built-in Safeguards

- **Last file protection**: it is impossible to mark every file in a group as `REMOVE_CANDIDATE`.
- **Synced OneDrive / SharePoint folders**: when a local folder is detected as synced with a scanned SharePoint site, `REMOVE_CANDIDATE` is blocked to prevent cascading cloud deletions.
- **M365 retention labels**: SharePoint files carrying an active retention label cannot be marked `REMOVE_CANDIDATE`. Labels are read in parallel before the plan is prepared (at most `concurrency` simultaneous calls); an unreadable label also blocks removal, to stay on the safe side.
- **Same safeguards for corrections**: choosing another reference, resetting to the rule, preferring a folder (bulk included) or carrying over a decision from a previous scan never reopens a blocked removal (hard link, synced folder, retention label): the copy stays **To review** with its reason.
- **SharePoint native versions**: for SharePoint files that belong to a version family, the module reads the version history (Microsoft Graph `/versions`, paging followed) and shows the version count and the size of **older versions**. This size is reported separately in the summary, the export (`Versions SharePoint`, `Volume anciennes versions SharePoint (octets)`, `Alerte versions`) and the « À lire » sheet of `archive.xlsx`; it is **not** added to the reclaimable volume, since it is managed through SharePoint version history or the library version limit. Above `SPECTRA_CLEANING_SP_VERSION_ALERT_THRESHOLD` versions (default 100, `0` = disabled) the file is flagged `TROP_DE_VERSIONS`. No version is ever deleted.
- **Mid-scan access revocation**: a Microsoft Graph `403` during a scan marks the affected folder in error and completes the scan as `PARTIAL` without losing already collected data.

---

## See also

- [Architecture › Cleanup module (FR)](../ARCHITECTURE.md#8-module--désherber-)
- `SPECTRA_CLEANING_*` variables and their defaults: the `spectra.cleaning` section of [`application.yml`](../../backend/src/main/resources/application.yml)
