CREATE TABLE rag_evaluation_tasks (
    task_id CHAR(36) NOT NULL,
    task_name VARCHAR(160) NOT NULL,
    description VARCHAR(2000) NOT NULL DEFAULT '',
    dataset_id CHAR(36) NOT NULL,
    dataset_name_snapshot VARCHAR(160) NOT NULL,
    dataset_revision BIGINT UNSIGNED NOT NULL,
    institution_id CHAR(36) NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    status VARCHAR(32) NOT NULL,
    question_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO',
    evidence_mode VARCHAR(16) NOT NULL,
    scoring_mode VARCHAR(24) NOT NULL DEFAULT 'RULE_BASED',
    concurrency INT UNSIGNED NOT NULL DEFAULT 1,
    total_cases INT UNSIGNED NOT NULL,
    total_turns INT UNSIGNED NOT NULL,
    total_scored_turns INT UNSIGNED NOT NULL,
    completed_cases INT UNSIGNED NOT NULL DEFAULT 0,
    completed_turns INT UNSIGNED NOT NULL DEFAULT 0,
    passed_count INT UNSIGNED NOT NULL DEFAULT 0,
    failed_count INT UNSIGNED NOT NULL DEFAULT 0,
    review_required_count INT UNSIGNED NOT NULL DEFAULT 0,
    error_count INT UNSIGNED NOT NULL DEFAULT 0,
    cancelled_count INT UNSIGNED NOT NULL DEFAULT 0,
    skipped_count INT UNSIGNED NOT NULL DEFAULT 0,
    snapshot_json JSON NOT NULL,
    owner_node VARCHAR(100) NOT NULL,
    version BIGINT UNSIGNED NOT NULL DEFAULT 0,
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    failure_reason VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (task_id),
    KEY idx_rag_eval_task_owner (institution_id, created_by, created_at),
    KEY idx_rag_eval_task_status (status, created_at),
    KEY idx_rag_eval_task_dataset (dataset_id, created_at),
    CONSTRAINT fk_rag_eval_task_owner FOREIGN KEY (created_by)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_task_institution FOREIGN KEY (institution_id)
        REFERENCES rag_departments (department_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_task_status CHECK (status IN
        ('CREATED','QUEUED','RUNNING','CANCELLING','CANCELLED','COMPLETED','COMPLETED_WITH_ERRORS','FAILED')),
    CONSTRAINT chk_rag_eval_task_mode CHECK (question_mode IN ('AUTO','CHAT','GENERAL','DOCUMENT','HYBRID','UNCERTAIN')),
    CONSTRAINT chk_rag_eval_task_evidence CHECK (evidence_mode IN ('DIRECT','REVIEWED')),
    CONSTRAINT chk_rag_eval_task_scoring CHECK (scoring_mode='RULE_BASED'),
    CONSTRAINT chk_rag_eval_task_concurrency CHECK (concurrency >= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_task_capacity_lock (
    capacity_id TINYINT UNSIGNED NOT NULL,
    PRIMARY KEY (capacity_id),
    CONSTRAINT chk_rag_eval_task_capacity_singleton CHECK (capacity_id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO rag_evaluation_task_capacity_lock (capacity_id) VALUES (1);

CREATE TABLE rag_evaluation_case_snapshots (
    case_snapshot_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    original_case_id CHAR(36) NOT NULL,
    case_code VARCHAR(100) NOT NULL,
    name VARCHAR(200) NOT NULL,
    difficulty VARCHAR(16) NOT NULL,
    tags_json JSON NOT NULL,
    sort_order INT NOT NULL,
    turn_count INT UNSIGNED NOT NULL,
    snapshot_version INT UNSIGNED NOT NULL DEFAULT 1,
    snapshot_json JSON NOT NULL,
    PRIMARY KEY (case_snapshot_id),
    UNIQUE KEY uk_rag_eval_case_snapshot_task_code (task_id, case_code),
    KEY idx_rag_eval_case_snapshot_task (task_id, sort_order, case_code),
    CONSTRAINT fk_rag_eval_case_snapshot_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_turn_snapshots (
    turn_snapshot_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    case_snapshot_id CHAR(36) NOT NULL,
    original_turn_id CHAR(36) NOT NULL,
    turn_index INT UNSIGNED NOT NULL,
    evaluation_enabled BOOLEAN NOT NULL,
    snapshot_json JSON NOT NULL,
    PRIMARY KEY (turn_snapshot_id),
    UNIQUE KEY uk_rag_eval_turn_snapshot (case_snapshot_id, turn_index),
    KEY idx_rag_eval_turn_snapshot_task (task_id, case_snapshot_id, turn_index),
    CONSTRAINT fk_rag_eval_turn_snapshot_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_turn_snapshot_case FOREIGN KEY (case_snapshot_id)
        REFERENCES rag_evaluation_case_snapshots (case_snapshot_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_case_results (
    case_result_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    case_snapshot_id CHAR(36) NOT NULL,
    status VARCHAR(24) NOT NULL,
    evaluation_conversation_id CHAR(36) NULL,
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    duration_ms BIGINT UNSIGNED NULL,
    completed_turns INT UNSIGNED NOT NULL DEFAULT 0,
    result_status VARCHAR(24) NULL,
    error_code VARCHAR(80) NULL,
    error_message VARCHAR(1000) NULL,
    PRIMARY KEY (case_result_id),
    UNIQUE KEY uk_rag_eval_case_result_task_snapshot (task_id, case_snapshot_id),
    KEY idx_rag_eval_case_result_task_status (task_id, status),
    CONSTRAINT fk_rag_eval_case_result_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_case_result_snapshot FOREIGN KEY (case_snapshot_id)
        REFERENCES rag_evaluation_case_snapshots (case_snapshot_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_case_result_status CHECK (status IN ('QUEUED','RUNNING','COMPLETED','ERROR','CANCELLED','SKIPPED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_turn_results (
    turn_result_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    case_result_id CHAR(36) NOT NULL,
    turn_snapshot_id CHAR(36) NOT NULL,
    turn_index INT UNSIGNED NOT NULL,
    request_id CHAR(36) NULL,
    execution_status VARCHAR(24) NOT NULL,
    actual_answer MEDIUMTEXT NULL,
    actual_route VARCHAR(16) NULL,
    actual_answer_behavior VARCHAR(16) NULL,
    evidence_status VARCHAR(32) NULL,
    actual_retrieved_sources_json JSON NULL,
    actual_context_sources_json JSON NULL,
    actual_cited_sources_json JSON NULL,
    scoring_status VARCHAR(24) NOT NULL,
    scoring_details_json JSON NOT NULL,
    rule_score DECIMAL(6,2) NULL,
    duration_ms BIGINT UNSIGNED NULL,
    first_token_ms BIGINT NULL,
    prompt_tokens BIGINT UNSIGNED NULL,
    completion_tokens BIGINT UNSIGNED NULL,
    total_tokens BIGINT UNSIGNED NULL,
    model_call_count INT UNSIGNED NULL,
    trace_summary_json JSON NOT NULL,
    error_code VARCHAR(80) NULL,
    error_message VARCHAR(1000) NULL,
    started_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (turn_result_id),
    UNIQUE KEY uk_rag_eval_turn_result_task_snapshot (task_id, turn_snapshot_id),
    KEY idx_rag_eval_turn_result_task_status (task_id, scoring_status, execution_status),
    KEY idx_rag_eval_turn_result_case (case_result_id, turn_index),
    CONSTRAINT fk_rag_eval_turn_result_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_turn_result_case FOREIGN KEY (case_result_id)
        REFERENCES rag_evaluation_case_results (case_result_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_turn_result_snapshot FOREIGN KEY (turn_snapshot_id)
        REFERENCES rag_evaluation_turn_snapshots (turn_snapshot_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_turn_execution CHECK (execution_status IN ('SUCCESS','ERROR','SKIPPED','CANCELLED')),
    CONSTRAINT chk_rag_eval_turn_scoring CHECK (scoring_status IN ('PASS','FAIL','REVIEW_REQUIRED','ERROR','SKIPPED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_reviews (
    review_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    turn_result_id CHAR(36) NOT NULL,
    reviewer_id BIGINT UNSIGNED NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    notes VARCHAR(4000) NOT NULL DEFAULT '',
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (review_id),
    KEY idx_rag_eval_review_turn (turn_result_id, created_at),
    KEY idx_rag_eval_review_task (task_id, created_at),
    CONSTRAINT fk_rag_eval_review_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_review_turn FOREIGN KEY (turn_result_id)
        REFERENCES rag_evaluation_turn_results (turn_result_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_review_user FOREIGN KEY (reviewer_id)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_review_outcome CHECK (outcome IN ('PASS','FAIL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
