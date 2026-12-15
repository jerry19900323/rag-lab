package com.example.raglab.application;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/** Changes only the MySQL knowledge-base binding of an indexed document. */
@Service
public class DocumentKnowledgeBaseService {
    private final DocumentMetadataQuery documents;
    private final KnowledgeBaseService bases;
    private final AccessPolicyService access;
    private final DocumentIndexLock indexLock;
    private final JdbcTemplate jdbc;

    public DocumentKnowledgeBaseService(DocumentMetadataQuery documents, KnowledgeBaseService bases,
            AccessPolicyService access, DocumentIndexLock indexLock, JdbcTemplate jdbc) {
        this.documents = documents;
        this.bases = bases;
        this.access = access;
        this.indexLock = indexLock;
        this.jdbc = jdbc;
    }

    public DocumentSummary move(String documentId, String targetBaseId, long userId) {
        if (documentId == null || documentId.isBlank() || documentId.length() > 200)
            throw new IllegalArgumentException("documentId must contain 1 to 200 characters");
        if (targetBaseId == null || targetBaseId.isBlank())
            throw new IllegalArgumentException("knowledgeBaseId is required");
        try (DocumentIndexLock.LockHandle ignored = indexLock.acquire(documentId)) {
            DocumentSummary current = documents.findDocument(documentId)
                    .orElseThrow(() -> new DocumentNotFoundException(documentId));
            access.requireMaintainBase(userId, current.knowledgeBaseId());
            String target = bases.require(targetBaseId);
            access.requireMaintainBase(userId, target);
            if (current.knowledgeBaseId().equals(target)) return current;
            int updated;
            try {
                updated = jdbc.update("UPDATE rag_documents SET knowledge_base_id = ?, updated_at = ? "
                                + "WHERE document_id = ? AND knowledge_base_id = ?",
                        target, Timestamp.from(Instant.now()), documentId, current.knowledgeBaseId());
            } catch (DataIntegrityViolationException conflict) {
                throw new ManagementConflictException("The target knowledge base is no longer available. "
                        + "Refresh and choose another knowledge base.");
            }
            if (updated == 0)
                throw new ManagementConflictException("The document's knowledge base changed. Refresh and retry.");
            return documents.findDocument(documentId)
                    .orElseThrow(() -> new DocumentNotFoundException(documentId));
        } catch (DocumentIndexingConflictException conflict) {
            throw new ManagementConflictException("The document is being indexed, deleted, or moved. Retry later.");
        }
    }
}
