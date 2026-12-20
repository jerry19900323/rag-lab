package com.example.raglab.infrastructure.web;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class PublicWebPageClientTest {

    private final PublicWebPageClient client = new PublicWebPageClient(
            Duration.ofSeconds(1), Duration.ofSeconds(1), 1024);

    @Test
    void shouldRejectLoopbackDestination() {
        assertThatThrownBy(() -> client.fetch(URI.create("http://127.0.0.1/internal")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Private and local");
    }

    @Test
    void shouldRejectUnsupportedScheme() {
        assertThatThrownBy(() -> client.fetch(URI.create("file:///etc/passwd")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid absolute");
    }
}
