package com.example.raglab.application;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ChatExecutionContext {
    public enum Termination { NONE, APPLICATION_TIMEOUT, SSE_CONTAINER_TIMEOUT, CLIENT_DISCONNECT,
        MODEL_CALL_TIMEOUT, MODEL_SERVICE_FAILURE, EXECUTOR_REJECTED }

    private static final ThreadLocal<ChatExecutionContext> CURRENT = new ThreadLocal<>();
    private final long acceptedNanos;
    private final long deadlineNanos;
    private final long executionLimitMillis;
    private final Duration modelCallLimit;
    private final AtomicReference<Termination> termination = new AtomicReference<>(Termination.NONE);
    private final AtomicBoolean modelCallDeadlineTriggered = new AtomicBoolean();

    public ChatExecutionContext(long acceptedNanos, Duration executionLimit, Duration modelCallLimit) {
        this.acceptedNanos = acceptedNanos;
        this.deadlineNanos = acceptedNanos + executionLimit.toNanos();
        this.executionLimitMillis = executionLimit.toMillis();
        this.modelCallLimit = modelCallLimit;
    }

    public static Scope install(ChatExecutionContext context) {
        ChatExecutionContext previous = CURRENT.get();
        CURRENT.set(context);
        return () -> { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); };
    }

    public static ChatExecutionContext current() { return CURRENT.get(); }

    public long remainingMillis() {
        return Math.max(0, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    public Duration effectiveModelCallTimeout() {
        long remaining = Math.max(1, deadlineNanos - System.nanoTime());
        return Duration.ofNanos(Math.min(modelCallLimit.toNanos(), remaining));
    }

    public long elapsedMillis() {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acceptedNanos);
    }

    public long executionLimitMillis() { return executionLimitMillis; }
    public long modelCallLimitMillis() { return modelCallLimit.toMillis(); }

    public boolean terminate(Termination cause) {
        return termination.compareAndSet(Termination.NONE, cause);
    }

    public Termination termination() { return termination.get(); }

    public void resetModelCallDeadlineTrigger() { modelCallDeadlineTriggered.set(false); }
    public void markModelCallDeadlineTriggered() { modelCallDeadlineTriggered.set(true); }
    public boolean modelCallDeadlineTriggered() { return modelCallDeadlineTriggered.get(); }

    public interface Scope extends AutoCloseable { @Override void close(); }
}
