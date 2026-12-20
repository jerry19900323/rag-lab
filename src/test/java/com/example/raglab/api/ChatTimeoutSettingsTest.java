package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ChatTimeoutSettingsTest {
    @Test
    void exposesTheConfiguredInitialTimeouts() {
        ChatTimeoutSettings settings = new ChatTimeoutSettings(Duration.ofSeconds(330), Duration.ofSeconds(300),
                Duration.ofSeconds(120), Duration.ofSeconds(15));

        assertThat(settings.connect()).isEqualTo(Duration.ofSeconds(15));
        assertThat(settings.sseContainer()).isEqualTo(Duration.ofSeconds(330));
        assertThat(settings.execution()).isEqualTo(Duration.ofSeconds(300));
        assertThat(settings.modelCall()).isEqualTo(Duration.ofSeconds(120));
        assertThat(settings.heartbeat()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void rejectsAnSseContainerDeadlineThatDoesNotExceedTheApplicationDeadline() {
        assertThatThrownBy(() -> new ChatTimeoutSettings(Duration.ofSeconds(10), Duration.ofSeconds(10),
                Duration.ofSeconds(5), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sse-container must exceed execution");
    }
}
