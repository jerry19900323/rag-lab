-- Preserve names changed by an administrator after the original seed was installed.
UPDATE rag_knowledge_bases
SET name = 'Default Knowledge Base', updated_at = CURRENT_TIMESTAMP(6)
WHERE knowledge_base_id = '00000000-0000-0000-0000-000000000000'
  AND name = '默认知识库';
