# Part 6: Putting It Together

## 1. Production Incident Drills

### Drill 1: Escrow Released Twice
- **Symptoms:** Seller balance credited twice; 2 `RELEASED` ledger entries.
- **Investigate:** Check `escrow_status_log`, `RedisLockService` logs, and `EscrowTransaction` locking.
- **Root Cause:** Missing `@Lock(PESSIMISTIC_WRITE)` or `@Version` in DB + `RedisLockService` not wired.
- **Fix:** Enforce optimistic/pessimistic DB lock + Redis Lua lock.

### Drill 2: Kafka Consumer Stuck
- **Symptoms:** Consumer lag climbing; no new `audit_log` rows.
- **Investigate:** `kubectl logs` on `backend`; check `revertpay.escrow.events.DLT`.
- **Root Cause:** Poison-pill message failing deserialization before `DefaultErrorHandler` DLT was configured.
- **Fix:** Route failed messages to `.DLT` after 3 retries.

### Drill 3: Backend `OOMKilled`
- **Symptoms:** Pod restarts every few minutes; `kubectl describe pod` shows `Reason: OOMKilled`, exit `137`.
- **Investigate:** Compare `k8s/backend.yaml` memory `limits` vs JVM heap.
- **Root Cause:** JVM allocated more heap than the 1Gi container limit.
- **Fix:** Keep `-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0` and tune `limits.memory`.

### Drill 4: Redis Down
- **Symptoms:** `RedisConnectionFailureException` in logs.
- **Investigate:** `docker compose ps` / `kubectl get pods` for `redis`.
- **Root Cause:** Redis pod crashed or evicted.
- **Fix:** Rate limiter fails open; escrow transitions fall back to DB locks or fail closed.

### Drill 5: Outbox Table Growing Forever
- **Symptoms:** `outbox_event` has 500k `PENDING` rows; disk filling up.
- **Investigate:** Check `OutboxPublisher` logs and Kafka broker health.
- **Root Cause:** Kafka unreachable or `OutboxPublisher` disabled.
- **Fix:** Restore Kafka, let `SKIP LOCKED` drain backlog, and add a cleanup job for old `PUBLISHED` rows.

### Drill 6: Duplicate Audit Rows
- **Symptoms:** 2 `audit_log` rows for the same `eventId`.
- **Investigate:** Check `processed_event` table and `EscrowEventConsumer`.
- **Root Cause:** `processed_event` check bypassed or not in the same `@Transactional` boundary.
- **Fix:** Check `processedEventRepository.existsById(eventId)` inside `@Transactional`.

---

## 2. 2-Week Study Schedule

| Day | Focus | Build / Break | 5-Question Self-Quiz |
|---|---|---|---|
| **1–2** | Unit Tests + Mockito | Read `EscrowTransitionServiceTest`; write `DisputeServiceTest` | Mock vs Spy? `@Mock` vs `@MockBean`? |
| **3–4** | Testcontainers + Slices | Run `@DataJpaTest` + `@WebMvcTest` | Why Postgres over H2? What does `@WebMvcTest` load? |
| **5–7** | Docker & Compose | `docker compose up --build`; kill Postgres mid-run | Multi-stage? Exit 137? `service_healthy`? |
| **8–9** | Redis | Wire `RedisLockService` into `EscrowService`; stop Redis | Why Lua script? Fixed vs sliding window? |
| **10–11** | Kafka Outbox | Wire `OutboxEvent` into `EscrowService`; send poison pill | Dual-write? `SKIP LOCKED`? `acks=all`? |
| **12–14** | Kubernetes + Review | `kubectl apply -k k8s/` on `kind`; delete a pod | Readiness vs Liveness? StatefulSet? HPA? |

---

## 3. RevertPay on Your Resume & In Interviews (60-Second Pitches)
- **Transactional Outbox:** *"To avoid dual-write bugs between Postgres and Kafka, RevertPay writes an `outbox_event` row in the same ACID transaction as the escrow update. A scheduled publisher polls with `FOR UPDATE SKIP LOCKED` so multiple pods can publish concurrently without duplicates, and the consumer deduplicates via `processed_event`."*
- **Lock Layering:** *"We layer a Redis Lua compare-and-delete lock in front of Postgres pessimistic/optimistic locks. Redis fails fast across replicas without exhausting DB connection pools, while Postgres remains the source of truth."*
- **Concurrency Test:** *"We prove race-safety by firing 50 concurrent threads at the same escrow using `ExecutorService` and `CountDownLatch`, asserting exactly 1 succeeds and ledger debits equal credits."*

---

## 4. Glossary (No Jargon)
- **Idempotency:** Repeating the same request produces the exact same result without extra side effects.
- **Outbox Pattern:** Saving events in your database first, then publishing them to Kafka asynchronously.
- **SKIP LOCKED:** A SQL clause that lets workers grab unlocked rows without waiting on each other.
- **Dead-Letter Topic (DLT):** A quarantine queue for messages that keep crashing the consumer.
- **OOMKilled:** The Linux kernel killing a container because it used more RAM than its limit.
