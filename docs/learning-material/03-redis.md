# Part 3: Redis

## 3.1 What Redis Is & Why It Is Fast
**The Story:** Two backend pods receive a `release` request for Escrow #42 at the same millisecond. Without coordination, both hit Postgres connection pools and race.
Redis is an **in-memory data structure store** executing commands on a **single thread**—no disk seeks, no thread lock contention, sub-millisecond latency.
- **Data types:** Strings (`SET`, `GET`, `INCR`, `EXPIRE`), Hashes (`HSET`), Lists (`LPUSH`), Sets (`SADD`), Sorted Sets (`ZADD`).
- **Persistence:** RDB (point-in-time snapshots) and AOF (append-only command log).

## 3.2 Using Redis from Spring
`RedisConfig.java` configures `RedisTemplate<String, Object>` with `StringRedisSerializer` for keys and `GenericJackson2JsonRedisSerializer` for values, plus `StringRedisTemplate` for atomic string/counter operations.

## 3.3 Distributed Locks (`RedisLockService.java`)
```java
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );
```
- **Why unique token + Lua compare-and-delete?** If Pod A acquires a 10s lock, pauses for 12s (GC), and wakes up after Pod B acquired the lock, a plain `DEL` would delete Pod B's lock! The Lua script runs atomically on Redis's single thread and only deletes if `get(key) == token`.
- **Why Redis lock + DB lock?** Redis fails fast across replicas before hitting DB connection pools; Postgres remains the ACID source of truth.
- **Reality check:** `RedisLockService` is implemented and unit-tested (`RedisLockServiceTest`), but not yet wired into `EscrowService`.

## 3.4 Rate Limiting (`RateLimitService.java`)
Uses `INCR` + `EXPIRE` (fixed window) per IP/account to return `429 Too Many Requests` with `Retry-After`.
- **Reality check:** `RateLimitService` is implemented, but not yet wired into `AuthController` (`/api/auth/login`, `/api/auth/forgot-password`).

## 3.5 Caching Without Lying
- **Safe:** User public profiles (`@Cacheable` with TTL + `@CacheEvict` on update).
- **NEVER cache:** Account balances, escrow status, or ledger entries.
- **Cache stampede:** Mitigate with jittered TTLs.

## 3.6 Failure Behavior: Fail-Open vs Fail-Closed
- **Rate limiter:** Fail-open (allow login if Redis is down, log warning).
- **Distributed lock:** Fail-closed or fall back to DB pessimistic lock.

## 3.7 Idempotency Fast Path
Cache completed idempotency responses in Redis with TTL for fast replay, falling back to PostgreSQL as the source of truth.

### Lab: Break It on Purpose
Run `docker compose stop redis` while the app is running and observe `RedisConnectionFailureException` in `backend` logs.
