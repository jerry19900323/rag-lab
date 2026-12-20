package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class AuthSessionServiceTest {
    @Test
    void storedSessionCarriesAccountVersionAndLegacyTokenRemainsVersionOne() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        AuthSessionService sessions = new AuthSessionService(redis, Duration.ofHours(8));
        AuthUser user = new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER",
                null, "INTERNAL", 3);

        AuthSessionService.Session created = sessions.create(user);

        verify(values).set(eq("rag:auth:session:" + created.token()), eq("7:3"),
                eq(Duration.ofHours(8)));
        when(values.get("rag:auth:session:new")).thenReturn("7:3");
        when(values.get("rag:auth:session:old")).thenReturn("7");
        assertThat(sessions.findIdentity("new")).contains(new AuthSessionService.SessionIdentity(7, 3));
        assertThat(sessions.findIdentity("old")).contains(new AuthSessionService.SessionIdentity(7, 1));
    }
}
