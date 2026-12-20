package com.example.raglab.application;

import java.util.List;
import java.util.Optional;

/** Read-side contract for relational document metadata. */
public interface DocumentMetadataQuery {

    List<DocumentSummary> findDocuments(int page, int size, String document);

    long countDocuments(String document);

    default List<DocumentSummary> findDocumentsInBase(int page, int size, String document, String knowledgeBaseId) {
        throw new UnsupportedOperationException("Knowledge-base document listing is not implemented");
    }

    default long countDocumentsInBase(String document, String knowledgeBaseId) {
        throw new UnsupportedOperationException("Knowledge-base document counting is not implemented");
    }

    default List<DocumentSummary> findDocumentsInBases(int page, int size, String document,
            List<String> knowledgeBaseIds) {
        throw new UnsupportedOperationException("Authorized document listing is not implemented");
    }

    default long countDocumentsInBases(String document, List<String> knowledgeBaseIds) {
        throw new UnsupportedOperationException("Authorized document counting is not implemented");
    }

    Optional<DocumentSummary> findDocument(String documentId);

    List<DocumentSummary> findByExactFileName(String fileName, int limit);

    /** Restricts filename hints before counting or exposing matches to the caller. */
    List<DocumentSummary> findByExactFileName(String fileName, int limit, List<String> documentIds);

    default List<DocumentSummary> findByExactFileName(String fileName, int limit,
            List<String> documentIds, List<String> knowledgeBaseIds) {
        return findByExactFileName(fileName, limit, documentIds);
    }

    List<IngestionSummary> findIngestions(String documentId, int page, int size);

    long countIngestions(String documentId);
}
