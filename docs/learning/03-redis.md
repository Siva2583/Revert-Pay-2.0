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

## A proposed lock protocol and its boundaries

A lock protocol is more than “set a key, run code, delete key.” It needs a key namespace, owner token, acquisition timeout, lease duration, busy behavior, release semantics, observability, and a defined interaction with the database. For escrow 42, the lock name should identify the resource and operation (`revertpay:escrow:42:release`) rather than the user alone. A refund operation might have a different business key or deliberately share a broader escrow lock, depending on whether release/refund must serialize together. That decision follows the invariant, not convenience.

Acquisition outcomes need distinct handling: acquired; already held (another request is working); Redis unreachable; command timed out with uncertain result. The last case is subtle: a timed-out client cannot know whether Redis executed `SET` but its response was lost. It must not assume success and run unguarded. A safe implementation may attempt a token-checked read or simply return a retryable response and let TTL clean up; it still relies on database protection. On release, a network timeout leaves uncertainty, but owner-token comparison prevents deleting another owner's key.

The lock should be acquired before entering a long database transaction where possible, but lock acquisition itself does not guarantee the transaction begins immediately. If the lock is held while waiting for a DB connection, lease time is consumed. Conversely, acquiring inside an open transaction can hold DB resources while waiting for Redis. Keep the sequence bounded and monitor both Redis acquisition latency and DB pool wait. Avoid holding either resource while performing slow email, HTTP, or Kafka calls.

A Redis lease and database lock form layered mechanisms with different lifetimes. Once the PostgreSQL transaction has successfully locked the escrow row, another transaction attempting the same row waits regardless of Redis. If Redis lease expires during the DB transaction, a second pod may obtain the Redis key but still blocks on PostgreSQL. When the first transaction commits, the second must reload and see the terminal state, then stop before posting ledger entries. The recheck-after-lock is essential; checking state before acquiring the lock is a classic time-of-check/time-of-use race.

## Atomic counter and rate-limit design detail

For a fixed window, derive a key using a time bucket, increment it atomically, set expiry only on the first increment, and return the current count. A Lua script can perform both counter increment and first-time expiry in one Redis command. If the script errors after increment, understand whether partial command effects are possible; Redis scripts execute atomically with respect to other commands, but runtime errors do not generally provide SQL-style rollback of prior writes. Keep scripts short, validate inputs before mutation, and test error behavior.

A token bucket can store token balance and last-refill time. On each request, compute elapsed time, refill up to capacity, consume one token if available, and persist updated state atomically. Time source and numeric precision matter; server-side time reduces client clock skew, though Redis cluster deployments and failover still have operational assumptions. A sliding-window log stores timestamps and prunes expired members but costs memory proportional to requests. A sliding counter combines current and previous buckets for a lower-cost approximation. There is no single best algorithm: login abuse, expensive funding requests, and ordinary reads have different fairness and burst requirements.

A per-IP limiter can punish users behind a shared carrier NAT; per-account limits can be abused to target a victim. Combine dimensions, consider progressive challenge/backoff, and avoid exposing whether a sensitive account exists. Use a documented response shape and status. Rate limit before expensive work where possible, but only after enough trusted identity is established. A request rejected with 429 should not mutate escrow or create ledger entries; assert that in tests.

## Cache consistency choices

Cache-aside invalidation after commit has a race: request A reads old DB value, request B commits a new value and deletes cache, then A writes its old value into the now-empty cache. Mitigations include versioned cache entries, write-through/update strategies, short TTLs, or accepting bounded staleness for presentation data. For financial authorization, none of these make a cache authoritative. A cached balance can be shown as a display hint only if clearly reconciled, never used to decide whether a debit is allowed.

Cache stampedes can also amplify a DB outage: one hot key expires, hundreds of requests simultaneously query PostgreSQL. Add TTL jitter to spread expirations, request coalescing per key, bounded stale reads for noncritical display data, or precomputation. Do not apply stale-while-revalidate to an escrow state transition decision. Cache invalidation must account for all write paths, including scheduled expiry, administrative correction, and future event consumers. If one path forgets invalidation, behavior becomes inconsistent and hard to reproduce.

## Redis availability, durability and topology

Redis can be standalone, replicated with Sentinel-style failover, or clustered; each topology has different failure and key-placement semantics. Replication is commonly asynchronous, so an acknowledged write may not be present on a newly promoted replica under some failures. Persistence configuration determines recovery point and latency. A lock/rate counter may tolerate loss differently from a session or durable workflow state. Do not infer “Redis is durable” from having a replica, or “Redis is volatile” from in-memory storage alone—inspect the actual persistence and failover policy.

Clustered Redis uses hash slots. Multi-key atomic operations/scripts may require all keys to occupy a compatible slot; design key names with hash tags only when needed and understand the hotspot trade-off. A single hot escrow lock key is naturally localized, but global counters can become hot. Connection pools, DNS discovery, TLS, authentication, ACL permissions, memory limits and eviction policy are production concerns. Evicting a lock key early can break coordination; use a deliberate no-eviction or isolated deployment policy for correctness-sensitive lock keys, but memory exhaustion then causes write failures. This again demonstrates why Redis cannot be the sole correctness barrier.

## Failure matrix for RevertPay decisions

| Feature | Redis unavailable/uncertain | Safe default to consider | Durable guard |
|---|---|---|---|
| Release coordination lock | Could be lock contention or network ambiguity | bounded retry/reject, or DB-protected fallback only if capacity supports it | PostgreSQL row lock, state validation, constraints |
| Login limiter | Abuse controls unavailable | often fail closed or use a conservative local fallback; avoid account-lockout DoS | authentication policy and monitoring |
| Public catalog cache | Cache miss/service outage | fail open to DB with load controls | database read availability |
| Escrow balance display | Cached value may be stale | show clearly stale/non-authoritative data or read DB | PostgreSQL ledger/account transaction |
| Session/revocation metadata | Depends on token revocation policy | explicit fail closed/open decision | signed token expiry and authoritative revocation model |

“Fail open” does not mean ignore all errors; it means the request proceeds without that optional gate. “Fail closed” means reject when the dependency cannot establish permission. Both need bounded timeouts, user-facing retry semantics, metrics, and a fallback capacity plan. If every Redis timeout waits 30 seconds, the application thread pool can exhaust before the fallback is chosen.

## Operational metrics and alerting

Track operation-level lock acquisition success, contention, timeout, duration, lease-expiry suspicion, and compare-delete result. Avoid high-cardinality metric labels containing arbitrary escrow IDs; put a correlation identifier in structured logs/traces instead. Alert on sustained latency, Redis memory pressure/evictions, connection failures, and rate-limit rejection shifts. For a lock, a high acquisition success rate alone says little about stale holders; correlate with DB lock waits and business invariant checks. Keep token values out of logs; even if random, they are temporary capabilities.

A Redis outage drill should state expected user experience before execution: should a release be rejected with a retryable response, or proceed via DB-only locking? Verify the DB pool can handle the fallback load. Inject network failure, measure timeout behavior, ensure request threads recover, and confirm no duplicate ledger records. Restore Redis and verify stale keys age out; do not clear all application keys as a recovery shortcut.

## Suggested Redis assessment extensions

For the first practical challenge, enumerate the lock state machine: absent → acquired(token A, expiry) → expired → acquired(token B) → A's stale release attempt must be a no-op. For the second, choose one endpoint and write a policy table describing Redis available, Redis slow, Redis unavailable, DB unavailable, and duplicate HTTP retry. A robust answer distinguishes abuse-control availability from financial correctness, and explains what observable metric would reveal each case.

## Script correctness, cluster retries and correctness testing

Lua release scripts should check argument count and key type assumptions, return a clear numeric result, and avoid deleting when the token differs. Keep scripts versioned/centralized so a future change is reviewed like application logic. A client timeout during `EVAL` has the same uncertain-outcome problem as a timeout during `SET`: the command may have run and the reply may be lost. The script's idempotent compare-delete behavior makes retry safer than an unconditional delete, but lock acquisition needs a fresh token and a clear policy for ambiguous success. Observe acquisition using a unique operation correlation ID, not by logging the secret token itself.

In Redis Cluster, a script touching multiple keys may require them to share a hash slot. If a lock operation needs a separate metadata key, use a deliberate hash-tag scheme and check the actual topology requirements. Do not add a global shared counter to every request if it serializes a high-volume path. For a distributed rate limit, atomic scripts need server-side time or a consistent time strategy; clients with skewed clocks can create incorrect window behavior.

A lock correctness test should exercise the protocol against real Redis, not mock `StringRedisTemplate` and assert a `setIfAbsent` call. Test competing acquisition, expiry, owner-mismatch release, matching release, Redis unavailable timeout, and behavior when operation exceeds lease. Then run the escrow invariant against PostgreSQL with Redis enabled and disabled/faulted. The latter demonstrates database fallback behavior. A test of a lock helper alone does not prove the calling service uses it on every release path; verify wiring and all entry points, including scheduled jobs and administrative actions.

## A rate-limit example with a safe test boundary

A proposed test can use a disposable Redis container, issue N requests under a fixed key and verify the first allowed count and subsequent rejection. Ensure tests use unique keys and clean them up. To test expiry, use a short TTL in the test and wait with a bounded polling condition, not a large sleep. This validates Redis command semantics, not fairness under multi-node failover or clock skew. API-level tests should assert 429 and `Retry-After` policy while checking there was no escrow state/ledger mutation.

For login, a distributed counter must avoid storing plaintext passwords or sensitive credentials in key names. Use a stable, privacy-preserving account identifier or keyed hash and a separate network dimension; carefully handle account-enumeration behavior. For escrow release, idempotency and state validation must run independently of the limiter. If retry-after is returned, clients should reuse the idempotency key, not mint a new operation identity on each retry.

## Decision exercise: should RevertPay add Redis now?

Ask what observed problem Redis solves. If PostgreSQL row locking already serializes release safely and traffic is small, Redis may add another dependency without measurable benefit. If many pods spend significant time contending on the same key, a lease can reduce wasted database work, but it introduces TTL, deployment, alerting, outage fallback and security work. Benchmark contention first, measure DB lock waits, then compare DB-only behavior with a Redis coordination layer. Keep the DB guard in both variants and compare correctness as well as throughput. Technology adoption should follow evidence, not a diagram that looks more “production.”

## Chapter wrap-up: implementation gate

Before introducing Redis to this repository, write a design note that answers: which exact requests acquire the lock; which lock key serializes release with refund; what happens on acquisition timeout; how long the lease is based on measured latency; how renewal is made safe; how a stale owner is fenced or neutralized; which database lock remains authoritative; how scheduled and HTTP paths share the rule; which Redis topology/persistence/eviction policy is selected; and what dashboards reveal lock contention and outage. If these questions do not have answers, adding a lock class is premature. The smallest responsible next step may instead be a PostgreSQL concurrency test and a measured query/lock-wait profile.

## Final Redis principle

Treat every coordination command as a protocol running over an unreliable network. A timeout is an unknown outcome, a TTL is a lease rather than a process kill, and a successful Redis write is not a PostgreSQL commit. Redis is valuable when its data model and latency solve a measured problem; it is dangerous when the team silently promotes an ephemeral key into the only authority for money movement.

When Redis is added, test against a disposable real Redis service and include an outage case. A mocked Redis client cannot expose server TTL behavior, script semantics, connection timeout behavior, or failover uncertainty. Keep the database invariant test independent so the system's essential correctness is still demonstrated without a cache/lock service.

Include the lock's busy response in the API contract: retryable conflict versus wait-with-timeout should be deliberate, bounded and observable. Do not let clients spin in immediate retries and amplify lock contention.

Trace release failures with a correlation ID across the Redis attempt and PostgreSQL transaction; never expose the raw lock capability in logs.
