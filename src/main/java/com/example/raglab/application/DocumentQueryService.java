package com.example.raglab.application;

import java.util.List;
import org.springframework.stereotype.Service;

/** Provides validated, paginated document metadata queries for API consumers. */
@Service
public class DocumentQueryService {

    private static final int MAX_PAGE_SIZE = 100;

    private final DocumentMetadataQuery metadataQuery;
    private final KnowledgeBaseService knowledgeBases;
    private final AccessPolicyService access;

    public DocumentQueryService(DocumentMetadataQuery metadataQuery) {
        this.metadataQuery = metadataQuery;
        this.knowledgeBases = null;
        this.access = null;
    }

    public DocumentQueryService(DocumentMetadataQuery metadataQuery, KnowledgeBaseService knowledgeBases) {
        this.metadataQuery = metadataQuery;
        this.knowledgeBases = knowledgeBases;
        this.access = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentQueryService(DocumentMetadataQuery metadataQuery, KnowledgeBaseService knowledgeBases,
            AccessPolicyService access) {
        this.metadataQuery = metadataQuery;
        this.knowledgeBases = knowledgeBases;
        this.access = access;
    }

    public PagedResult<DocumentSummary> listDocuments(int page, int size, String document,
            String knowledgeBaseId, long userId) {
        validatePage(page, size);
        List<String> ids = access.readableBaseIds(userId);
        if (knowledgeBaseId != null) {
            access.requireReadBase(userId, knowledgeBaseId);
            ids = List.of(knowledgeBaseId);
        }
        String keyword = normalizeKeyword(document);
        return PagedResult.of(metadataQuery.findDocumentsInBases(page, size, keyword, ids), page, size,
                metadataQuery.countDocumentsInBases(keyword, ids));
    }

    /** Filename search scoped to knowledge bases the caller may maintain. */
    public PagedResult<DocumentSummary> findReplacementTargets(int page, int size, String document,
            String knowledgeBaseId, long userId) {
        validatePage(page, size);
        List<String> ids = access.maintainableBaseIds(userId);
        if (knowledgeBaseId != null) {
            access.requireMaintainBase(userId, knowledgeBaseId);
            ids = List.of(knowledgeBaseId);
        }
        String keyword = normalizeKeyword(document);
        return PagedResult.of(metadataQuery.findDocumentsInBases(page, size, keyword, ids), page, size,
                metadataQuery.countDocumentsInBases(keyword, ids));
    }

    public DocumentSummary getDocument(String documentId, long userId) {
        validateDocumentId(documentId);
        return access.requireReadDocument(userId, documentId);
    }

    public PagedResult<IngestionSummary> listIngestions(String documentId, int page, int size, long userId) {
        getDocument(documentId, userId);
        validatePage(page, size);
        return PagedResult.of(metadataQuery.findIngestions(documentId, page, size), page, size,
                metadataQuery.countIngestions(documentId));
    }

    public PagedResult<DocumentSummary> listDocuments(int page, int size, String document) {
        return listDocuments(page, size, document, null);
    }

    public PagedResult<DocumentSummary> listDocuments(int page, int size, String document,
            String knowledgeBaseId) {
        validatePage(page, size);
        String keyword = normalizeKeyword(document);
        if (knowledgeBaseId != null) {
            String id = knowledgeBases == null ? knowledgeBaseId : knowledgeBases.require(knowledgeBaseId);
            return PagedResult.of(metadataQuery.findDocumentsInBase(page, size, keyword, id), page, size,
                    metadataQuery.countDocumentsInBase(keyword, id));
        }
        return PagedResult.of(
                metadataQuery.findDocuments(page, size, keyword),
                page,
                size,
                metadataQuery.countDocuments(keyword));
    }

    public DocumentSummary getDocument(String documentId) {
        validateDocumentId(documentId);
        return metadataQuery.findDocument(documentId)
                .orElseThrow(() -> new DocumentNotFoundException(documentId));
    }

    public PagedResult<IngestionSummary> listIngestions(String documentId, int page, int size) {
        getDocument(documentId);
        validatePage(page, size);
        return PagedResult.of(
                metadataQuery.findIngestions(documentId, page, size),
                page,
                size,
                metadataQuery.countIngestions(documentId));
    }

    private void validatePage(int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page must not be negative");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and 100");
        }
    }

    private void validateDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("documentId is required");
        }
    }

    private String normalizeKeyword(String document) {
        if (document == null || document.isBlank()) {
            return null;
        }
        return document.strip();
    }
}
