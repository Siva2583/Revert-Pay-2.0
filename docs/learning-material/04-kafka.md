# Part 4: Kafka & The Transactional Outbox

## 4.1 Why Event-Driven?
**The Story:** `EscrowService.release()` synchronously calls Email, Audit, and Analytics. When SMTP hangs for 10 seconds, the buyer's payment button hangs too.
Kafka decouples producers from consumers using an **append-only distributed log**.

## 4.2 Core Concepts
- **Topic (`revertpay.escrow.events`):** Named stream split into 3 **partitions**.
- **Key (`escrowId`):** Guarantees all events for the same escrow land in the **same partition in order**. A random key could deliver `RELEASED` before `CREATED`.
- **Consumer Group (`revertpay-group`):** Each partition is consumed by one consumer in the group.

## 4.3 Producing & 4.4 Consuming
- `acks=all` + `enable.idempotence=true` in `application.properties` prevent data loss and duplicate broker writes.
- `@KafkaListener` in `EscrowEventConsumer` processes events and tracks `ProcessedEvent` for idempotency.

## 4.5 Delivery Semantics
RevertPay uses **at-least-once + idempotent consumer** (`processed_event` table) instead of complex 2-phase commits.

## 4.6 The Dual-Write Problem & Transactional Outbox
If you commit to Postgres and then call `kafkaTemplate.send()`, a crash between them loses the event forever.
**The Fix:**
1. Write `OutboxEvent` in the **same DB transaction** as the escrow update.
2. `OutboxPublisher` polls `OutboxEventRepository.findPendingForUpdateSkipLocked()`:
   `SELECT * FROM outbox_event WHERE status = 'PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED`
   `SKIP LOCKED` lets multiple backend pods publish concurrently without blocking or duplicating rows.
- **Reality check:** `OutboxEvent`, `OutboxPublisher`, and `EscrowEventConsumer` are implemented, but `EscrowService` does not yet write `OutboxEvent` rows.

## 4.7 Error Handling & Dead-Letter Topic (DLT)
`KafkaConfig` configures `DefaultErrorHandler` with 3 retries (`FixedBackOff(1000L, 3L)`) and `DeadLetterPublishingRecoverer` -> routes poison pills to `revertpay.escrow.events.DLT` so healthy messages keep flowing.

## 4.8 Kafka CLI & 4.9 Testing
- `kafka-topics.sh --bootstrap-server localhost:9092 --list`
- `EscrowEventConsumerTest` verifies duplicate `eventId`s are skipped.
