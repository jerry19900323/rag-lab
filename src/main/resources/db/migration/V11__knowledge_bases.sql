CREATE TABLE rag_knowledge_bases (
    knowledge_base_id CHAR(36) NOT NULL,
    name VARCHAR(120) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (knowledge_base_id),
    UNIQUE KEY uk_rag_knowledge_bases_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO rag_knowledge_bases (knowledge_base_id, name, created_at)
VALUES ('00000000-0000-0000-0000-000000000000', '默认知识库', CURRENT_TIMESTAMP(6));

ALTER TABLE rag_documents
    ADD COLUMN knowledge_base_id CHAR(36) NOT NULL DEFAULT '00000000-0000-0000-0000-000000000000',
    ADD KEY idx_rag_documents_knowledge_base (knowledge_base_id),
    ADD CONSTRAINT fk_rag_documents_knowledge_base FOREIGN KEY (knowledge_base_id)
        REFERENCES rag_knowledge_bases (knowledge_base_id);
