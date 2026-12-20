package com.example.raglab.infrastructure.redis;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.application.DocumentIndexingConflictException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class RedisDocumentIndexLockTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
    private final RedisDocumentIndexLock lock =
            new RedisDocumentIndexLock(redisTemplate, Duration.ofMinutes(5));

    RedisDocumentIndexLockTest() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void shouldAcquireAndReleaseOwnedLock() {
        when(valueOperations.setIfAbsent(
                eq("rag:indexing:lock:doc-001"), anyString(), eq(Duration.ofMinutes(5))))
                .thenReturn(true);

        var handle = lock.acquire("doc-001");
        handle.close();

        verify(redisTemplate).execute(any(), anyList(), anyString());
    }

    @Test
    void shouldRejectConcurrentDocumentIngestion() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(false);

        assertThatThrownBy(() -> lock.acquire("doc-001"))
                .isInstanceOf(DocumentIndexingConflictException.class)
                .hasMessageContaining("doc-001");
    }
}
