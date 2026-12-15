package com.example.raglab.infrastructure.jdbc;

import com.example.raglab.application.DocumentIndexLock;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkStore;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Retries deletion of obsolete ES generations after the DB version switch. */
@Component
@EnableScheduling
public class DocumentGenerationCleanupJob {
    private static final Logger logger = LoggerFactory.getLogger(DocumentGenerationCleanupJob.class);
    private final JdbcTemplate jdbc;
    private final DocumentMetadataQuery documents;
    private final DocumentIndexLock lock;
    private final ElasticsearchChunkStore chunks;

    public DocumentGenerationCleanupJob(JdbcTemplate jdbc, DocumentMetadataQuery documents,
            DocumentIndexLock lock, ElasticsearchChunkStore chunks) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.lock = lock;
        this.chunks = chunks;
    }

    @Scheduled(fixedDelayString = "${rag.indexing.cleanup-delay-ms:30000}")
    public void cleanup() {
        List<CleanupTask> tasks = jdbc.query("""
                SELECT document_id, keep_ingestion_id
                FROM rag_es_generation_cleanup
                WHERE ready_at <= CURRENT_TIMESTAMP(6)
                ORDER BY ready_at ASC LIMIT 50
                """, (rs, row) -> new CleanupTask(rs.getString(1), rs.getString(2)));
        for (CleanupTask task : tasks) {
            try (DocumentIndexLock.LockHandle ignored = lock.acquire(task.documentId())) {
                DocumentSummary current = documents.findDocument(task.documentId()).orElse(null);
                if (current == null) {
                    jdbc.update("DELETE FROM rag_es_generation_cleanup WHERE document_id = ? "
                            + "AND keep_ingestion_id = ?", task.documentId(), task.keepIngestionId());
                    continue;
                }
                if (!"COMPLETED".equals(current.status()) || current.currentIngestionId() == null)
                    continue;
                chunks.deleteOlderGenerations(task.documentId(), current.currentIngestionId());
                jdbc.update("DELETE FROM rag_es_generation_cleanup WHERE document_id = ? "
                        + "AND keep_ingestion_id = ?", task.documentId(), task.keepIngestionId());
            } catch (RuntimeException failure) {
                logger.warn("ES generation cleanup will retry: documentId={}, exceptionType={}",
                        task.documentId(), failure.getClass().getSimpleName(), failure);
            }
        }
    }

    private record CleanupTask(String documentId, String keepIngestionId) {}
}
