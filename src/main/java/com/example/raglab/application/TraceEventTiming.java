package com.example.raglab.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Adds request timing metadata without replacing task timing supplied by the event producer. */
final class TraceEventTiming {
    private final LongSupplier nanoTime;
    private final long requestStartedNanos;
    private long previousEventNanos;

    TraceEventTiming() {
        this(System::nanoTime);
    }

    TraceEventTiming(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.requestStartedNanos = nanoTime.getAsLong();
        this.previousEventNanos = requestStartedNanos;
    }

    Map<String, Object> enrich(Map<String, Object> event) {
        long now = nanoTime.getAsLong();
        Map<String, Object> result = new LinkedHashMap<>(event);
        result.put("elapsedMs", elapsedMillis(now - requestStartedNanos));
        result.put("eventIntervalMs", elapsedMillis(now - previousEventNanos));
        previousEventNanos = now;
        return Map.copyOf(result);
    }

    long elapsedMs() {
        return elapsedMillis(nanoTime.getAsLong() - requestStartedNanos);
    }

    private long elapsedMillis(long nanos) {
        return Math.max(0, nanos / 1_000_000);
    }
}
