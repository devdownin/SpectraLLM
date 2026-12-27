-- Schema Spectra — H2 (CREATE TABLE IF NOT EXISTS → idempotent)
-- Ce fichier est la source de vérité du schéma.
-- Modifier une entité JPA sans mettre à jour ce fichier provoque une erreur
-- au démarrage (ddl-auto: validate) — c'est voulu.
-- En développement local, utiliser le profil "dev" (ddl-auto: update) puis
-- reporter les changements ici avant de pousser.

CREATE TABLE IF NOT EXISTS ingested_files (
    sha256           VARCHAR(255)             NOT NULL,
    file_name        VARCHAR(255),
    format           VARCHAR(255),
    ingested_at      TIMESTAMP WITH TIME ZONE,
    chunks_created   INTEGER                  NOT NULL DEFAULT 0,
    lifecycle        VARCHAR(50),
    version          INTEGER                  NOT NULL DEFAULT 1,
    tags             TEXT,
    quality_score    DOUBLE PRECISION,
    collection_name  VARCHAR(255),
    archived_at      TIMESTAMP WITH TIME ZONE,
    categories             TEXT,
    category_scores        TEXT,
    classification_summary TEXT,
    classified_at          TIMESTAMP WITH TIME ZONE,
    classifier_model       VARCHAR(255),
    current_version  BOOLEAN,
    version_family   VARCHAR(255),
    effective_date   DATE,
    approval_status  VARCHAR(16),
    PRIMARY KEY (sha256)
);

-- Migration : bases créées avant l'ajout de archived_at (idempotent sous H2)
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP WITH TIME ZONE;

-- Reprise des ingestions partielles et des suppressions interrompues (H2, idempotent).
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS ingestion_complete BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS deletion_pending BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS deletion_actor VARCHAR(255);
CREATE INDEX IF NOT EXISTS idx_ingested_files_deletion_pending ON ingested_files(deletion_pending);

-- Migration : bases créées avant la classification automatique (R8, idempotent sous H2)
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS categories             TEXT;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS category_scores        TEXT;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS classification_summary TEXT;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS classified_at          TIMESTAMP WITH TIME ZONE;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS classifier_model       VARCHAR(255);

-- Signaux de classement (version en vigueur, date d'effet, approbation), idempotent sous H2.
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS current_version  BOOLEAN;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS version_family   VARCHAR(255);
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS effective_date   DATE;
ALTER TABLE ingested_files ADD COLUMN IF NOT EXISTS approval_status  VARCHAR(16);

CREATE TABLE IF NOT EXISTS ingestion_tasks (
    task_id              VARCHAR(255)             NOT NULL,
    status               VARCHAR(50),
    files                TEXT,
    chunks_created       INTEGER                  NOT NULL DEFAULT 0,
    chunks_expected      INTEGER                  NOT NULL DEFAULT 0,
    error                TEXT,
    created_at           TIMESTAMP WITH TIME ZONE,
    completed_at         TIMESTAMP WITH TIME ZONE,
    parser_used          VARCHAR(255),
    layout_aware_chunks  INTEGER                  NOT NULL DEFAULT 0,
    file_errors          TEXT,
    skipped_already_present TEXT,
    skipped_archived     TEXT,
    PRIMARY KEY (task_id)
);

-- Migration : bases créées avant l'ajout de chunks_expected (idempotent sous H2)
ALTER TABLE ingestion_tasks ADD COLUMN IF NOT EXISTS chunks_expected INTEGER NOT NULL DEFAULT 0;
-- Migration : bases créées avant l'ajout des erreurs par fichier (idempotent sous H2)
ALTER TABLE ingestion_tasks ADD COLUMN IF NOT EXISTS file_errors TEXT;
-- Migration : L1-5 distinction fichiers déjà présents vs archivés lors d'un réimport (idempotent sous H2)
ALTER TABLE ingestion_tasks ADD COLUMN IF NOT EXISTS skipped_already_present TEXT;
ALTER TABLE ingestion_tasks ADD COLUMN IF NOT EXISTS skipped_archived TEXT;

CREATE TABLE IF NOT EXISTS generation_tasks (
    task_id          VARCHAR(255) NOT NULL,
    status           VARCHAR(50),
    pairs_generated  INTEGER      NOT NULL DEFAULT 0,
    chunks_processed INTEGER      NOT NULL DEFAULT 0,
    total_chunks     INTEGER      NOT NULL DEFAULT 0,
    error            TEXT,
    created_at       TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (task_id)
);

-- Migration : bases créées avant l'ajout de created_at (idempotent sous H2)
ALTER TABLE generation_tasks ADD COLUMN IF NOT EXISTS created_at TIMESTAMP WITH TIME ZONE;

-- Tâches de génération DPO. Ajoutée avec le branchement de la persistance : les trois autres
-- familles de tâches asynchrones (ingestion, génération SFT, fine-tuning) survivaient déjà à un
-- redémarrage, celle-ci était la dernière à disparaître en silence.
CREATE TABLE IF NOT EXISTS dpo_tasks (
    task_id      VARCHAR(255) NOT NULL,
    status       VARCHAR(50),
    processed    INTEGER      NOT NULL DEFAULT 0,
    total        INTEGER      NOT NULL DEFAULT 0,
    error        TEXT,
    started_at   TIMESTAMP WITH TIME ZONE,
    completed_at TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (task_id)
);

CREATE TABLE IF NOT EXISTS article_comments (
    id               BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    document_sha256  VARCHAR(255)             NOT NULL,
    content          TEXT                     NOT NULL,
    author           VARCHAR(255),
    comment_type     VARCHAR(50)              NOT NULL,
    rating           VARCHAR(50)              NOT NULL,
    rag_context      TEXT,
    focus            TEXT,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at       TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE IF NOT EXISTS ged_audit_log (
    id               BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    document_sha256  VARCHAR(255)             NOT NULL,
    action           VARCHAR(50)              NOT NULL,
    actor            VARCHAR(255),
    timestamp        TIMESTAMP WITH TIME ZONE NOT NULL,
    details          TEXT
);

CREATE TABLE IF NOT EXISTS document_model_links (
    id               BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    document_sha256  VARCHAR(255) NOT NULL,
    model_name       VARCHAR(255) NOT NULL,
    link_type        VARCHAR(50)  NOT NULL,
    linked_at        TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_doc_model_link UNIQUE (document_sha256, model_name, link_type)
);

CREATE TABLE IF NOT EXISTS fine_tuning_jobs (
    job_id           VARCHAR(255) NOT NULL,
    status           VARCHAR(50),
    model_name       VARCHAR(255),
    base_model       VARCHAR(255),
    parameters       TEXT,
    dataset_size     INTEGER      NOT NULL DEFAULT 0,
    current_step     VARCHAR(255),
    current_epoch    DOUBLE PRECISION,
    total_epochs     INTEGER,
    loss             DOUBLE PRECISION,
    eval_loss        DOUBLE PRECISION,
    output_path      VARCHAR(255),
    -- LEGACY, plus mappée : le rapport de fine-tuning n'a jamais été écrit et le champ valait
    -- toujours NULL. La colonne est conservée — la supprimer est irréversible et sans bénéfice —
    -- mais plus aucun code ne la lit ni ne l'écrit.
    report_path      VARCHAR(255),
    error            TEXT,
    failed_phase     VARCHAR(50),
    evaluation_id    VARCHAR(64),
    created_at       TIMESTAMP WITH TIME ZONE,
    completed_at     TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (job_id)
);

-- Migration : bases créées avant le suivi de l'eval_loss (idempotent sous H2)
ALTER TABLE fine_tuning_jobs ADD COLUMN IF NOT EXISTS eval_loss DOUBLE PRECISION;

-- Migration : l'époque courante devient FRACTIONNAIRE (« epoch=0.33 »). En entier, elle valait 0
-- pendant toute la première époque et l'UI n'affichait alors aucune progression. Ré-exécuter cet
-- ALTER sur une colonne déjà DOUBLE est sans effet ; les valeurs entières existantes sont
-- préservées. Obligatoire ici : ddl-auto=validate refuserait un Double sur une colonne INTEGER.
ALTER TABLE fine_tuning_jobs ALTER COLUMN current_epoch SET DATA TYPE DOUBLE PRECISION;

-- Migration : phase atteinte à l'échec. Sans elle, un job FAILED ne dit pas OÙ il a échoué —
-- l'étape est écrasée par « Échoué » — et l'interface plaçait donc tous les échecs sur la
-- dernière étape du pipeline. Les jobs déjà en base restent à NULL : leur phase est perdue,
-- l'UI les traite comme avant.
ALTER TABLE fine_tuning_jobs ADD COLUMN IF NOT EXISTS failed_phase VARCHAR(50);

-- Migration : évaluation enchaînée après l'enregistrement du modèle. Un entraînement se terminait
-- sur un « COMPLETED » muet quant à la QUALITÉ obtenue, l'évaluation vivant sur un autre écran
-- sans rattachement au job. Les jobs déjà en base restent à NULL : ils n'ont pas été évalués.
ALTER TABLE fine_tuning_jobs ADD COLUMN IF NOT EXISTS evaluation_id VARCHAR(64);

-- Suivi persistant des installations Model Hub (llmfit download) : survit au redémarrage
-- de l'API pour un historique fiable et la réconciliation des téléchargements interrompus.
CREATE TABLE IF NOT EXISTS installation_jobs (
    job_id           VARCHAR(255) NOT NULL,
    status           VARCHAR(50),
    model_name       VARCHAR(255),
    quant            VARCHAR(64),
    auto_activate    BOOLEAN      NOT NULL DEFAULT FALSE,
    progress         INTEGER      NOT NULL DEFAULT 0,
    current_step     VARCHAR(255),
    output_path      VARCHAR(255),
    previous_active_model VARCHAR(255),
    error            TEXT,
    created_at       TIMESTAMP WITH TIME ZONE,
    completed_at     TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (job_id)
);

-- Migration : bases créées avant l'ajout du modèle actif précédent (idempotent sous H2).
ALTER TABLE installation_jobs ADD COLUMN IF NOT EXISTS previous_active_model VARCHAR(255);

-- Ingestion streaming Kafka : état par identité métier (données vivantes).
CREATE TABLE IF NOT EXISTS kafka_stream_source (
    source_key       VARCHAR(512) NOT NULL,
    collection       VARCHAR(255),
    content_hash     VARCHAR(64),
    chunk_count      INTEGER      NOT NULL DEFAULT 0,
    version          BIGINT       NOT NULL DEFAULT 0,
    first_seen_at    TIMESTAMP WITH TIME ZONE,
    last_updated_at  TIMESTAMP WITH TIME ZONE,
    last_offset_ref  VARCHAR(512),
    PRIMARY KEY (source_key)
);

-- Durable publication mode: legacy unversioned chunks stop being visible after first versioned publish.
ALTER TABLE kafka_stream_source ADD COLUMN IF NOT EXISTS versioned_publication BOOLEAN NOT NULL DEFAULT FALSE;

-- Index de performance (ddl-auto: validate ne crée pas les index déclarés via @Index ;
-- ils doivent donc être créés ici, source de vérité du schéma). Idempotents.
CREATE INDEX IF NOT EXISTS idx_kafka_stream_updated_at    ON kafka_stream_source(last_updated_at);
CREATE INDEX IF NOT EXISTS idx_kafka_stream_collection    ON kafka_stream_source(collection);
CREATE INDEX IF NOT EXISTS idx_ingested_files_lifecycle   ON ingested_files(lifecycle);
CREATE INDEX IF NOT EXISTS idx_ingested_files_ingested_at ON ingested_files(ingested_at);
CREATE INDEX IF NOT EXISTS idx_ingested_files_collection  ON ingested_files(collection_name);
CREATE INDEX IF NOT EXISTS idx_ingested_files_classified   ON ingested_files(classified_at);
CREATE INDEX IF NOT EXISTS idx_ged_audit_sha256           ON ged_audit_log(document_sha256);
CREATE INDEX IF NOT EXISTS idx_ged_audit_timestamp        ON ged_audit_log(timestamp);
CREATE INDEX IF NOT EXISTS idx_ged_audit_action_ts        ON ged_audit_log(action, timestamp, id);
CREATE INDEX IF NOT EXISTS idx_doc_model_sha256           ON document_model_links(document_sha256);
CREATE INDEX IF NOT EXISTS idx_doc_model_name             ON document_model_links(model_name);

-- Persistent connector instances and per-document checkpoints. No credentials are stored here.
CREATE TABLE IF NOT EXISTS source_instances (
    id VARCHAR(255) PRIMARY KEY,
    lock_version BIGINT NOT NULL DEFAULT 0,
    name VARCHAR(255), type VARCHAR(255), collection_name VARCHAR(255),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    interval_minutes INTEGER NOT NULL DEFAULT 0,
    config_json TEXT, status VARCHAR(255),
    last_success_at TIMESTAMP WITH TIME ZONE,
    next_sync_at TIMESTAMP WITH TIME ZONE,
    last_error VARCHAR(1000)
);
CREATE TABLE IF NOT EXISTS source_documents (
    id VARCHAR(64) PRIMARY KEY,
    source_id VARCHAR(255) NOT NULL REFERENCES source_instances(id),
    external_id VARCHAR(2048), title VARCHAR(512), source_url VARCHAR(2048),
    revision VARCHAR(128), fingerprint VARCHAR(64),
    indexed_at TIMESTAMP WITH TIME ZONE, last_seen_at TIMESTAMP WITH TIME ZONE,
    seen_run VARCHAR(255), status VARCHAR(255), error VARCHAR(1000),
    argos_component_id VARCHAR(128), argos_doc_type VARCHAR(32), argos_commit_sha VARCHAR(128)
);
ALTER TABLE source_documents ADD COLUMN IF NOT EXISTS argos_component_id VARCHAR(128);
ALTER TABLE source_documents ADD COLUMN IF NOT EXISTS argos_doc_type VARCHAR(32);
ALTER TABLE source_documents ADD COLUMN IF NOT EXISTS argos_commit_sha VARCHAR(128);
CREATE INDEX IF NOT EXISTS idx_source_docs_instance ON source_documents(source_id);
CREATE INDEX IF NOT EXISTS idx_source_docs_argos_comp ON source_documents(argos_component_id);
CREATE TABLE IF NOT EXISTS source_runs (
    id VARCHAR(255) PRIMARY KEY,
    source_id VARCHAR(255) NOT NULL REFERENCES source_instances(id),
    status VARCHAR(255), scanned INTEGER NOT NULL DEFAULT 0,
    indexed INTEGER NOT NULL DEFAULT 0, unchanged INTEGER NOT NULL DEFAULT 0,
    deleted INTEGER NOT NULL DEFAULT 0, failed INTEGER NOT NULL DEFAULT 0,
    started_at TIMESTAMP WITH TIME ZONE, completed_at TIMESTAMP WITH TIME ZONE,
    error VARCHAR(1000)
);
CREATE INDEX IF NOT EXISTS idx_source_runs_instance ON source_runs(source_id, started_at);

-- Durable connector hand-off. Published document checkpoints remain separate from pending bytes.
ALTER TABLE source_runs ADD COLUMN IF NOT EXISTS discovery_finished BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE source_runs ADD COLUMN IF NOT EXISTS discovery_complete BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE IF NOT EXISTS source_index_jobs (
    id VARCHAR(64) PRIMARY KEY,
    source_id VARCHAR(255) NOT NULL REFERENCES source_instances(id),
    run_id VARCHAR(255) NOT NULL REFERENCES source_runs(id),
    filename TEXT, revision VARCHAR(128), fingerprint VARCHAR(64),
    metadata_json TEXT, content BYTEA, queued_at TIMESTAMP WITH TIME ZONE NOT NULL,
    tombstone BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS idx_source_index_jobs_run ON source_index_jobs(source_id, run_id, id);

-- Module Désherber (Lot 2 — §4.10) : analyses de doublons en lecture seule.
CREATE TABLE IF NOT EXISTS cleaning_scans (
    id                VARCHAR(64)              PRIMARY KEY,
    label             VARCHAR(255),
    config_json       TEXT,
    algorithm_version VARCHAR(64),
    status            VARCHAR(32)              NOT NULL,
    phase             VARCHAR(32),
    files_seen        BIGINT                   NOT NULL DEFAULT 0,
    files_failed      BIGINT                   NOT NULL DEFAULT 0,
    bytes_seen        BIGINT                   NOT NULL DEFAULT 0,
    phase_done        BIGINT                   NOT NULL DEFAULT 0,
    phase_total       BIGINT,
    summary_json      TEXT,
    error             VARCHAR(1000),
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at      TIMESTAMP WITH TIME ZONE
);

CREATE TABLE IF NOT EXISTS cleaning_scan_folders (
    id             BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    scan_id        VARCHAR(64)   NOT NULL REFERENCES cleaning_scans(id),
    source_type    VARCHAR(16)   NOT NULL DEFAULT 'LOCAL',
    folder_path    VARCHAR(2048) NOT NULL,
    label          VARCHAR(255),
    position       INTEGER       NOT NULL DEFAULT 0,
    preferred_rank INTEGER,
    status         VARCHAR(32),
    error          VARCHAR(1000),
    files_seen     BIGINT        NOT NULL DEFAULT 0,
    bytes_seen     BIGINT        NOT NULL DEFAULT 0,
    connection_id  VARCHAR(128),
    drive_id       VARCHAR(255),
    item_id        VARCHAR(255),
    delta_token    TEXT
);

-- Migration idempotente Lot 3 sur cleaning_scan_folders
ALTER TABLE cleaning_scan_folders ADD COLUMN IF NOT EXISTS connection_id VARCHAR(128);
ALTER TABLE cleaning_scan_folders ADD COLUMN IF NOT EXISTS drive_id VARCHAR(255);
ALTER TABLE cleaning_scan_folders ADD COLUMN IF NOT EXISTS item_id VARCHAR(255);
ALTER TABLE cleaning_scan_folders ADD COLUMN IF NOT EXISTS delta_token TEXT;

CREATE TABLE IF NOT EXISTS cleaning_files (
    id                BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    scan_id           VARCHAR(64)   NOT NULL REFERENCES cleaning_scans(id),
    folder_id         BIGINT        NOT NULL REFERENCES cleaning_scan_folders(id),
    relative_path     VARCHAR(4096) NOT NULL,
    real_path         VARCHAR(4096),
    file_name_lower   VARCHAR(512),
    relative_path_lower VARCHAR(4096),
    extension         VARCHAR(64),
    size_bytes        BIGINT        NOT NULL DEFAULT 0,
    modified_at       TIMESTAMP WITH TIME ZONE,
    file_key          VARCHAR(255),
    sha256            VARCHAR(64),
    text_hash         VARCHAR(64),
    values_hash       VARCHAR(64),
    minhash           VARBINARY(512),
    issue             VARCHAR(64),
    suggestion        VARCHAR(32),
    reason            VARCHAR(255),
    reference_file_id BIGINT,
    choice_source     VARCHAR(16),
    ged_known         BOOLEAN       NOT NULL DEFAULT FALSE,
    ged_lifecycle     VARCHAR(32),
    group_size        INTEGER       NOT NULL DEFAULT 0,
    reclaimable_bytes BIGINT        NOT NULL DEFAULT 0,
    name_key          VARCHAR(512),
    shingle_count     INTEGER,
    version_signals_json TEXT,
    external_id       VARCHAR(512),
    quick_xor_hash    VARCHAR(64),
    office_content_hash VARCHAR(64),
    web_url           VARCHAR(2048),
    etag              VARCHAR(255),
    retention_label   VARCHAR(255),
    native_version_count INTEGER,
    native_versions_bytes BIGINT,
    decision_status   VARCHAR(32),
    decision_actor    VARCHAR(128)
);

-- Migration idempotente Lot 6, Lot 3 & P2 sur cleaning_files
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS name_key VARCHAR(512);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS shingle_count INTEGER;
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS version_signals_json TEXT;
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS external_id VARCHAR(512);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS quick_xor_hash VARCHAR(64);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS office_content_hash VARCHAR(64);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS web_url VARCHAR(2048);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS etag VARCHAR(255);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS retention_label VARCHAR(255);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS native_version_count INTEGER;
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS native_versions_bytes BIGINT;
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS decision_status VARCHAR(32);
ALTER TABLE cleaning_files ADD COLUMN IF NOT EXISTS decision_actor VARCHAR(128);

CREATE INDEX IF NOT EXISTS idx_cleaning_folders_scan      ON cleaning_scan_folders(scan_id, position);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_sha    ON cleaning_files(scan_id, sha256);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_text   ON cleaning_files(scan_id, text_hash);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_sugg   ON cleaning_files(scan_id, suggestion);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_folder ON cleaning_files(scan_id, folder_id);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_name   ON cleaning_files(scan_id, file_name_lower);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_reclaim ON cleaning_files(scan_id, reclaimable_bytes DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_realpath    ON cleaning_files(real_path);

-- Module Désherber (Lot 5 — §4.10) : relations même texte / contenu Office / copies proches.
CREATE TABLE IF NOT EXISTS cleaning_relations (
    id                BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    scan_id           VARCHAR(64)      NOT NULL REFERENCES cleaning_scans(id),
    reference_file_id BIGINT           NOT NULL REFERENCES cleaning_files(id),
    file_id           BIGINT           NOT NULL REFERENCES cleaning_files(id),
    relation_type     VARCHAR(32)      NOT NULL,
    score             DOUBLE PRECISION NOT NULL,
    different_values  BOOLEAN          NOT NULL DEFAULT FALSE
);

CREATE INDEX IF NOT EXISTS idx_cleaning_relations_scan_type ON cleaning_relations(scan_id, relation_type, different_values DESC, score DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_cleaning_relations_scan_ref  ON cleaning_relations(scan_id, reference_file_id);
CREATE INDEX IF NOT EXISTS idx_cleaning_relations_scan_file ON cleaning_relations(scan_id, file_id);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_namekey  ON cleaning_files(scan_id, name_key);

-- Module Désherber (Lot 6 — §4.15.5) : familles d'anciennes versions et membres.
CREATE TABLE IF NOT EXISTS cleaning_version_families (
    id                 BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    scan_id            VARCHAR(64)  NOT NULL REFERENCES cleaning_scans(id),
    label              VARCHAR(512) NOT NULL,
    membership         VARCHAR(32)  NOT NULL,
    order_status       VARCHAR(32)  NOT NULL,
    user_status        VARCHAR(32)  NOT NULL DEFAULT 'PENDING',
    has_ged_old        BOOLEAN      NOT NULL DEFAULT FALSE,
    ged_alert_priority BOOLEAN      NOT NULL DEFAULT FALSE,
    member_count       INTEGER      NOT NULL DEFAULT 0,
    contradiction_note VARCHAR(1000),
    proposed_new_current_file_id BIGINT
);

ALTER TABLE cleaning_version_families ADD COLUMN IF NOT EXISTS proposed_new_current_file_id BIGINT;

CREATE TABLE IF NOT EXISTS cleaning_version_members (
    id            BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    family_id     BIGINT      NOT NULL REFERENCES cleaning_version_families(id),
    scan_id       VARCHAR(64) NOT NULL REFERENCES cleaning_scans(id),
    file_id       BIGINT      NOT NULL REFERENCES cleaning_files(id),
    version_rank  INTEGER,
    role          VARCHAR(32) NOT NULL,
    evidence_json TEXT,
    choice_source VARCHAR(16) NOT NULL DEFAULT 'RULE'
);

CREATE INDEX IF NOT EXISTS idx_cleaning_vf_scan        ON cleaning_version_families(scan_id, has_ged_old DESC, id ASC);
CREATE INDEX IF NOT EXISTS idx_cleaning_vm_family      ON cleaning_version_members(family_id, version_rank ASC, id ASC);
CREATE INDEX IF NOT EXISTS idx_cleaning_vm_scan_file   ON cleaning_version_members(scan_id, file_id);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_ext ON cleaning_files(scan_id, external_id);
-- Réutilisation des empreintes SharePoint d'une analyse à l'autre (recherche par external_id seul).
CREATE INDEX IF NOT EXISTS idx_cleaning_files_external ON cleaning_files(external_id);
CREATE INDEX IF NOT EXISTS idx_cleaning_files_scan_office ON cleaning_files(scan_id, office_content_hash);

-- Module Désherber (P2 — §6) : décisions humaines conservées d'un scan à l'autre (7e table).
-- Aucune clé étrangère vers cleaning_scans : supprimer un ancien scan conserve les décisions.
CREATE TABLE IF NOT EXISTS cleaning_decisions (
    id               BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    sha256           VARCHAR(64)   NOT NULL,
    real_path        VARCHAR(4096) NOT NULL,
    decision         VARCHAR(32)   NOT NULL,
    target_sha256    VARCHAR(64),
    target_real_path VARCHAR(4096),
    family_label     VARCHAR(512),
    reason           VARCHAR(500),
    actor            VARCHAR(128)  NOT NULL DEFAULT 'api',
    decided_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    source_scan_id   VARCHAR(64)
);

CREATE INDEX IF NOT EXISTS idx_cleaning_decisions_path ON cleaning_decisions(real_path);
CREATE INDEX IF NOT EXISTS idx_cleaning_decisions_sha  ON cleaning_decisions(sha256);
CREATE INDEX IF NOT EXISTS idx_cleaning_decisions_type ON cleaning_decisions(decision, decided_at DESC);

-- Pile d'annulation des corrections (Lot 4) : conservée en base pour survivre à un redémarrage.
CREATE TABLE IF NOT EXISTS cleaning_undo (
    token      VARCHAR(36)              PRIMARY KEY,
    scan_id    VARCHAR(64)              NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    payload    CLOB                     NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_cleaning_undo_scan ON cleaning_undo(scan_id, created_at DESC);

-- Lignage versionné des modèles GGUF produits par fine-tuning (Vague 4)
CREATE TABLE IF NOT EXISTS model_lineage (
    id                      VARCHAR(64)              PRIMARY KEY,
    model_name              VARCHAR(255)             NOT NULL,
    version                 INTEGER                  NOT NULL,
    job_id                  VARCHAR(64),
    base_model              VARCHAR(255),
    base_hf_repo            VARCHAR(255),
    gguf_path               VARCHAR(1024),
    gguf_sha256             VARCHAR(64),
    gguf_size_bytes         BIGINT,
    quantization            VARCHAR(32),
    dataset_path            VARCHAR(1024),
    dataset_sha256          VARCHAR(64),
    dataset_size            INTEGER                  NOT NULL DEFAULT 0,
    corpus_document_count   INTEGER                  NOT NULL DEFAULT 0,
    corpus_documents_json   TEXT,
    hyperparameters_json    TEXT,
    training_loss           DOUBLE PRECISION,
    eval_loss               DOUBLE PRECISION,
    evaluation_id           VARCHAR(64),
    evaluation_score        DOUBLE PRECISION,
    evaluation_scores_json  TEXT,
    created_at              TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_model_lineage_name_ver ON model_lineage(model_name, version);
CREATE INDEX IF NOT EXISTS idx_model_lineage_job      ON model_lineage(job_id);
