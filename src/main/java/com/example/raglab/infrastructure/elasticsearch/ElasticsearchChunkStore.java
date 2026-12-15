package com.example.raglab.infrastructure.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Stores a complete document chunk generation in Elasticsearch. */
@Component
public class ElasticsearchChunkStore {
    private static final int MAX_DOCUMENT_REFRESH_CHUNKS = 10_000;

    private static final Logger logger = LoggerFactory.getLogger(ElasticsearchChunkStore.class);

    private final ElasticsearchClient elasticsearchClient;

    public ElasticsearchChunkStore(ElasticsearchClient elasticsearchClient) {
        this.elasticsearchClient = elasticsearchClient;
    }

    /**
     * Stages a new ingestion generation without touching the currently active generation.
     * A failed bulk write is cleaned up without deleting the previously active generation.
     */
    public void replaceDocumentChunks(
            String documentId,
            String ingestionId,
            List<ElasticsearchChunkDocument> chunks) {
        validateGeneration(documentId, ingestionId, chunks);

        try {
            BulkResponse response = elasticsearchClient.bulk(buildBulkRequest(chunks));
            if (response.errors()) {
                String failures = response.items().stream()
                        .filter(item -> item.error() != null)
                        .map(this::describeFailure)
                        .collect(Collectors.joining("; "));
                cleanupFailedGeneration(documentId, ingestionId);
                throw new ChunkStoreException("Elasticsearch bulk write failed: " + failures);
            }
        } catch (IOException exception) {
            cleanupFailedGeneration(documentId, ingestionId);
            throw new ChunkStoreException("Could not write document chunks to Elasticsearch", exception);
        }
    }

    /** Called only after MySQL has committed the new current ingestion. */
    public void deleteOlderGenerations(String documentId, String ingestionId) {
        try {
            var response = elasticsearchClient.deleteByQuery(new DeleteByQueryRequest.Builder()
                    .index(RagChunkIndexDefinition.INDEX_ALIAS).refresh(true)
                    .query(query -> query.bool(bool -> bool
                            .filter(filter -> filter.term(term -> term.field("documentId").value(documentId)))
                            .mustNot(excluded -> excluded.term(term -> term.field("ingestionId")
                                    .value(ingestionId)))))
                    .build());
            if (!response.failures().isEmpty() || response.versionConflicts() > 0
                    || Boolean.TRUE.equals(response.timedOut()))
                throw new ChunkDeleteException("Elasticsearch did not remove all old document generations");
        } catch (IOException exception) {
            throw new ChunkDeleteException("Could not remove old document generations", exception);
        }
    }

    /** Removes an unpublished generation after a failed database switch. */
    public void deleteGeneration(String documentId, String ingestionId) {
        try {
            var response = elasticsearchClient.deleteByQuery(new DeleteByQueryRequest.Builder()
                    .index(RagChunkIndexDefinition.INDEX_ALIAS).refresh(true)
                    .query(query -> query.bool(bool -> bool
                            .filter(filter -> filter.term(term -> term.field("documentId").value(documentId)))
                            .filter(filter -> filter.term(term -> term.field("ingestionId")
                                    .value(ingestionId)))))
                    .build());
            if (!response.failures().isEmpty() || response.versionConflicts() > 0
                    || Boolean.TRUE.equals(response.timedOut()))
                throw new ChunkDeleteException("Elasticsearch did not remove the unpublished generation");
        } catch (IOException exception) {
            throw new ChunkDeleteException("Could not remove the unpublished generation", exception);
        }
    }

    /** Removes every indexed generation for a logical document. Safe to retry. */
    public void deleteDocumentChunks(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("documentId is required");
        }
        try {
            var response = elasticsearchClient.deleteByQuery(new DeleteByQueryRequest.Builder()
                    .index(RagChunkIndexDefinition.INDEX_ALIAS)
                    .refresh(true)
                    .query(query -> query.term(term -> term.field("documentId").value(documentId)))
                    .build());
            if (!response.failures().isEmpty() || response.versionConflicts() > 0
                    || Boolean.TRUE.equals(response.timedOut())) {
                throw new ChunkDeleteException("Elasticsearch did not delete all document chunks");
            }
        } catch (IOException exception) {
            throw new ChunkDeleteException("Could not delete document chunks from Elasticsearch", exception);
        }
    }

    /** Loads one current document generation for summary-only regeneration. */
    public List<ElasticsearchChunkDocument> loadDocumentGeneration(String documentId, String ingestionId) {
        try {
            SearchResponse<ElasticsearchChunkDocument> response = elasticsearchClient.search(
                    new SearchRequest.Builder().index(RagChunkIndexDefinition.INDEX_ALIAS)
                            .size(MAX_DOCUMENT_REFRESH_CHUNKS).trackTotalHits(track -> track.enabled(true))
                            .query(query -> query.bool(bool -> bool
                                    .filter(filter -> filter.term(term -> term.field("documentId")
                                            .value(documentId)))
                                    .filter(filter -> filter.term(term -> term.field("ingestionId")
                                            .value(ingestionId)))))
                            .build(), ElasticsearchChunkDocument.class);
            long total = response.hits().total() == null ? response.hits().hits().size()
                    : response.hits().total().value();
            if (total > MAX_DOCUMENT_REFRESH_CHUNKS)
                throw new ChunkStoreException("Document has too many chunks for summary-only regeneration");
            return response.hits().hits().stream().map(hit -> hit.source())
                    .filter(Objects::nonNull).toList();
        } catch (IOException exception) {
            throw new ChunkStoreException("Could not load document chunks for summary regeneration", exception);
        }
    }

    /** Updates only the deterministic profile record; ordinary Chunk vectors are untouched. */
    public void replaceDocumentProfile(ElasticsearchChunkDocument profile) {
        if (profile == null || !profile.documentProfile())
            throw new IllegalArgumentException("A document profile is required");
        logger.info("ES document profile write started: indexAlias={}, documentId={}, ingestionId={}, "
                        + "summaryStatus={}, summaryCoverage={}, summaryCharacters={}, metadataFieldCount={}, "
                        + "metadataFilterFieldCount={}, systemMetadataFieldCount={}",
                RagChunkIndexDefinition.INDEX_ALIAS, profile.documentId(), profile.ingestionId(),
                profile.systemMetadata().get("summary_status"), profile.systemMetadata().get("summary_coverage"),
                profile.documentSummary() == null ? 0 : profile.documentSummary().length(),
                profile.documentMetadata().size(), profile.metadataFilter().size(), profile.systemMetadata().size());
        try {
            BulkResponse response = elasticsearchClient.bulk(buildBulkRequest(List.of(profile)));
            if (response.errors()) {
                String failures = response.items().stream().filter(item -> item.error() != null)
                        .map(this::describeFailure).collect(Collectors.joining("; "));
                throw new ChunkStoreException("Elasticsearch summary profile update failed: " + failures);
            }
            logger.info("ES document profile write completed: indexAlias={}, documentId={}, ingestionId={}, "
                            + "documentProfile={}, bulkErrors={}, elapsedMs={}", RagChunkIndexDefinition.INDEX_ALIAS,
                    profile.documentId(), profile.ingestionId(), profile.documentProfile(), response.errors(),
                    response.took());
        } catch (IOException exception) {
            throw new ChunkStoreException("Could not update document summary profile", exception);
        }
    }

    BulkRequest buildBulkRequest(List<ElasticsearchChunkDocument> chunks) {
        BulkRequest.Builder request = new BulkRequest.Builder()
                .index(RagChunkIndexDefinition.INDEX_ALIAS)
                .requireAlias(true)
                .refresh(Refresh.WaitFor);
        chunks.forEach(chunk -> request.operations(operation -> operation.index(index -> index
                .id(chunk.elasticsearchId())
                .document(chunk))));
        return request.build();
    }

    private void cleanupFailedGeneration(String documentId, String ingestionId) {
        try {
            DeleteByQueryRequest request = new DeleteByQueryRequest.Builder()
                    .index(RagChunkIndexDefinition.INDEX_ALIAS)
                    .refresh(true)
                    .query(query -> query.bool(bool -> bool
                            .filter(filter -> filter.term(term -> term
                                    .field("documentId")
                                    .value(documentId)))
                            .filter(filter -> filter.term(term -> term
                                    .field("ingestionId")
                                    .value(ingestionId)))))
                    .build();
            elasticsearchClient.deleteByQuery(request);
        } catch (IOException | RuntimeException cleanupFailure) {
            logger.error(
                    "Could not clean failed Elasticsearch ingestion {} for document {}",
                    ingestionId,
                    documentId,
                    cleanupFailure);
        }
    }

    private void validateGeneration(
            String documentId,
            String ingestionId,
            List<ElasticsearchChunkDocument> chunks) {
        if (documentId == null || documentId.isBlank() || ingestionId == null || ingestionId.isBlank()) {
            throw new IllegalArgumentException("Document and ingestion identifiers are required");
        }
        if (chunks == null || chunks.isEmpty()) {
            throw new IllegalArgumentException("At least one document chunk is required");
        }
        boolean mismatched = chunks.stream().anyMatch(chunk ->
                !Objects.equals(documentId, chunk.documentId())
                        || !Objects.equals(ingestionId, chunk.ingestionId()));
        if (mismatched) {
            throw new IllegalArgumentException("Every chunk must belong to the requested ingestion generation");
        }
    }

    private String describeFailure(BulkResponseItem item) {
        return item.id() + ": " + item.error().type() + " - " + item.error().reason();
    }
}
