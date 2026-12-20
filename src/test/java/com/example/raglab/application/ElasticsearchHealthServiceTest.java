package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class ElasticsearchHealthServiceTest {

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchHealthService service = new ElasticsearchHealthService(client);

    @Test
    void shouldReportUpWhenElasticsearchAcknowledgesPing() throws IOException {
        when(client.ping()).thenReturn(new BooleanResponse(true));

        assertThat(service.health())
                .isEqualTo(ElasticsearchHealthService.ElasticsearchHealth.up());
    }

    @Test
    void shouldReportDownWhenElasticsearchCannotBeReached() throws IOException {
        when(client.ping()).thenThrow(new IOException("Connection refused"));

        assertThat(service.health())
                .isEqualTo(ElasticsearchHealthService.ElasticsearchHealth.down("Connection refused"));
    }
}
