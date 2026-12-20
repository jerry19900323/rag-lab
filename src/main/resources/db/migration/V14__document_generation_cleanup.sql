CREATE TABLE rag_es_generation_cleanup (
    document_id VARCHAR(200) NOT NULL PRIMARY KEY,
    keep_ingestion_id CHAR(36) NOT NULL,
    ready_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
