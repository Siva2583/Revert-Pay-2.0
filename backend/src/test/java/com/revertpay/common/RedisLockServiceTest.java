package com.revertpay.common;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisLockServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private RedisLockService lockService;

    @BeforeEach
    void setUp() {
        lockService = new RedisLockService(redisTemplate);
    }

    @Test
    void tryLockReturnsTokenWhenAcquiredAndNullOnContention() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("escrow:1"), any(), eq(Duration.ofSeconds(10))))
                .thenReturn(true)
                .thenReturn(false);

        String token = lockService.tryLock("escrow:1", Duration.ofSeconds(10));
        String secondAttempt = lockService.tryLock("escrow:1", Duration.ofSeconds(10));

        assertThat(token).isNotNull();
        assertThat(secondAttempt).isNull();
    }

    @Test
    void releaseLockUsesCompareAndDeleteLuaScript() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("escrow:1")), eq("token-123")))
                .thenReturn(1L);

        boolean released = lockService.releaseLock("escrow:1", "token-123");

        assertThat(released).isTrue();
        assertThat(lockService.releaseLock("escrow:1", null)).isFalse();
    }
}
