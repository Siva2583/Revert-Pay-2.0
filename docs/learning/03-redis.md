# Part 3: Redis

Two backend pods are running behind a load balancer. At the exact same millisecond, Pod A and Pod B both receive a `release` request for Escrow #42. Without coordination, both hit Postgres, both fight over locks, or worse—a scheduled job and a user request collide.

## 1. What Redis Really Is
Redis is an **in-memory data structure store** (strings, hashes, lists, sets, sorted sets) that executes commands on a **single thread**. Because there is no disk seek and no thread-context switching, operations take **sub-millisecond** time—and `SET NX` is atomic.

## 2. Distributed Lock: `RedisLockService`
Why use Redis locks if we already have Postgres pessimistic locks?
- **Redis lock:** Protects *before* hitting the DB, coordinates across multiple services/pods, and fails fast without tying up DB connection pools.
- **DB lock:** Remains the **final source of truth** for money-critical invariants.

From `backend/src/main/java/com/revertpay/common/RedisLockService.java`:
```java
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );
```
**Why Lua compare-and-delete instead of plain `DEL`?**
1. Pod A acquires lock (`escrow:42` -> `token-A`, TTL 10s).
2. Pod A pauses (GC pause) for 12s; the lock expires!
3. Pod B acquires lock (`escrow:42` -> `token-B`).
4. Pod A wakes up and calls plain `DEL escrow:42`—**it just deleted Pod B's lock!**
The Lua script checks `get(key) == token-A` atomically before deleting, preventing Pod A from ever deleting Pod B's lock.

## 3. TTL Pitfalls & Redlock
- **TTL Pitfall:** If work takes longer than the lock TTL, two pods can run concurrently. Keep lock-protected work short, or use a watchdog (like Redisson) to renew TTL.
- **Redlock:** Redis's multi-node lock algorithm is debated (Martin Kleppmann vs Antirez) because clock skew can break safety. ForRevertPay, Redis lock is an **optimization**, while Postgres ACID transactions are the **correctness guarantee**.

## 4. Rate Limiting (`RateLimitService`)
`RateLimitService.isAllowed(key, maxRequests, window)` uses `INCR` + `EXPIRE` (fixed window) to cap login/password-reset attempts per IP/account and return `429 Too Many Requests` with `Retry-After`.
- **Fixed window:** Simple, slight burst at window boundary.
- **Sliding window:** Smoother, uses Redis Sorted Sets (`ZSET`).

## 5. Caching Without Lying
- **Safe to cache:** User public profile, static config (`@Cacheable` with TTL + `@CacheEvict` on update).
- **NEVER cache:** Account balances, escrow status, or ledger totals.
- **Cache stampede:** When a hot key expires and 1,000 requests hit the DB at once. Fix with jittered TTLs or single-flight locking.

> **Reality check:** `RedisLockService` and `RateLimitService` are implemented and unit-tested, but not yet wired into `EscrowService` or `AuthController`.

## 6. Break It on Purpose
Stop Redis while the app is running:
```bash
docker compose stop redis
```
- **Rate limiter:** Should **fail-open** (allow login, log warning) so a Redis outage doesn't lock out all users.
- **Distributed lock:** Should **fail-closed** (or fall back to DB lock) depending on your SLA—never silently skip locking on money-critical paths.

## 7. 8 Interview Questions on Redis
1. **Why is Redis fast if it's single-threaded?** In-memory RAM access, I/O multiplexing (`epoll`), and zero lock contention.
2. **Why Redis lock if you already have Postgres pessimistic locking?** Protects DB connection pools, fails fast, and coordinates across microservices.
3. **Why use a unique value + Lua script on unlock?** Prevents a stalled process from deleting another process's newly acquired lock after TTL expiry.
4. **What happens if `INCR` succeeds and the app crashes before `EXPIRE`?** Key lives forever (memory leak). Fix: use a Lua script for atomic `INCR` + `EXPIRE`.
5. **Fixed window vs sliding window rate limiting?** Fixed window is O(1) memory but allows 2x burst at boundary; sliding window is accurate.
6. **What is cache stampede?** Simultaneous DB hits when a popular key expires.
7. **What should you never cache in a payment system?** Balances, ledger entries, and mutable transaction states.
8. **What is Redlock?** A quorum-based distributed lock across N independent Redis masters.
