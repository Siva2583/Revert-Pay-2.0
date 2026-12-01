# 03 — Redis: coordination and fast ephemeral state

Two RevertPay replicas receive a release request for escrow 42 within milliseconds. An in-process mutex in pod A is invisible to pod B. A shared coordination service can reduce duplicate work, but the money still lives in PostgreSQL. That distinction is the heart of using Redis safely.

> [!TIP]
> REALITY CHECK: There is no Redis dependency, Redis configuration, `RedisLockService`, or `RateLimitService` in the inspected backend source/POM. This chapter proposes designs and experiments; it does not claim the application currently uses Redis.

## Why Redis is fast—and what “fast” costs

Redis offers in-memory data structures through a network protocol: strings, hashes, lists, sets, sorted sets, streams and more. A command is processed by the server's event loop, which avoids many per-command thread synchronization costs; modern Redis also uses I/O threads for some networking and internals vary by version. It is not “free RAM”: network round trips, serialization, scheduling, persistence, replication, eviction and contention still matter. Redis can persist via snapshots and/or append-only file depending on configuration, but persistence durability settings trade throughput/latency for recovery guarantees. TTL lets keys expire without a separate cleanup job. Many single commands are atomic relative to other commands; multi-command sequences are not automatically atomic.

Redis is appropriate for ephemeral coordination, rate counters, cache data, and some sessions. It is not a ledger. If Redis is unavailable, a financial release should still be protected by PostgreSQL transaction/locking/constraints. Avoid creating a dependency whose outage blocks every request without an explicit availability decision.

## Distributed lock timeline

```text
T1 Pod A receives release(42)
T2 Pod B receives duplicate release(42)
T3 A and B issue SET lock:escrow:42 <unique-token> NX PX <lease-ms>
T4 exactly one SET succeeds; other sees no acquisition
T5 owner performs a bounded operation; DB transaction locks escrow row
T6 owner releases only if stored token still equals its token
T7 if owner dies, TTL eventually makes key available
```

`NX` means set only if absent; `PX` supplies millisecond expiry. Unique token identifies the owner. Use a cryptographically strong random token, not a reusable pod name. Acquisition should be one atomic command. Release must be atomic compare-and-delete, commonly a short Lua script:

```lua
if redis.call('get', KEYS[1]) == ARGV[1] then
  return redis.call('del', KEYS[1])
else
  return 0
end
```

Plain `DEL` has a concrete race: A acquires; A pauses beyond TTL; B acquires; A resumes and deletes the key; B's live lease disappears. Compare-and-delete prevents A removing B's token. It still does not stop stale A from continuing business work after lease expiry. For systems where stale writers are dangerous, use monotonically increasing fencing tokens and have the protected resource reject older tokens. PostgreSQL row locks and durable invariants are essential regardless.

A proposed Spring integration would use `StringRedisTemplate` with a unique token, atomic `setIfAbsent(key, token, Duration)`, and a Lua script for release. The exact API and timeout policy must match the chosen Spring Data Redis version; add a Redis starter and integration tests rather than presenting a disconnected helper as protection. Lock release in `finally` is required, but compare-and-delete is the important ownership rule.

## TTL, lease renewal, Redlock debate

A TTL must exceed ordinary operation time plus scheduling/network variance, while remaining short enough to recover after a crash. No static value handles arbitrarily long pauses. Renewal can extend a lease only while token ownership remains valid; renewal itself can stall. Fencing tokens protect against expired owners only if the database/downstream resource checks them. For RevertPay, a PostgreSQL transaction and row lock should make duplicate releases safe even if Redis lease overlaps; Redis mainly reduces contention.

Redlock's multi-independent-node algorithm and its safety assumptions are debated. Critics emphasize asynchronous networks, pauses, clock/lease assumptions and stale clients; proponents argue it provides useful availability under specified assumptions. Do not present it as a universal proof of mutual exclusion. For a relational money system, prefer database-enforced invariants and treat Redis coordination as an optimization unless a rigorous failure model requires more.

## Redis lock vs PostgreSQL lock

| Mechanism | Protects | Scope | Key limitation |
|---|---|---|---|
| Redis lease | Cooperating distributed workers | Across pods | Expires; stale holder may continue |
| PostgreSQL pessimistic lock | Database row while transaction holds lock | Transactions on that DB | Holds DB resources; does not coordinate external effects |
| Optimistic version | Detects conflicting writes | Entity update | Conflict must be retried/rejected |
| Unique/check constraint | Durable data invariant | All writers to DB | Expresses only constraints modeled in schema |

The repository uses `@Lock(PESSIMISTIC_WRITE)` in `EscrowRepository.findByIdForUpdate`; `EscrowService.autoReleaseEscrow` is transactional and checks state/deadline after locking. This is database-level coordination already. A Redis lock must not replace it. Locking too broadly/for too long can reduce throughput and deadlock; transactions should remain short and acquire rows in consistent order.

## Rate limiting patterns

A naive fixed window increments `rate:user:42:minute:...` and sets expiration. `INCR` and `EXPIRE` separately have a crash window: increment succeeds, expiration does not, leaving an immortal key. A Lua script can atomically increment and set expiry on first increment. Fixed windows are simple but allow bursts across boundary (many requests at 12:00:59 and 12:01:00). Sliding logs are accurate but memory-intensive; sliding counters approximate; token bucket permits a controlled burst while bounding average rate; leaky bucket smooths output. Return HTTP 429 and useful `Retry-After` only when policy permits.

Login attempts need per-account and per-network protection, with care not to enable denial-of-service by locking a victim's account. Funding/release/refund limits should reflect abuse/risk and user experience; rate limiting must not reject a legitimate retry in a way that loses the result. Use idempotency keys for operation retries, separate from rate policy.

## Cache-aside and financial truth

Cache-aside reads Redis first, loads PostgreSQL on miss, then writes a value with TTL. Updates invalidate/update cache after commit; invalidation can race with concurrent fills and stale reads. Stampedes occur when many callers miss an expired hot key; mitigations include request coalescing, jittered TTL, and stale-while-revalidate where safe.

| Data | Safe to cache? | Reason |
|---|---|---|
| Public product information | Yes, suitable TTL | Stale display is usually tolerable |
| User profile display data | Usually | Invalidate on changes; avoid security authority from stale data |
| Escrow balance | No, not as financial authority | A stale balance must never authorize a transfer |
| Ledger entries | No | Durable audit/accounting source belongs in DB |
| Authentication metadata | Depends | Revocation and expiry semantics must be explicit |

## Break it on purpose (proposed lab)

Prerequisite: a Redis server. Since this repository has no Compose file, a disposable local server can be started with Docker if Docker is available: `docker run --name revertpay-redis-lab -p 6379:6379 -d redis:7`. Verify with `docker exec revertpay-redis-lab redis-cli PING` → `PONG`. Clean up with `docker rm -f revertpay-redis-lab`; this removes the container, not a production system. These experiments demonstrate Redis mechanics only until an application integration exists.

Acquire two owner tokens in PowerShell using `docker exec ... redis-cli SET lab:lock token-A NX PX 5000`, then try token-B; first returns `OK`, second returns nil/empty. Wait 6 seconds with `Start-Sleep -Seconds 6`, acquire B, then demonstrate why `DEL` by A is unsafe using a disposable key. Never use the unsafe sequence on an application lock. Run the Lua compare-delete via `redis-cli EVAL` with the script and key/token; only matching token removes it. To test outage, `docker stop revertpay-redis-lab`, observe `redis-cli` connection error, then `docker start ...` and `PING`. If Redis is unavailable, an unwired application will simply be unaffected; do not infer fail-open behavior from that.

Fail-open/closed is a product decision. For a Redis lock outage, database row lock remains the correctness mechanism, so a safe fallback may proceed with DB protection if capacity permits; otherwise reject/retry to protect availability. For a security rate limit, fail-open risks abuse and fail-closed blocks users; choose per endpoint, monitor, and document. For cached profile reads, fallback to DB is generally acceptable; for balance authorization, always consult authoritative transactional data.

## Debugging

Inspect `INFO`, `SLOWLOG`, latency, memory/evictions, key TTL, connection pool saturation, and command errors. Use `TTL key` (`-2` missing, `-1` no expiry) and `GET` only for known lab keys; never dump secrets. A high command rate may mean a hot key; network latency can dominate despite memory speed. For lock incidents log operation ID, owner token fingerprint (not secret token), acquisition latency, lease duration, release result, and DB outcome. Do not log authentication tokens or full sensitive payloads.

## Interview preparation: eight questions

1. **Why Redis lock if PostgreSQL already has pessimistic locking?** Redis can coordinate work before DB contention across independent workers; PostgreSQL remains the durable guard. In this checkout the row lock exists, Redis does not.
2. **Why unique token?** It proves ownership at release; plain deletion can remove a successor's lease.
3. **What does TTL solve and not solve?** Crash recovery for abandoned keys, but not stopping a paused stale process after expiry.
4. **Why is one `SET NX PX` better than separate set/expire?** Acquisition and lease creation happen atomically, avoiding a crash between operations.
5. **What is fencing?** A monotonic generation number checked by the protected resource to reject stale lock holders.
6. **Is Redis lock a transaction?** No; it does not atomically commit PostgreSQL state or ledger rows.
7. **Which limiter fits bursty API traffic?** Token bucket often allows bounded bursts with average-rate control; choose based on policy and implementation.
8. **Why not cache escrow balance?** Cache staleness cannot authorize money movement; PostgreSQL remains the authority.

## Chapter assessment

1. Explain the stale-owner `DEL` race.
2. Why can a valid lease expire while a holder still executes?
3. Compare Redis lease and PostgreSQL row lock.
4. Why is `INCR` followed by `EXPIRE` not automatically safe?
5. When should Redis outage fail closed?
6. Code reading: locate the repository's row-lock query and caller.
7. Code reading: identify any Redis dependency in `backend/pom.xml` (there is none).
8. Code reading: which rate-limiter class is present (none in inspected source)?
9. Practical: demonstrate token ownership with disposable Redis keys.
10. Practical: define lock-outage fallback that preserves a DB invariant.

<details><summary>Assessment answers</summary>

1. A's lease expires, B acquires, A's late DEL deletes B's key.
2. Process pauses, network stalls, or work exceeds configured lease; TTL is time-based, not execution cancellation.
3. Lease coordinates workers but expires; DB row lock protects transactional DB state.
4. Crash between commands may leave a permanent counter without expiration.
5. When bypassing the control creates unacceptable security/abuse risk; policy must be endpoint-specific.
6. `EscrowRepository.findByIdForUpdate`, called by `EscrowService.autoReleaseEscrow`.
7. None; no Redis starter/client is declared.
8. None; no `RateLimitService` exists in inspected tree.
9. First unique token succeeds with `NX`, second fails; compare-delete only removes matching token.
10. Permit DB-serialized work if capacity is safe, otherwise reject transiently; never skip DB locking/constraints.

</details>
