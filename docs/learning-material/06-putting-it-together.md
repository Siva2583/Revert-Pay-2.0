# Part 6: Integration, Incident Drills & Interview Kit

## 6.1 End-to-End Request Trace ("Release Escrow")
1. **Ingress / Nginx** -> routes `/api/escrows/{id}/release` to `backend:8080`.
2. **Redis Rate Limiter & Lua Lock** -> acquires `escrow:{id}` lock with TTL.
3. **PostgreSQL Transaction** -> updates `EscrowTransaction`, writes double-entry `LedgerEntry` rows, inserts `OutboxEvent` (`PENDING`).
4. **OutboxPublisher** -> polls with `FOR UPDATE SKIP LOCKED`, publishes to `revertpay.escrow.events`, marks `PUBLISHED`.
5. **EscrowEventConsumer** -> checks `processed_event`, writes `audit_log`.

## 6.2 Production Incident Drills
1. **Escrow released twice:** Check `escrow_status_log`, verify `@Lock(PESSIMISTIC_WRITE)` + `RedisLockService`.
2. **Kafka consumer stuck:** Check `kubectl logs` and `revertpay.escrow.events.DLT` for poison pills.
3. **Backend `OOMKilled`:** `kubectl describe pod` shows exit `137`; tune `limits.memory` + `-XX:MaxRAMPercentage=75.0`.
4. **Redis down:** Rate limiter fails open; distributed lock falls back to DB pessimistic lock.
5. **Outbox table growing:** Check `OutboxPublisher` and Kafka broker health.
6. **Duplicate audit rows:** Verify `processed_event` check inside `@Transactional` in `EscrowEventConsumer`.

## 6.3 2-Week Study Plan (5–6 hrs/day)
- **Days 1–4 (Testing):** JUnit 5, Mockito, Testcontainers, `@DataJpaTest`, `@WebMvcTest`, 50-thread concurrency test.
- **Days 5–7 (Docker):** Multi-stage Dockerfiles, `docker compose up --build`, kill-postgres lab.
- **Days 8–9 (Redis):** Wire `RedisLockService` & `RateLimitService`, test fail-open/closed.
- **Days 10–11 (Kafka):** Wire `OutboxEvent` into `EscrowService`, test DLT & idempotency.
- **Days 12–14 (Kubernetes):** `kubectl apply -k k8s/` on `kind`/`minikube`, pod deletion & probe labs.

## 6.4 Interview Kit (60-Second Pitches)
- **Transactional Outbox:** *"To prevent dual-write bugs between Postgres and Kafka, RevertPay writes an `outbox_event` row in the same ACID transaction as the escrow update. A scheduled publisher polls with `FOR UPDATE SKIP LOCKED` so multiple pods publish concurrently without duplicates, and the consumer deduplicates via `processed_event`."*
- **Lock Layering:** *"We layer a Redis Lua compare-and-delete lock in front of Postgres pessimistic/optimistic locks. Redis fails fast across replicas without exhausting DB connection pools, while Postgres remains the source of truth."*
