package com.example.raglab.infrastructure.elasticsearch;

import com.example.raglab.domain.SourceReference;
import java.time.Instant;
import java.util.List;

/** Elasticsearch representation of one searchable document chunk. */
public record ElasticsearchChunkDocument(
        String documentId,
        String ingestionId,
        String fileName,
        String documentType,
        String documentHash,
        int chunkIndex,
        String content,
        int characterCount,
        int startOffset,
        int endOffset,
        List<SourceReference> sourceReferences,
        String contentHash,
        Instant indexedAt,
        String schemaVersion,
        List<Float> embedding,
        String embeddingModelKey,
        String documentSummary,
        boolean documentProfile,
        java.util.Map<String, Object> documentMetadata,
        java.util.Map<String, Object> inheritedMetadata,
        java.util.Map<String, Object> chunkMetadata,
        java.util.Map<String, Object> metadataFilter,
        String retrievalText,
        java.util.Map<String, Object> systemMetadata,
        String metadataDescription) {

    public static final String SCHEMA_VERSION = "v2";

    public ElasticsearchChunkDocument {
        sourceReferences = List.copyOf(sourceReferences);
        documentMetadata = documentMetadata == null ? java.util.Map.of() : java.util.Map.copyOf(documentMetadata);
        inheritedMetadata = inheritedMetadata == null ? java.util.Map.of() : java.util.Map.copyOf(inheritedMetadata);
        chunkMetadata = chunkMetadata == null ? java.util.Map.of() : java.util.Map.copyOf(chunkMetadata);
        metadataFilter = metadataFilter == null ? java.util.Map.of() : java.util.Map.copyOf(metadataFilter);
        systemMetadata = systemMetadata == null ? java.util.Map.of() : java.util.Map.copyOf(systemMetadata);
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion, List<Float> embedding,
            String embeddingModelKey, String documentSummary, boolean documentProfile,
            java.util.Map<String, Object> documentMetadata, java.util.Map<String, Object> inheritedMetadata,
            java.util.Map<String, Object> chunkMetadata, java.util.Map<String, Object> metadataFilter) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt, schemaVersion,
                embedding, embeddingModelKey, documentSummary, documentProfile, documentMetadata,
                inheritedMetadata, chunkMetadata, metadataFilter, content, java.util.Map.of(), null);
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion, List<Float> embedding,
            String embeddingModelKey, String documentSummary, boolean documentProfile,
            java.util.Map<String, Object> documentMetadata, java.util.Map<String, Object> inheritedMetadata,
            java.util.Map<String, Object> chunkMetadata, java.util.Map<String, Object> metadataFilter,
            java.util.Map<String, Object> systemMetadata) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt, schemaVersion,
                embedding, embeddingModelKey, documentSummary, documentProfile, documentMetadata,
                inheritedMetadata, chunkMetadata, metadataFilter, content, systemMetadata, null);
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion, List<Float> embedding,
            String embeddingModelKey, String documentSummary, boolean documentProfile,
            java.util.Map<String, Object> documentMetadata, java.util.Map<String, Object> inheritedMetadata,
            java.util.Map<String, Object> chunkMetadata, java.util.Map<String, Object> metadataFilter,
            String retrievalText, java.util.Map<String, Object> systemMetadata) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt, schemaVersion,
                embedding, embeddingModelKey, documentSummary, documentProfile, documentMetadata,
                inheritedMetadata, chunkMetadata, metadataFilter, retrievalText, systemMetadata, null);
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt,
                schemaVersion, null, null, null, false, java.util.Map.of(), java.util.Map.of(),
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion,
            List<Float> embedding, String embeddingModelKey) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt,
                schemaVersion, embedding, embeddingModelKey, null, false, java.util.Map.of(),
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion,
            List<Float> embedding, String embeddingModelKey, String documentSummary) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt,
                schemaVersion, embedding, embeddingModelKey, documentSummary, false,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    public ElasticsearchChunkDocument(String documentId, String ingestionId, String fileName,
            String documentType, String documentHash, int chunkIndex, String content,
            int characterCount, int startOffset, int endOffset, List<SourceReference> sourceReferences,
            String contentHash, Instant indexedAt, String schemaVersion, List<Float> embedding,
            String embeddingModelKey, String documentSummary, boolean documentProfile) {
        this(documentId, ingestionId, fileName, documentType, documentHash, chunkIndex, content,
                characterCount, startOffset, endOffset, sourceReferences, contentHash, indexedAt,
                schemaVersion, embedding, embeddingModelKey, documentSummary, documentProfile,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    /** Returns the deterministic Elasticsearch document identifier. */
    public String elasticsearchId() {
        return documentId + ":" + ingestionId + ":" + chunkIndex;
    }

    /** 用 ingestionId 作为当前文档代次的稳定 Chunk 标识。 */
    public String chunkId() {
        return elasticsearchId();
    }
}
