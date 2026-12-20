ALTER TABLE rag_evaluation_generation_tasks
    ADD COLUMN semantic_risk_count INT NOT NULL DEFAULT 0 AFTER duplicate_count,
    ADD COLUMN semantic_status VARCHAR(32) NOT NULL DEFAULT 'NOT_REQUESTED' AFTER semantic_risk_count,
    ADD COLUMN semantic_embedding_call_count INT NOT NULL DEFAULT 0 AFTER semantic_status;

CREATE INDEX idx_rag_eval_generation_semantic_status
    ON rag_evaluation_generation_tasks (semantic_status, updated_at);
