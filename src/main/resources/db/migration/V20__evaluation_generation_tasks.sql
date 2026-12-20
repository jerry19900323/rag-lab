CREATE TABLE rag_evaluation_generation_tasks (
    task_id CHAR(36) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    target_dataset_id CHAR(36) NOT NULL,
    institution_id CHAR(36) NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    task_name VARCHAR(160) NOT NULL,
    description VARCHAR(2000) NULL,
    status VARCHAR(24) NOT NULL,
    config_json JSON NOT NULL,
    source_snapshot_json JSON NOT NULL,
    model_snapshot_json JSON NOT NULL,
    result_summary_json JSON NOT NULL,
    total_chunks INT NOT NULL DEFAULT 0,
    completed_batches INT NOT NULL DEFAULT 0,
    generated_count INT NOT NULL DEFAULT 0,
    duplicate_count INT NOT NULL DEFAULT 0,
    invalid_count INT NOT NULL DEFAULT 0,
    failed_count INT NOT NULL DEFAULT 0,
    model_call_count INT NOT NULL DEFAULT 0,
    estimated_budget_tokens BIGINT NOT NULL DEFAULT 0,
    prompt_tokens BIGINT NULL,
    completion_tokens BIGINT NULL,
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    failure_reason VARCHAR(2000) NULL,
    owner_node VARCHAR(64) NULL,
    heartbeat_at DATETIME(6) NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (task_id),
    UNIQUE KEY uk_rag_eval_generation_idempotency (created_by, idempotency_key),
    KEY idx_rag_eval_generation_dataset (target_dataset_id, created_at),
    KEY idx_rag_eval_generation_institution_status (institution_id, status, updated_at),
    CONSTRAINT fk_rag_eval_generation_dataset FOREIGN KEY (target_dataset_id)
        REFERENCES rag_evaluation_datasets (dataset_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_generation_user FOREIGN KEY (created_by)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_generation_department FOREIGN KEY (institution_id)
        REFERENCES rag_departments (department_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_generation_status CHECK
        (status IN ('CREATED','QUEUED','RUNNING','PARTIAL','COMPLETED','FAILED','CANCELLING','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_generation_batches (
    batch_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    batch_index INT NOT NULL,
    source_refs_json JSON NOT NULL,
    status VARCHAR(24) NOT NULL,
    draft_ids_json JSON NOT NULL,
    diagnostics_json JSON NOT NULL,
    prompt_tokens BIGINT NULL,
    completion_tokens BIGINT NULL,
    duration_ms BIGINT NULL,
    error_code VARCHAR(80) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (batch_id),
    UNIQUE KEY uk_rag_eval_generation_batch (task_id, batch_index),
    KEY idx_rag_eval_generation_batch_status (task_id, status),
    CONSTRAINT fk_rag_eval_generation_batch_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_generation_tasks (task_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_generation_batch_status CHECK
        (status IN ('QUEUED','RUNNING','COMPLETED','FAILED','SKIPPED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
