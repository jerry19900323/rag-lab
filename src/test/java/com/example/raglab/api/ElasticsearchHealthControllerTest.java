package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.raglab.application.ElasticsearchHealthService;
import com.example.raglab.application.ElasticsearchHealthService.ElasticsearchHealth;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class ElasticsearchHealthControllerTest {

    private final ElasticsearchHealthService service = mock(ElasticsearchHealthService.class);
    private final ElasticsearchHealthController controller = new ElasticsearchHealthController(service);

    @Test
    void shouldReturnOkWhenElasticsearchIsUp() {
        when(service.health()).thenReturn(ElasticsearchHealth.up());

        ResponseEntity<ElasticsearchHealth> response = controller.health();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(ElasticsearchHealth.up());
    }

    @Test
    void shouldReturnServiceUnavailableWhenElasticsearchIsDown() {
        ElasticsearchHealth health = ElasticsearchHealth.down("Connection refused");
        when(service.health()).thenReturn(health);

        ResponseEntity<ElasticsearchHealth> response = controller.health();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).isEqualTo(health);
    }
}
