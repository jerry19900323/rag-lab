package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.raglab.application.InfrastructureHealthService;
import com.example.raglab.application.InfrastructureHealthService.ComponentHealth;
import com.example.raglab.application.InfrastructureHealthService.InfrastructureHealth;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class InfrastructureHealthControllerTest {

    private final InfrastructureHealthService service = mock(InfrastructureHealthService.class);
    private final InfrastructureHealthController controller = new InfrastructureHealthController(service);

    @Test
    void shouldReturnOkWhenEveryDependencyIsUp() {
        var health = new InfrastructureHealth("UP", Map.of(
                "mysql", ComponentHealth.up(), "redis", ComponentHealth.up()));
        when(service.health()).thenReturn(health);

        assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReturnServiceUnavailableWhenAnyDependencyIsDown() {
        var health = new InfrastructureHealth("DOWN", Map.of(
                "mysql", ComponentHealth.down("unavailable"), "redis", ComponentHealth.up()));
        when(service.health()).thenReturn(health);

        assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
