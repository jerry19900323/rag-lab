package com.example.raglab.api;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record ChatTimeoutSettings(Duration connect, Duration sseContainer, Duration execution,
        Duration modelCall, Duration heartbeat) {
    @org.springframework.beans.factory.annotation.Autowired
    public ChatTimeoutSettings(
            @Value("${rag.chat.timeout.connect:15s}") Duration connect,
            @Value("${rag.chat.timeout.sse-container:330s}") Duration sseContainer,
            @Value("${rag.chat.timeout.execution:300s}") Duration execution,
            @Value("${rag.chat.timeout.model-call:120s}") Duration modelCall,
            @Value("${rag.chat.timeout.heartbeat:15s}") Duration heartbeat) {
        this.connect = requireRange("connect", connect, Duration.ofMillis(1), Duration.ofMinutes(2));
        this.sseContainer = requireRange("sse-container", sseContainer, Duration.ofMillis(1), Duration.ofHours(2));
        this.execution = requireRange("execution", execution, Duration.ofMillis(1), Duration.ofHours(2));
        this.modelCall = requireRange("model-call", modelCall, Duration.ofMillis(1), Duration.ofHours(1));
        this.heartbeat = requireRange("heartbeat", heartbeat, Duration.ofMillis(1), Duration.ofMinutes(5));
        if (this.sseContainer.compareTo(this.execution) <= 0)
            throw new IllegalArgumentException("rag.chat.timeout.sse-container must exceed execution");
        if (!this.heartbeat.minus(this.execution).isNegative())
            throw new IllegalArgumentException("rag.chat.timeout.heartbeat must be shorter than execution");
    }

    public ChatTimeoutSettings(Duration sseContainer, Duration execution, Duration modelCall, Duration heartbeat) {
        this(Duration.ofSeconds(15), sseContainer, execution, modelCall, heartbeat);
    }

    private static Duration requireRange(String name, Duration value, Duration minimum, Duration maximum) {
        if (value == null || value.compareTo(minimum) < 0 || value.compareTo(maximum) > 0)
            throw new IllegalArgumentException("rag.chat.timeout." + name + " is outside its allowed range");
        return value;
    }
}
