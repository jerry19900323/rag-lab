package com.example.raglab.infrastructure.elasticsearch;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.ExistsAliasRequest;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.elasticsearch.indices.GetMappingRequest;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.elasticsearch.indices.PutAliasRequest;
import co.elastic.clients.elasticsearch.indices.PutMappingRequest;
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RagChunkIndexInitializerTest {

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
    private final RagChunkIndexInitializer initializer = new RagChunkIndexInitializer(client);

    @BeforeEach
    void setUp() throws Exception {
        when(client.indices()).thenReturn(indices);
        TypeMapping complete = RagChunkIndexDefinition.mapping();
        GetMappingResponse mappingResponse = GetMappingResponse.of(response -> response
                .mappings(RagChunkIndexDefinition.INDEX_NAME, IndexMappingRecord.of(record -> record
                        .item(complete).mappings(complete))));
        when(indices.getMapping(any(GetMappingRequest.class))).thenReturn(mappingResponse);
    }

    @Test
    void shouldCreateIndexAndAliasWhenIndexDoesNotExist() throws Exception {
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(false));

        initializer.initialize();

        verify(indices).create(any(CreateIndexRequest.class));
        verify(indices, never()).putAlias(any(PutAliasRequest.class));
    }

    @Test
    void shouldDoNothingWhenIndexAndAliasAlreadyExist() throws Exception {
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(true));
        when(indices.existsAlias(any(ExistsAliasRequest.class))).thenReturn(new BooleanResponse(true));

        initializer.initialize();

        verify(indices, never()).create(any(CreateIndexRequest.class));
        verify(indices, never()).putMapping(any(PutMappingRequest.class));
        verify(indices, never()).putAlias(any(PutAliasRequest.class));
    }

    @Test
    void shouldAttachMissingAliasToExistingIndex() throws Exception {
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(true));
        when(indices.existsAlias(any(ExistsAliasRequest.class))).thenReturn(new BooleanResponse(false));

        initializer.initialize();

        verify(indices, never()).create(any(CreateIndexRequest.class));
        verify(indices, never()).putMapping(any(PutMappingRequest.class));
        verify(indices).putAlias(any(PutAliasRequest.class));
    }

    @Test
    void addsOnlyMissingFieldsWithoutResendingExistingVectorDimensions() throws Exception {
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(true));
        when(indices.existsAlias(any(ExistsAliasRequest.class))).thenReturn(new BooleanResponse(true));
        TypeMapping existing = new TypeMapping.Builder()
                .properties("embedding", property -> property.denseVector(vector -> vector.dims(1024)))
                .build();
        GetMappingResponse mappingResponse = GetMappingResponse.of(response -> response
                .mappings(RagChunkIndexDefinition.INDEX_NAME, IndexMappingRecord.of(record -> record
                        .item(existing).mappings(existing))));
        when(indices.getMapping(any(GetMappingRequest.class))).thenReturn(mappingResponse);

        initializer.initialize();

        ArgumentCaptor<PutMappingRequest> request = ArgumentCaptor.forClass(PutMappingRequest.class);
        verify(indices).putMapping(request.capture());
        assertThat(request.getValue().properties()).doesNotContainKey("embedding");
        assertThat(request.getValue().properties()).containsKey("embeddingModelKey");
    }
}
