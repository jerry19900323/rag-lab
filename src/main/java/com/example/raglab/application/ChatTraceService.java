package com.example.raglab.application;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Stores bounded execution diagnostics for each active conversation. */
@Service
public class ChatTraceService {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(ChatTraceService.class);
    private static final String PREFIX = "rag:chat:traces:";
    private final StringRedisTemplate redis;
    private final ConversationHistoryService history;
    private final Duration ttl;
    private final JsonMapper json = new JsonMapper();
    private final ThreadPoolExecutor failureWriter;

    public ChatTraceService(StringRedisTemplate redis, ConversationHistoryService history,
            @Value("${rag.chat.history-ttl:24h}") Duration ttl) {
        this.redis = redis;
        this.history = history;
        this.ttl = ttl;
        this.failureWriter = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(64), task -> {
                    Thread thread = new Thread(task, "rag-chat-failure-trace");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    public void save(long userId, String conversationId, Trace trace) {
        String key = key(userId, conversationId);
        String value = json.writeValueAsString(trace);
        redis.opsForList().rightPush(key, value);
        redis.opsForList().trim(key, -100, -1);
        redis.expire(key, ttl);
        if (conversationId != null && trace.requestId() != null) {
            redis.opsForValue().set(requestKey(userId, conversationId, trace.requestId()), value, ttl);
            redis.opsForSet().add(requestIndexKey(userId, conversationId), trace.requestId());
            redis.expire(requestIndexKey(userId, conversationId), ttl);
        }
    }

    public boolean saveFailureAsync(long userId, String conversationId, Trace trace) {
        try {
            failureWriter.execute(() -> {
                try {
                    save(userId, conversationId, trace);
                    logger.info("Failed chat trace persisted: requestId={}, status=FAILED", trace.requestId());
                } catch (RuntimeException exception) {
                    logger.error("Failed chat trace persistence failed: requestId={}, exceptionType={}, rootCauseType={}",
                            trace.requestId(), exception.getClass().getSimpleName(), rootCauseType(exception));
                }
            });
            return true;
        } catch (RejectedExecutionException exception) {
            logger.error("Failed chat trace persistence queue is full: requestId={}, queueCapacity=64",
                    trace.requestId());
            return false;
        }
    }

    private String rootCauseType(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current.getClass().getSimpleName();
    }

    @PreDestroy
    public void shutdownFailureWriter() {
        failureWriter.shutdown();
        try {
            if (!failureWriter.awaitTermination(2, TimeUnit.SECONDS)) failureWriter.shutdownNow();
        } catch (InterruptedException exception) {
            failureWriter.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public PagedResult<Trace> page(long userId, String conversationId, int page, int size) {
        if (page < 0 || size < 1 || size > 100)
            throw new IllegalArgumentException("page must be non-negative and size must be 1 to 100");
        history.totalTurns(userId, conversationId);
        Long length = redis.opsForList().size(key(userId, conversationId));
        long total = length == null ? 0 : length;
        long offset = (long) page * size;
        if (offset >= total) return PagedResult.of(List.of(), page, size, total);
        long end = total - 1 - offset;
        long start = Math.max(0, end - size + 1);
        List<String> values = redis.opsForList().range(key(userId, conversationId), start, end);
        if (values == null) return PagedResult.of(List.of(), page, size, total);
        List<String> descending = new java.util.ArrayList<>(values);
        java.util.Collections.reverse(descending);
        List<Trace> items = descending.stream()
                .map(value -> json.readValue(value, Trace.class)).toList();
        return PagedResult.of(items, page, size, total);
    }

    public void delete(long userId, String conversationId) {
        redis.delete(key(userId, conversationId));
        var requestIds = redis.opsForSet().members(requestIndexKey(userId, conversationId));
        if (requestIds != null) for (String requestId : requestIds)
            redis.delete(requestKey(userId, conversationId, requestId));
        redis.delete(requestIndexKey(userId, conversationId));
    }

    public Trace findByRequestId(long userId, String conversationId, String requestId) {
        history.totalTurns(userId, conversationId);
        if (requestId == null || requestId.isBlank()) return null;
        String value = redis.opsForValue().get(requestKey(userId, conversationId, requestId));
        if (value == null) return null;
        Trace trace = json.readValue(value, Trace.class);
        return requestId.equals(trace.requestId()) ? trace : null;
    }

    private String requestKey(long userId, String conversationId, String requestId) {
        return "rag:chat:trace-request:" + userId + ":" + conversationId + ":" + requestId;
    }

    private String requestIndexKey(long userId, String conversationId) {
        return "rag:chat:trace-request-index:" + userId + ":" + conversationId;
    }

    private String key(long userId, String conversationId) {
        return PREFIX + userId + ":" + (conversationId == null ? "legacy" : conversationId);
    }

    public record Trace(String requestId, String question, String status, String startedAt,
            String finishedAt, List<Map<String, Object>> steps, String error,
            List<String> accessDocumentIds, Boolean provenanceKnown) {
        public Trace(String requestId, String question, String status, String startedAt,
                String finishedAt, List<Map<String, Object>> steps, String error) {
            this(requestId, question, status, startedAt, finishedAt, steps, error, List.of(), false);
        }
        public Trace {
            steps = List.copyOf(steps);
            accessDocumentIds = accessDocumentIds == null ? List.of() : List.copyOf(accessDocumentIds);
            provenanceKnown = Boolean.TRUE.equals(provenanceKnown);
        }
    }
}
