package com.example.raglab.infrastructure.jdbc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.application.DocumentIndexLock;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class DocumentGenerationCleanupJobTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final DocumentIndexLock lock = mock(DocumentIndexLock.class);
    private final ElasticsearchChunkStore chunks = mock(ElasticsearchChunkStore.class);
    private final DocumentGenerationCleanupJob job = new DocumentGenerationCleanupJob(
            jdbc, documents, lock, chunks);

    @Test
    void deletesOlderGenerationOnlyAfterCompletion() throws Exception {
        stubPendingTask();
        when(lock.acquire("doc-1")).thenReturn(mock(DocumentIndexLock.LockHandle.class));
        when(documents.findDocument("doc-1")).thenReturn(Optional.of(document("COMPLETED")));

        job.cleanup();

        verify(chunks).deleteOlderGenerations("doc-1", "ing-current");
        verify(jdbc).update(anyString(), any(Object[].class));
    }

    @Test
    void keepsTaskWhileReplacementIsProcessing() throws Exception {
        stubPendingTask();
        when(lock.acquire("doc-1")).thenReturn(mock(DocumentIndexLock.LockHandle.class));
        when(documents.findDocument("doc-1")).thenReturn(Optional.of(document("PROCESSING")));

        job.cleanup();

        verify(chunks, never()).deleteOlderGenerations(anyString(), anyString());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stubPendingTask() throws Exception {
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(invocation -> {
            RowMapper mapper = invocation.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("doc-1");
            when(rs.getString(2)).thenReturn("ing-current");
            return List.of(mapper.mapRow(rs, 0));
        });
    }

    private DocumentSummary document(String status) {
        return new DocumentSummary("doc-1", "notes.txt", "TEXT", "hash", 5, 1,
                "ing-current", status, Instant.EPOCH, Instant.EPOCH);
    }
}
