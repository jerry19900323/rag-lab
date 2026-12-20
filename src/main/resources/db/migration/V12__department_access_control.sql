CREATE TABLE rag_departments (
    department_id CHAR(36) NOT NULL,
    name VARCHAR(120) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (department_id),
    UNIQUE KEY uk_rag_departments_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE rag_users
    ADD COLUMN department_id CHAR(36) NULL,
    ADD COLUMN account_source VARCHAR(16) NOT NULL DEFAULT 'INTERNAL',
    ADD COLUMN session_version BIGINT UNSIGNED NOT NULL DEFAULT 1,
    ADD KEY idx_rag_users_department (department_id),
    ADD CONSTRAINT fk_rag_users_department FOREIGN KEY (department_id)
        REFERENCES rag_departments (department_id);

ALTER TABLE rag_knowledge_bases
    ADD COLUMN description VARCHAR(1000) NOT NULL DEFAULT '',
    ADD COLUMN company_readable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN legacy_review_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN updated_at DATETIME(6) NULL;

-- The old default library held documents without a trustworthy owner or grant.
-- Keep it quarantined until an administrator explicitly publishes its policy.
UPDATE rag_knowledge_bases SET legacy_review_required = TRUE,
    updated_at = created_at
WHERE knowledge_base_id = '00000000-0000-0000-0000-000000000000';
UPDATE rag_knowledge_bases SET updated_at = created_at WHERE updated_at IS NULL;
ALTER TABLE rag_knowledge_bases MODIFY updated_at DATETIME(6) NOT NULL;

CREATE TABLE rag_knowledge_base_department_grants (
    knowledge_base_id CHAR(36) NOT NULL,
    department_id CHAR(36) NOT NULL,
    grant_type VARCHAR(16) NOT NULL,
    PRIMARY KEY (knowledge_base_id, department_id, grant_type),
    KEY idx_rag_kb_grants_department (department_id, grant_type),
    CONSTRAINT fk_rag_kb_grants_base FOREIGN KEY (knowledge_base_id)
        REFERENCES rag_knowledge_bases (knowledge_base_id) ON DELETE CASCADE,
    CONSTRAINT fk_rag_kb_grants_department FOREIGN KEY (department_id)
        REFERENCES rag_departments (department_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
