package com.example.raglab.infrastructure.elasticsearch;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch._types.mapping.DynamicMapping;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RagChunkIndexDefinitionTest {

    @Test
    void shouldDefineVersionedStrictChunkIndexAndAlias() {
        CreateIndexRequest request = RagChunkIndexDefinition.createRequest();
        Map<String, Property> properties = request.mappings().properties();

        assertThat(request.index()).isEqualTo("rag_chunks_v1");
        assertThat(request.aliases()).containsKey("rag_chunks");
        assertThat(request.mappings().dynamic()).isEqualTo(DynamicMapping.Strict);
        assertThat(properties).containsOnlyKeys(
                "documentId", "ingestionId", "fileName", "documentType", "documentHash",
                "chunkIndex", "content",
                "characterCount", "startOffset", "endOffset", "contentHash",
                "indexedAt", "schemaVersion", "sourceReferences", "embedding", "embeddingModelKey",
                "documentSummary", "documentProfile", "documentMetadata", "inheritedMetadata",
                "chunkMetadata", "metadataFilter", "retrievalText", "systemMetadata",
                "metadataDescription");
        assertThat(properties.get("documentId").isKeyword()).isTrue();
        assertThat(properties.get("content").isText()).isTrue();
        assertThat(properties.get("retrievalText").isText()).isTrue();
        assertThat(properties.get("metadataDescription").isText()).isTrue();
        assertThat(properties.get("systemMetadata").object().dynamic()).isEqualTo(DynamicMapping.False);
        assertThat(properties.get("systemMetadata").object().properties())
                .containsKeys("document_version", "summary_status", "summary_coverage");
        assertThat(properties.get("chunkIndex").isInteger()).isTrue();
        assertThat(properties.get("indexedAt").isDate()).isTrue();
        assertThat(properties.get("sourceReferences").isNested()).isTrue();
        assertThat(properties.get("sourceReferences").nested().properties())
                .containsOnlyKeys(
                        "pageNumber", "slideNumber", "sheetName", "sectionTitle", "elementType",
                        "sourceUrl", "sourceTitle", "webPageNumber");
        assertThat(properties.get("embedding").isDenseVector()).isTrue();
        assertThat(properties.get("documentSummary").isText()).isTrue();
        assertThat(properties.get("documentProfile").isBoolean()).isTrue();
        assertThat(properties.get("documentMetadata").isObject()).isTrue();
        assertThat(properties.get("documentMetadata").object().dynamic()).isEqualTo(DynamicMapping.False);
        assertThat(properties.get("inheritedMetadata").object().dynamic()).isEqualTo(DynamicMapping.False);
        assertThat(properties.get("chunkMetadata").object().dynamic()).isEqualTo(DynamicMapping.False);
        assertThat(properties.get("metadataFilter").isFlattened()).isTrue();
    }
}
