package com.revertpay.common;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RedisLockService {

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    @Value("${app.redis.lock-ttl-seconds:10}")
    private long defaultLockTtlSeconds;

    public String tryLock(String key) {
        return tryLock(key, Duration.ofSeconds(defaultLockTtlSeconds));
    }

    public String tryLock(String key, Duration ttl) {
        String lockValue = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, lockValue, ttl);
        return Boolean.TRUE.equals(acquired) ? lockValue : null;
    }

    public boolean releaseLock(String key, String lockValue) {
        if (lockValue == null) {
            return false;
        }
        Long result = redisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), lockValue);
        return result != null && result > 0;
    }
}
