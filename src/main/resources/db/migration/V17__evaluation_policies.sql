CREATE TABLE rag_evaluation_policies (
    policy_id CHAR(36) NOT NULL,
    code VARCHAR(80) NOT NULL,
    name VARCHAR(160) NOT NULL,
    description VARCHAR(2000) NOT NULL DEFAULT '',
    institution_id CHAR(36) NULL,
    owner_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    overall_pass_threshold DECIMAL(8,4) NULL,
    aggregation_mode VARCHAR(32) NOT NULL DEFAULT 'RULE_ONLY',
    missing_metric_policy VARCHAR(32) NOT NULL DEFAULT 'REQUIRE_ALL',
    review_policy VARCHAR(32) NOT NULL DEFAULT 'REVIEW_REQUIRED',
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (policy_id),
    UNIQUE KEY uk_rag_eval_policy_institution_code (institution_id, code),
    KEY idx_rag_eval_policy_owner (institution_id, owner_id, updated_at),
    KEY idx_rag_eval_policy_status (status, updated_at),
    CONSTRAINT fk_rag_eval_policy_owner FOREIGN KEY (owner_id) REFERENCES rag_users(user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_policy_creator FOREIGN KEY (created_by) REFERENCES rag_users(user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_policy_status CHECK (status IN ('DRAFT','ACTIVE','ARCHIVED')),
    CONSTRAINT chk_rag_eval_policy_aggregation CHECK (aggregation_mode IN ('RULE_ONLY','WEIGHTED','HARD_GATE_AND_WEIGHTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_policy_dimensions (
    dimension_id CHAR(36) NOT NULL,
    policy_id CHAR(36) NOT NULL,
    dimension_code VARCHAR(64) NOT NULL,
    evaluator_code VARCHAR(64) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    required BOOLEAN NOT NULL DEFAULT FALSE,
    weight DECIMAL(8,4) NULL,
    pass_threshold DECIMAL(8,4) NULL,
    hard_gate BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order INT NOT NULL DEFAULT 0,
    configuration_json JSON NOT NULL,
    PRIMARY KEY (dimension_id),
    UNIQUE KEY uk_rag_eval_policy_dimension (policy_id, dimension_code),
    KEY idx_rag_eval_policy_dimension_order (policy_id, sort_order),
    CONSTRAINT fk_rag_eval_policy_dimension_policy FOREIGN KEY (policy_id) REFERENCES rag_evaluation_policies(policy_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE rag_evaluation_tasks
    ADD COLUMN evaluation_policy_id CHAR(36) NULL AFTER scoring_mode,
    ADD COLUMN evaluation_policy_revision BIGINT UNSIGNED NULL AFTER evaluation_policy_id,
    ADD COLUMN evaluation_policy_snapshot_json JSON NULL AFTER evaluation_policy_revision;
CREATE INDEX idx_rag_eval_task_policy ON rag_evaluation_tasks(evaluation_policy_id, created_at);
ALTER TABLE rag_evaluation_tasks
    ADD CONSTRAINT fk_rag_eval_task_policy FOREIGN KEY (evaluation_policy_id)
        REFERENCES rag_evaluation_policies(policy_id) ON DELETE RESTRICT;
ALTER TABLE rag_evaluation_turn_results
    DROP CHECK chk_rag_eval_turn_scoring,
    ADD CONSTRAINT chk_rag_eval_turn_scoring CHECK (scoring_status IN
        ('PASS','FAIL','REVIEW_REQUIRED','ERROR','SKIPPED','NOT_APPLICABLE'));
