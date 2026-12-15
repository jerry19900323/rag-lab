package com.example.raglab.application;

import java.time.Instant;

/** Summary of a document generation successfully committed to the search index. */
public record DocumentIndexingResult(
        String documentId,
        String ingestionId,
        String fileName,
        String documentType,
        String documentHash,
        int characterCount,
        int chunkCount,
        Instant indexedAt,
        String summary,
        String summaryStatus,
        String summaryCoverage,
        String knowledgeBaseId) {
    public DocumentIndexingResult(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant indexedAt, String summary, String summaryStatus, String summaryCoverage) {
        this(documentId, ingestionId, fileName, documentType, documentHash, characterCount,
                chunkCount, indexedAt, summary, summaryStatus, summaryCoverage, null);
    }
    public DocumentIndexingResult(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant indexedAt) {
        this(documentId, ingestionId, fileName, documentType, documentHash,
                characterCount, chunkCount, indexedAt, null, null, null);
    }

    public DocumentIndexingResult(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant indexedAt, String summary) {
        this(documentId, ingestionId, fileName, documentType, documentHash, characterCount,
                chunkCount, indexedAt, summary, null, null);
    }
}
