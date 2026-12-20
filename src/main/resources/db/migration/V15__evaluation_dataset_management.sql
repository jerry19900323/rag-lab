CREATE TABLE rag_evaluation_datasets (
    dataset_id CHAR(36) NOT NULL,
    name VARCHAR(160) NOT NULL,
    description VARCHAR(2000) NOT NULL DEFAULT '',
    department_id CHAR(36) NULL,
    owner_id BIGINT UNSIGNED NOT NULL,
    scope_mode VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    revision BIGINT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (dataset_id),
    KEY idx_rag_eval_dataset_department (department_id, status, updated_at),
    KEY idx_rag_eval_dataset_owner (owner_id, updated_at),
    CONSTRAINT fk_rag_eval_dataset_department FOREIGN KEY (department_id)
        REFERENCES rag_departments (department_id) ON DELETE RESTRICT,
    CONSTRAINT fk_rag_eval_dataset_owner FOREIGN KEY (owner_id)
        REFERENCES rag_users (user_id) ON DELETE RESTRICT,
    CONSTRAINT chk_rag_eval_dataset_scope CHECK (scope_mode IN ('UNRESTRICTED', 'SPECIFIC', 'NOT_REQUIRED')),
    CONSTRAINT chk_rag_eval_dataset_status CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_dataset_knowledge_bases (
    dataset_id CHAR(36) NOT NULL,
    knowledge_base_id CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (dataset_id, knowledge_base_id),
    KEY idx_rag_eval_dataset_kb_base (knowledge_base_id, dataset_id),
    CONSTRAINT fk_rag_eval_dataset_kb_dataset FOREIGN KEY (dataset_id)
        REFERENCES rag_evaluation_datasets (dataset_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_eval_dataset_kb_base FOREIGN KEY (knowledge_base_id)
        REFERENCES rag_knowledge_bases (knowledge_base_id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_cases (
    case_id CHAR(36) NOT NULL,
    dataset_id CHAR(36) NOT NULL,
    case_code VARCHAR(100) NOT NULL,
    name VARCHAR(200) NOT NULL,
    description VARCHAR(2000) NOT NULL DEFAULT '',
    difficulty VARCHAR(16) NOT NULL DEFAULT 'MEDIUM',
    tags_json JSON NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (case_id),
    UNIQUE KEY uk_rag_eval_case_code (dataset_id, case_code),
    KEY idx_rag_eval_case_dataset_order (dataset_id, enabled, sort_order, case_code),
    CONSTRAINT fk_rag_eval_case_dataset FOREIGN KEY (dataset_id)
        REFERENCES rag_evaluation_datasets (dataset_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_case_difficulty CHECK (difficulty IN ('EASY', 'MEDIUM', 'HARD'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_turns (
    turn_id CHAR(36) NOT NULL,
    case_id CHAR(36) NOT NULL,
    turn_index INT UNSIGNED NOT NULL,
    question TEXT NOT NULL,
    evaluation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    reference_answer MEDIUMTEXT NULL,
    expected_answer_behavior VARCHAR(16) NULL,
    expected_route VARCHAR(16) NULL,
    required_keywords_json JSON NOT NULL,
    forbidden_keywords_json JSON NOT NULL,
    reference_facts_json JSON NOT NULL,
    notes VARCHAR(2000) NOT NULL DEFAULT '',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (turn_id),
    UNIQUE KEY uk_rag_eval_turn_index (case_id, turn_index),
    KEY idx_rag_eval_turn_case (case_id, turn_index),
    CONSTRAINT fk_rag_eval_turn_case FOREIGN KEY (case_id)
        REFERENCES rag_evaluation_cases (case_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_turn_index CHECK (turn_index >= 1),
    CONSTRAINT chk_rag_eval_turn_behavior CHECK (expected_answer_behavior IS NULL OR
        expected_answer_behavior IN ('ANSWER', 'REFUSE', 'PARTIAL', 'CLARIFY')),
    CONSTRAINT chk_rag_eval_turn_route CHECK (expected_route IS NULL OR
        expected_route IN ('GENERAL', 'HISTORY', 'DOCUMENT', 'BOTH', 'UNCERTAIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE rag_evaluation_expected_sources (
    source_id CHAR(36) NOT NULL,
    turn_id CHAR(36) NOT NULL,
    document_id VARCHAR(200) NOT NULL,
    file_name_snapshot VARCHAR(512) NOT NULL,
    version_policy VARCHAR(16) NOT NULL,
    ingestion_id CHAR(36) NULL,
    chunk_index INT UNSIGNED NULL,
    source_version_key CHAR(36) NOT NULL DEFAULT '',
    source_chunk_key BIGINT NOT NULL DEFAULT -1,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (source_id),
    UNIQUE KEY uk_rag_eval_source (turn_id, document_id, version_policy, source_version_key, source_chunk_key),
    KEY idx_rag_eval_source_turn (turn_id),
    KEY idx_rag_eval_source_document (document_id, ingestion_id),
    CONSTRAINT fk_rag_eval_source_turn FOREIGN KEY (turn_id)
        REFERENCES rag_evaluation_turns (turn_id) ON DELETE CASCADE,
    CONSTRAINT chk_rag_eval_source_version CHECK (version_policy IN ('CURRENT', 'FIXED')),
    CONSTRAINT chk_rag_eval_source_chunk_version CHECK (chunk_index IS NULL OR
        (version_policy = 'FIXED' AND ingestion_id IS NOT NULL)),
    CONSTRAINT chk_rag_eval_source_version_key CHECK (
        (version_policy = 'CURRENT' AND ingestion_id IS NULL AND source_version_key = '') OR
        (version_policy = 'FIXED' AND ingestion_id IS NOT NULL AND source_version_key = ingestion_id)),
    CONSTRAINT chk_rag_eval_source_chunk_key CHECK (
        (chunk_index IS NULL AND source_chunk_key = -1) OR
        (chunk_index IS NOT NULL AND source_chunk_key = chunk_index))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
