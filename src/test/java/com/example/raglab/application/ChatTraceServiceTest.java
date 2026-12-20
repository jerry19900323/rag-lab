package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.RedisSystemException;

class ChatTraceServiceTest {
    @Test
    void persistsFailureTraceOnAnIndependentWorker() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> lists = mock(ListOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> sets = mock(SetOperations.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ConversationHistoryService history = mock(ConversationHistoryService.class);
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        CountDownLatch persisted = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        doAnswer(invocation -> { persisted.countDown(); return 1L; })
                .when(lists).rightPush(eq("rag:chat:traces:7:conversation-1"), org.mockito.ArgumentMatchers.anyString());
        doAnswer(invocation -> { completed.countDown(); return true; })
                .when(redis).expire(eq("rag:chat:traces:7:conversation-1"), eq(Duration.ofHours(24)));
        ChatTraceService service = new ChatTraceService(redis, history, Duration.ofHours(24));
        ChatTraceService.Trace trace = new ChatTraceService.Trace("request-failed", "question", "FAILED",
                "2026-11-14T00:00:00Z", "2026-11-14T00:00:01Z",
                List.of(Map.of("step", "request_terminated", "terminationType", "APPLICATION_TIMEOUT")),
                "APPLICATION_TIMEOUT: deadline reached");

        try {
            Thread.currentThread().interrupt();
            assertThat(service.saveFailureAsync(7L, "conversation-1", trace)).isTrue();
            Thread.interrupted();
            assertThat(persisted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
            verify(lists).trim("rag:chat:traces:7:conversation-1", -100, -1);
            verify(redis).expire("rag:chat:traces:7:conversation-1", Duration.ofHours(24));
        } finally {
            Thread.interrupted();
            service.shutdownFailureWriter();
        }
    }

    @Test
    void redisFailureInFailureWriterDoesNotEscapeToTheCancelledRequestThread() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> lists = mock(ListOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> sets = mock(SetOperations.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ConversationHistoryService history = mock(ConversationHistoryService.class);
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        org.mockito.Mockito.doThrow(new RedisSystemException("Redis unavailable", new RuntimeException("offline")))
                .when(lists).rightPush(eq("rag:chat:traces:7:conversation-1"),
                        org.mockito.ArgumentMatchers.anyString());
        ChatTraceService service = new ChatTraceService(redis, history, Duration.ofHours(24));
        ChatTraceService.Trace trace = new ChatTraceService.Trace("request-failed", "question", "FAILED",
                "2026-11-14T00:00:00Z", "2026-11-14T00:00:01Z", List.of(), "APPLICATION_TIMEOUT");

        try {
            assertThat(service.saveFailureAsync(7L, "conversation-1", trace)).isTrue();
            org.mockito.Mockito.verify(lists, org.mockito.Mockito.timeout(1000)).rightPush(
                    eq("rag:chat:traces:7:conversation-1"), org.mockito.ArgumentMatchers.anyString());
        } finally {
            service.shutdownFailureWriter();
        }
    }

    @Test
    void storesAndPagesExecutionDetailsForTheSelectedConversation() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> lists = mock(ListOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> sets = mock(SetOperations.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ConversationHistoryService history = mock(ConversationHistoryService.class);
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForSet()).thenReturn(sets);
        when(redis.opsForValue()).thenReturn(values);
        String key = "rag:chat:traces:7:conversation-1";
        ChatTraceService service = new ChatTraceService(redis, history, Duration.ofHours(24));
        ChatTraceService.Trace trace = new ChatTraceService.Trace("request-1", "question", "COMPLETED",
                "2026-11-14T00:00:00Z", "2026-11-14T00:00:01Z",
                List.of(Map.of("step", "route_selected", "route", "HISTORY", "durationMs", 10)), null);

        service.save(7L, "conversation-1", trace);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(lists).rightPush(eq(key), json.capture());
        verify(lists).trim(key, -100, -1);
        verify(redis).expire(key, Duration.ofHours(24));
        when(lists.size(key)).thenReturn(1L);
        when(lists.range(key, 0, 0)).thenReturn(List.of(json.getValue()));
        PagedResult<ChatTraceService.Trace> page = service.page(7L, "conversation-1", 0, 20);

        verify(history).totalTurns(7L, "conversation-1");
        assertThat(page.totalElements()).isEqualTo(1);
        assertThat(page.items().get(0).steps().get(0)).containsEntry("route", "HISTORY");
    }

    @Test
    void traceIsAddressableByExactRequestIdWithinTheAuthenticatedConversation() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ListOperations<String, String> lists = mock(ListOperations.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        @SuppressWarnings("unchecked") SetOperations<String, String> sets = mock(SetOperations.class);
        ConversationHistoryService history = mock(ConversationHistoryService.class);
        when(redis.opsForList()).thenReturn(lists);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        when(history.totalTurns(7L, "conversation-1")).thenReturn(1L);
        ChatTraceService service = new ChatTraceService(redis, history, Duration.ofHours(24));
        ChatTraceService.Trace trace = new ChatTraceService.Trace("request-exact", "question", "COMPLETED",
                "start", "end", List.of(), null);

        service.save(7L, "conversation-1", trace);

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq("rag:chat:trace-request:7:conversation-1:request-exact"), payload.capture(),
                eq(Duration.ofHours(24)));
        when(values.get("rag:chat:trace-request:7:conversation-1:request-exact"))
                .thenReturn(payload.getValue());
        assertThat(service.findByRequestId(7L, "conversation-1", "request-exact").requestId())
                .isEqualTo("request-exact");
        verify(history).totalTurns(7L, "conversation-1");
        service.shutdownFailureWriter();
    }
}
