package com.example.raglab.infrastructure.elasticsearch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ElasticsearchChunkDocumentTest {

    @Test
    void shouldBuildDeterministicElasticsearchId() {
        ElasticsearchChunkDocument chunk = new ElasticsearchChunkDocument(
                "doc-001", "batch-001", "guide.pdf", "PDF", "document-hash", 3,
                "content", 7, 10, 17,
                List.of(), "hash", Instant.EPOCH, ElasticsearchChunkDocument.SCHEMA_VERSION);

        assertThat(chunk.elasticsearchId()).isEqualTo("doc-001:batch-001:3");
        assertThat(chunk.schemaVersion()).isEqualTo("v2");
    }
}
