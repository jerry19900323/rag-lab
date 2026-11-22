ALTER TABLE rag_documents
    ADD COLUMN document_summary_status VARCHAR(32) NULL,
    ADD COLUMN document_summary_coverage VARCHAR(32) NULL;
