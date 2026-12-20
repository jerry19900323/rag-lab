package com.example.raglab.infrastructure.elasticsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ElasticsearchChunkStoreTest {

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchChunkStore store = new ElasticsearchChunkStore(client);

    @Test
    void shouldStageNewGenerationWithoutDeletingCurrentGeneration() throws Exception {
        when(client.bulk(any(BulkRequest.class))).thenReturn(successfulBulkResponse());
        List<ElasticsearchChunkDocument> chunks = List.of(chunk(0), chunk(1));

        store.replaceDocumentChunks("doc-001", "batch-002", chunks);

        ArgumentCaptor<BulkRequest> bulkCaptor = ArgumentCaptor.forClass(BulkRequest.class);
        verify(client).bulk(bulkCaptor.capture());
        assertThat(bulkCaptor.getValue().index()).isEqualTo("rag_chunks");
        assertThat(bulkCaptor.getValue().requireAlias()).isTrue();
        assertThat(bulkCaptor.getValue().operations()).hasSize(2);
        assertThat(bulkCaptor.getValue().operations().get(0).index().id())
                .isEqualTo("doc-001:batch-002:0");
        verify(client, never()).deleteByQuery(any(DeleteByQueryRequest.class));
    }

    @Test
    void shouldDeleteOlderGenerationsOnlyWhenCalledAfterDatabaseSwitch() throws Exception {
        DeleteByQueryResponse response = mock(DeleteByQueryResponse.class);
        when(response.failures()).thenReturn(List.of());
        when(response.versionConflicts()).thenReturn(0L);
        when(client.deleteByQuery(any(DeleteByQueryRequest.class))).thenReturn(response);

        store.deleteOlderGenerations("doc-001", "batch-002");

        ArgumentCaptor<DeleteByQueryRequest> captor = ArgumentCaptor.forClass(DeleteByQueryRequest.class);
        verify(client).deleteByQuery(captor.capture());
        assertThat(captor.getValue().query().bool().mustNot().get(0).term().field())
                .isEqualTo("ingestionId");
    }

    @Test
    void shouldCleanNewGenerationWhenBulkContainsAnItemFailure() throws Exception {
        BulkResponse response = new BulkResponse.Builder()
                .errors(true)
                .took(1)
                .items(item -> item
                        .operationType(OperationType.Index)
                        .index("rag_chunks_v1")
                        .id("doc-001:batch-002:0")
                        .status(400)
                        .error(error -> error.type("mapper_parsing_exception").reason("bad field")))
                .build();
        when(client.bulk(any(BulkRequest.class))).thenReturn(response);

        assertThatThrownBy(() -> store.replaceDocumentChunks(
                        "doc-001", "batch-002", List.of(chunk(0))))
                .isInstanceOf(ChunkStoreException.class)
                .hasMessageContaining("mapper_parsing_exception")
                .hasMessageContaining("bad field");

        verify(client).deleteByQuery(any(DeleteByQueryRequest.class));
    }

    @Test
    void shouldRejectChunksFromAnotherGenerationBeforeCallingElasticsearch() {
        assertThatThrownBy(() -> store.replaceDocumentChunks(
                        "doc-001", "another-batch", List.of(chunk(0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Every chunk");
    }

    @Test
    void shouldAttemptCleanupWhenBulkTransportFails() throws Exception {
        when(client.bulk(any(BulkRequest.class))).thenThrow(new java.io.IOException("connection lost"));

        assertThatThrownBy(() -> store.replaceDocumentChunks(
                        "doc-001", "batch-002", List.of(chunk(0))))
                .isInstanceOf(ChunkStoreException.class)
                .hasCauseInstanceOf(java.io.IOException.class);

        verify(client, times(1)).deleteByQuery(any(DeleteByQueryRequest.class));
    }

    @Test
    void shouldDeleteAllGenerationsForOneDocument() throws Exception {
        DeleteByQueryResponse response = mock(DeleteByQueryResponse.class);
        when(response.failures()).thenReturn(List.of());
        when(response.versionConflicts()).thenReturn(0L);
        when(client.deleteByQuery(any(DeleteByQueryRequest.class))).thenReturn(response);

        store.deleteDocumentChunks("doc-001");

        ArgumentCaptor<DeleteByQueryRequest> captor = ArgumentCaptor.forClass(DeleteByQueryRequest.class);
        verify(client).deleteByQuery(captor.capture());
        assertThat(captor.getValue().index()).containsExactly("rag_chunks");
        assertThat(captor.getValue().query().term().field()).isEqualTo("documentId");
        assertThat(captor.getValue().query().term().value().stringValue()).isEqualTo("doc-001");
    }

    @Test
    void shouldReportPartialDeletionAsFailure() throws Exception {
        DeleteByQueryResponse response = mock(DeleteByQueryResponse.class);
        when(response.failures()).thenReturn(List.of());
        when(response.versionConflicts()).thenReturn(1L);
        when(client.deleteByQuery(any(DeleteByQueryRequest.class))).thenReturn(response);

        assertThatThrownBy(() -> store.deleteDocumentChunks("doc-001"))
                .isInstanceOf(ChunkDeleteException.class);
    }

    private BulkResponse successfulBulkResponse() {
        return new BulkResponse.Builder()
                .errors(false)
                .took(1)
                .items(List.of())
                .build();
    }

    private ElasticsearchChunkDocument chunk(int index) {
        return new ElasticsearchChunkDocument(
                "doc-001",
                "batch-002",
                "guide.pdf",
                "PDF",
                "document-hash",
                index,
                "content " + index,
                9,
                index * 9,
                (index + 1) * 9,
                List.of(),
                "chunk-hash-" + index,
                Instant.EPOCH,
                ElasticsearchChunkDocument.SCHEMA_VERSION);
    }
}
