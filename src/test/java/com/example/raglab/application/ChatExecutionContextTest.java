package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ChatExecutionContextTest {
    @Test
    void scopesTheRequestContextAndCapsModelCallsToRemainingBudget() {
        long started = System.nanoTime() - Duration.ofMillis(30).toNanos();
        ChatExecutionContext context = new ChatExecutionContext(started, Duration.ofSeconds(1),
                Duration.ofSeconds(10));
        assertThat(context.effectiveModelCallTimeout()).isLessThan(Duration.ofSeconds(1));
        assertThat(ChatExecutionContext.current()).isNull();

        try (ChatExecutionContext.Scope ignored = ChatExecutionContext.install(context)) {
            assertThat(ChatExecutionContext.current()).isSameAs(context);
        }

        assertThat(ChatExecutionContext.current()).isNull();
    }

    @Test
    void recordsOnlyTheFirstTerminationCause() {
        ChatExecutionContext context = new ChatExecutionContext(System.nanoTime(), Duration.ofSeconds(2),
                Duration.ofSeconds(1));

        assertThat(context.terminate(ChatExecutionContext.Termination.APPLICATION_TIMEOUT)).isTrue();
        assertThat(context.terminate(ChatExecutionContext.Termination.CLIENT_DISCONNECT)).isFalse();
        assertThat(context.termination()).isEqualTo(ChatExecutionContext.Termination.APPLICATION_TIMEOUT);
    }

    @Test
    void recordsAndResetsAnExplicitModelCallDeadlineSignal() {
        ChatExecutionContext context = new ChatExecutionContext(System.nanoTime(), Duration.ofSeconds(2),
                Duration.ofMillis(50));

        context.markModelCallDeadlineTriggered();
        assertThat(context.modelCallDeadlineTriggered()).isTrue();
        context.resetModelCallDeadlineTrigger();
        assertThat(context.modelCallDeadlineTriggered()).isFalse();
    }
}
