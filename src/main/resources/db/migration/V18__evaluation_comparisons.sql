CREATE TABLE rag_evaluation_comparisons (
    comparison_id CHAR(36) NOT NULL,
    name VARCHAR(160) NOT NULL,
    institution_id CHAR(36) NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    baseline_task_id CHAR(36) NOT NULL,
    comparison_mode VARCHAR(16) NOT NULL,
    task_ids_json JSON NOT NULL,
    comparison_snapshot_json JSON NOT NULL,
    comparison_algorithm_version VARCHAR(32) NOT NULL,
    gate_status VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (comparison_id),
    KEY idx_rag_eval_comparison_owner (institution_id, created_by, created_at),
    KEY idx_rag_eval_comparison_baseline (baseline_task_id, created_at),
    CONSTRAINT fk_rag_eval_comparison_owner FOREIGN KEY (created_by)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_comparison_mode CHECK (comparison_mode IN ('STRICT','INTERSECTION')),
    CONSTRAINT chk_rag_eval_comparison_gate CHECK (gate_status IN ('PASSED','FAILED','INCONCLUSIVE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_comparison_tasks (
    comparison_id CHAR(36) NOT NULL,
    task_id CHAR(36) NOT NULL,
    PRIMARY KEY (comparison_id, task_id),
    KEY idx_rag_eval_comparison_task_task (task_id),
    CONSTRAINT fk_rag_eval_comparison_task_comparison FOREIGN KEY (comparison_id)
        REFERENCES rag_evaluation_comparisons (comparison_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_comparison_task_task FOREIGN KEY (task_id)
        REFERENCES rag_evaluation_tasks (task_id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
