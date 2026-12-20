package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TraceEventTimingTest {
    @Test
    void keepsTaskDurationAndSeparatesEventIntervalAndElapsedTime() {
        AtomicLong clock = new AtomicLong(0);
        TraceEventTiming timing = new TraceEventTiming(clock::get);

        clock.set(12_000_000);
        Map<String, Object> first = timing.enrich(Map.of("step", "global_vector", "durationMs", 37));
        clock.set(15_000_000);
        Map<String, Object> second = timing.enrich(Map.of("step", "retrieval_fusion"));

        assertThat(first).containsEntry("durationMs", 37)
                .containsEntry("eventIntervalMs", 12L).containsEntry("elapsedMs", 12L);
        assertThat(second).doesNotContainKey("durationMs")
                .containsEntry("eventIntervalMs", 3L).containsEntry("elapsedMs", 15L);
    }

    @Test
    void requestElapsedTimeUsesMonotonicClockAndDoesNotSumParallelDurations() {
        AtomicLong clock = new AtomicLong(100);
        TraceEventTiming timing = new TraceEventTiming(clock::get);

        clock.addAndGet(4_999_999);

        assertThat(timing.elapsedMs()).isEqualTo(4);
    }
}
