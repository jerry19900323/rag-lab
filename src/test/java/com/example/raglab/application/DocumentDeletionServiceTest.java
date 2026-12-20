package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.infrastructure.elasticsearch.ChunkDeleteException;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;

class DocumentDeletionServiceTest {

    private final DocumentMetadataQuery query = mock(DocumentMetadataQuery.class);
    private final DocumentMetadataStore metadataStore = mock(DocumentMetadataStore.class);
    private final ElasticsearchChunkStore chunkStore = mock(ElasticsearchChunkStore.class);
    private final DocumentIndexLock lock = mock(DocumentIndexLock.class);
    private final DocumentIndexLock.LockHandle handle = mock(DocumentIndexLock.LockHandle.class);
    private final DocumentDeletionService service = new DocumentDeletionService(query, metadataStore, chunkStore, lock);

    @Test
    void deletesChunksBeforeMetadataAndReleasesTheDocumentLock() {
        when(lock.acquire("doc-1")).thenReturn(handle);
        when(query.findDocument("doc-1")).thenReturn(Optional.of(document()));

        service.delete("doc-1");

        InOrder order = inOrder(lock, query, chunkStore, metadataStore, handle);
        order.verify(lock).acquire("doc-1");
        order.verify(query).findDocument("doc-1");
        order.verify(chunkStore).deleteDocumentChunks("doc-1");
        order.verify(metadataStore).delete("doc-1");
        order.verify(handle).close();
    }

    @Test
    void leavesMetadataInPlaceWhenElasticsearchDeletionFails() {
        when(lock.acquire("doc-1")).thenReturn(handle);
        when(query.findDocument("doc-1")).thenReturn(Optional.of(document()));
        doThrow(new ChunkDeleteException("failed")).when(chunkStore).deleteDocumentChunks("doc-1");

        assertThatThrownBy(() -> service.delete("doc-1"))
                .isInstanceOf(ChunkDeleteException.class);
        verify(metadataStore, never()).delete("doc-1");
        verify(handle).close();
    }

    @Test
    void returnsNotFoundWithoutTouchingElasticsearch() {
        when(lock.acquire("missing")).thenReturn(handle);
        when(query.findDocument("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete("missing"))
                .isInstanceOf(DocumentNotFoundException.class);
        verify(chunkStore, never()).deleteDocumentChunks("missing");
    }

    @Test
    void reportsMetadataFailureSoTheDeletionCanBeRetried() {
        when(lock.acquire("doc-1")).thenReturn(handle);
        when(query.findDocument("doc-1")).thenReturn(Optional.of(document()));
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(metadataStore).delete("doc-1");

        assertThatThrownBy(() -> service.delete("doc-1"))
                .isInstanceOf(DocumentMetadataDeleteException.class);
        verify(chunkStore).deleteDocumentChunks("doc-1");
        verify(handle).close();
    }

    @Test
    void propagatesAnIndexingConflict() {
        when(lock.acquire("doc-1")).thenThrow(new DocumentIndexingConflictException("doc-1"));
        assertThatThrownBy(() -> service.delete("doc-1"))
                .isInstanceOf(DocumentDeletionConflictException.class);
    }

    private DocumentSummary document() {
        return new DocumentSummary("doc-1", "notes.txt", "TEXT", "hash", 10, 1,
                "ing-1", "COMPLETED", Instant.EPOCH, Instant.EPOCH);
    }
}
