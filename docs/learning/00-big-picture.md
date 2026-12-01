# Part 0: The Big Picture

Imagine a buyer clicks **Release Escrow** at 2:00 AM. Everything looks like one button click, but behind the scenes, that request crosses 8 layers. If any layer crashes mid-flight, you either lose money, double-pay the seller, or leave the buyer staring at a spinner.

## End-to-End Request Flow

```mermaid
flowchart LR
    B[Buyer Browser] -->|HTTPS /api/escrows/1/release| ING[K8s Ingress / Nginx]
    ING --> POD[Backend Pod]
    POD -->|1. Rate Limit| RD[(Redis)]
    POD -->|2. Lua Lock| RD
    POD -->|3. Tx + Row Lock| PG[(PostgreSQL)]
    PG -->|4. Ledger + Outbox Row| PG
    PUB[OutboxPublisher] -->|5. SKIP LOCKED| PG
    PUB -->|6. Publish| KF[(Kafka)]
    KF -->|7. Consume| CON[EscrowEventConsumer]
    CON -->|8. Dedupe + Audit| PG
```

## What If It Crashes Here?

| Step | What Happens | What Breaks If It Crashes Here |
|---|---|---|
| **1. Nginx / Ingress** | Routes `/api` to `backend:8080` | Browser gets `502 Bad Gateway`; readiness probe stops traffic to dead pods. |
| **2. Rate Limiter (Redis)** | Checks IP/account counter | If Redis is down, we must decide: fail-open (allow) or fail-closed (block). |
| **3. Redis Distributed Lock** | `SET NX` with TTL | Prevents two backend replicas from racing on the same escrow at the same time. |
| **4. DB Transaction** | Updates `EscrowTransaction`, writes `LedgerEntry` + `OutboxEvent` | Atomic rollback! Either all 3 commit or none do. No half-paid escrows. |
| **5. OutboxPublisher** | Polls `outbox_event` with `FOR UPDATE SKIP LOCKED` | If publisher crashes before marking `PUBLISHED`, it retries on next poll. |
| **6. Kafka Broker** | Stores event on `revertpay.escrow.events` | `acks=all` ensures replicas have it before acking. |
| **7. Consumer** | Reads event, checks `processed_event`, writes `audit_log` | If consumer crashes mid-way, Kafka redelivers; `processed_event` prevents duplicate audits. |

> **Reality check:** In the current branch, `RedisLockService`, `RateLimitService`, `OutboxPublisher`, and `EscrowEventConsumer` are implemented, but `EscrowService` and `AuthController` do not yet call `RedisLockService`, `RateLimitService`, or write `OutboxEvent` rows. You will wire those in as you work through Parts 2–4!
