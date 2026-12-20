CREATE TABLE rag_evaluation_case_drafts (
    draft_id CHAR(36) NOT NULL,
    institution_id CHAR(36) NULL,
    target_dataset_id CHAR(36) NOT NULL,
    origin_type VARCHAR(32) NOT NULL,
    origin_reference_json JSON NOT NULL,
    origin_hash CHAR(64) NOT NULL,
    content_json JSON NOT NULL,
    source_snapshot_json JSON NOT NULL,
    share_origin_content TINYINT(1) NOT NULL DEFAULT 0,
    review_status VARCHAR(24) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    created_by BIGINT UNSIGNED NOT NULL,
    reviewed_by BIGINT UNSIGNED NULL,
    reviewed_at DATETIME(6) NULL,
    review_note VARCHAR(2000) NULL,
    published_case_id CHAR(36) NULL,
    expected_dataset_revision BIGINT NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (draft_id),
    UNIQUE KEY uq_rag_eval_draft_origin (target_dataset_id, origin_hash),
    KEY idx_rag_eval_draft_dataset_status (target_dataset_id, review_status, updated_at),
    KEY idx_rag_eval_draft_owner (created_by, review_status, updated_at),
    KEY idx_rag_eval_draft_expiry (expires_at),
    CONSTRAINT fk_rag_eval_draft_dataset FOREIGN KEY (target_dataset_id)
        REFERENCES rag_evaluation_datasets (dataset_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_draft_department FOREIGN KEY (institution_id)
        REFERENCES rag_departments (department_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_draft_creator FOREIGN KEY (created_by)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_draft_reviewer FOREIGN KEY (reviewed_by)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_draft_published_case FOREIGN KEY (published_case_id)
        REFERENCES rag_evaluation_cases (case_id) ON DELETE SET NULL,
    CONSTRAINT chk_rag_eval_draft_origin CHECK (origin_type IN ('MANUAL','IMPORT','CHAT_HISTORY','EVALUATION_RESULT','AI_GENERATED')),
    CONSTRAINT chk_rag_eval_draft_status CHECK (review_status IN ('DRAFT','PENDING_REVIEW','APPROVED','REJECTED','PUBLISHED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_case_draft_reviews (
    review_id CHAR(36) NOT NULL,
    draft_id CHAR(36) NOT NULL,
    draft_revision BIGINT NOT NULL,
    action VARCHAR(24) NOT NULL,
    previous_status VARCHAR(24) NOT NULL,
    new_status VARCHAR(24) NOT NULL,
    reviewer_id BIGINT UNSIGNED NOT NULL,
    review_note VARCHAR(2000) NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (review_id),
    KEY idx_rag_eval_draft_review_history (draft_id, created_at, review_id),
    CONSTRAINT fk_rag_eval_draft_review_draft FOREIGN KEY (draft_id)
        REFERENCES rag_evaluation_case_drafts (draft_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_draft_review_user FOREIGN KEY (reviewer_id)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
