package com.pointpay.guard.infrastructure.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

/** 락을 잡은 뒤 Redis가 끊겨 해제에 실패하는 상황을 검증한다. */
class RedisPaymentLockManagerTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final RedisPaymentLockManager lockManager =
            new RedisPaymentLockManager(redisTemplate, new PointPayRedisProperties());

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("Redis 응답 없음"));
    }

    @Test
    void returnsActionResultWhenReleaseFailed() {
        assertThat(lockManager.execute("order:1", () -> "결제 결과")).isEqualTo("결제 결과");
    }

    @Test
    void keepsActionExceptionWhenReleaseFailed() {
        IllegalStateException actionFailure = new IllegalStateException("처리 실패");

        assertThatThrownBy(() -> lockManager.execute("order:1", () -> {
            throw actionFailure;
        })).isSameAs(actionFailure);
    }
}
