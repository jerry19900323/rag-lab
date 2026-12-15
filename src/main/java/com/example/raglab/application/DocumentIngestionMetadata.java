package com.example.raglab.application;

import java.time.Instant;

/** Relational metadata describing one parsed document ingestion generation. */
public record DocumentIngestionMetadata(
        String documentId,
        String ingestionId,
        String fileName,
        String documentType,
        String documentHash,
        int characterCount,
        int chunkCount,
        Instant startedAt,
        String documentSummary,
        String documentMetadataJson,
        String systemMetadataJson,
        String documentSummaryStatus,
        String documentSummaryCoverage,
        String knowledgeBaseId) {
    public DocumentIngestionMetadata(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant startedAt, String documentSummary, String documentMetadataJson,
            String systemMetadataJson, String documentSummaryStatus, String documentSummaryCoverage) {
        this(documentId, ingestionId, fileName, documentType, documentHash, characterCount,
                chunkCount, startedAt, documentSummary, documentMetadataJson, systemMetadataJson,
                documentSummaryStatus, documentSummaryCoverage, null);
    }
    public DocumentIngestionMetadata(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant startedAt) {
        this(documentId, ingestionId, fileName, documentType, documentHash,
                characterCount, chunkCount, startedAt, null, null, null, null, null);
    }

    public DocumentIngestionMetadata(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant startedAt, String documentSummary) {
        this(documentId, ingestionId, fileName, documentType, documentHash,
                characterCount, chunkCount, startedAt, documentSummary, null, null, null, null);
    }

    public DocumentIngestionMetadata(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant startedAt, String documentSummary, String documentMetadataJson) {
        this(documentId, ingestionId, fileName, documentType, documentHash, characterCount,
                chunkCount, startedAt, documentSummary, documentMetadataJson, null, null, null);
    }

    public DocumentIngestionMetadata(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int characterCount, int chunkCount,
            Instant startedAt, String documentSummary, String documentMetadataJson,
            String systemMetadataJson) {
        this(documentId, ingestionId, fileName, documentType, documentHash, characterCount,
                chunkCount, startedAt, documentSummary, documentMetadataJson, systemMetadataJson,
                null, null);
    }
}
