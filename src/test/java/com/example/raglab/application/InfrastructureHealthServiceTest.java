package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

class InfrastructureHealthServiceTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
    private final RedisConnection redisConnection = mock(RedisConnection.class);
    private final InfrastructureHealthService service =
            new InfrastructureHealthService(jdbcTemplate, redisTemplate);

    @BeforeEach
    void setUp() {
        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(redisConnection);
    }

    @Test
    void shouldReportUpWhenMysqlAndRedisRespond() {
        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(redisConnection.ping()).thenReturn("PONG");

        var health = service.health();

        assertThat(health.status()).isEqualTo("UP");
        assertThat(health.components().get("mysql").status()).isEqualTo("UP");
        assertThat(health.components().get("redis").status()).isEqualTo("UP");
    }

    @Test
    void shouldReportDownWhenMysqlFails() {
        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class))
                .thenThrow(new IllegalStateException("database unavailable"));
        when(redisConnection.ping()).thenReturn("PONG");

        var health = service.health();

        assertThat(health.status()).isEqualTo("DOWN");
        assertThat(health.components().get("mysql").message()).contains("database unavailable");
        assertThat(health.components().get("redis").status()).isEqualTo("UP");
    }
}
