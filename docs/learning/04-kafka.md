# Part 4: Kafka & The Transactional Outbox

When an escrow is released, you want to send an email, write an audit log, and update analytics. If `EscrowService` calls all three synchronously, a slow SMTP server makes the buyer's "Release" button hang for 10 seconds—and if analytics is down, the payment fails.

## 1. Why Events?
Decoupling! `EscrowService` records the state change and emits an event. Consumers (notifications, audit, analytics) react asynchronously.

## 2. Core Concepts
- **Topic (`revertpay.escrow.events`):** A named stream of events.
- **Partition:** A topic is split into 3 partitions (like 3 parallel lanes).
- **Key (`escrowId`):** Kafka hashes the key to pick a partition. Using `escrowId` guarantees **all events for Escrow #42 land in the same partition in order**. With a random key, `CREATED` could arrive *after* `RELEASED`!
- **Offset:** Sequential ID of a message in a partition.
- **Consumer Group (`revertpay-group`):** Multiple instances share partitions; each partition is read by only 1 consumer in the group.

## 3. The Dual-Write Problem & Transactional Outbox
**The bug:** You commit the DB transaction, then call `kafkaTemplate.send()`. What if Kafka is down? The money moved, but no event was ever published. What if you publish *before* DB commit and the DB rolls back? You sent a "Payment Released" email for a failed payment!

**The fix (Transactional Outbox):**
1. Write `OutboxEvent` to the `outbox_event` table **inside the same DB transaction** as the escrow update.
2. `OutboxPublisher` (`@Scheduled`) polls `OutboxEventRepository.findPendingForUpdateSkipLocked()`:
```sql
SELECT * FROM outbox_event WHERE status = 'PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED
```
**Why `SKIP LOCKED`?** If 2 backend pods run `OutboxPublisher` at the same time, Pod A locks rows 1–50, and Pod B *skips* those locked rows instead of blocking or double-publishing.

## 4. Delivery Guarantees & Idempotent Consumer
- **At-most-once:** Fire and forget (can lose events).
- **At-least-once:** Retry until acked (can duplicate events).
- **RevertPay's choice:** **At-least-once + Idempotent Consumer** (`EscrowEventConsumer`).

From `backend/src/main/java/com/revertpay/kafka/EscrowEventConsumer.java`:
```java
        if (event.eventId() != null && processedEventRepository.existsById(event.eventId())) {
            log.debug("Skipping duplicate event {}", event.eventId());
            return;
        }
```
If Kafka redelivers the same `eventId`, `processed_event` catches it and skips writing a duplicate `audit_log`.

## 5. Producer Reliability: `acks=all` & `enable.idempotence=true`
- `acks=all`: Leader waits for all in-sync replicas before acking—zero data loss on broker crash.
- `enable.idempotence=true`: Broker deduplicates retries from the same producer session.

## 6. Retries & Dead-Letter Topic (DLT)
If a malformed JSON message ("poison pill") crashes the consumer, it blocks the entire partition forever. `KafkaConfig` configures `DefaultErrorHandler` with `FixedBackOff(1000L, 3L)` and `DeadLetterPublishingRecoverer`—after 3 retries, the poison message moves to `revertpay.escrow.events.DLT` so healthy messages keep flowing.

> **Reality check:** `OutboxEvent`, `OutboxPublisher`, and `EscrowEventConsumer` are implemented, but `EscrowService` does not yet save `OutboxEvent` rows during transitions.

## 7. Consumer Lag & Rebalancing
- **Consumer lag:** `latest_offset - committed_offset`. Rising lag means consumers are slower than producers.
- **Rebalancing:** When a pod joins/leaves `revertpay-group`, Kafka pauses briefly to reassign partitions.

## 8. Break It on Purpose
1. **Redeliver an event:** Call `EscrowEventConsumer.consume(event)` twice with the same `eventId` -> only 1 `audit_log` row is created.
2. **Poison pill:** Produce invalid JSON to `revertpay.escrow.events` via `kafka-console-producer.sh` -> watch it retry 3 times and land in `revertpay.escrow.events.DLT`.

## 9. 10 Interview Questions on Kafka
1. **Why not call Kafka inside the DB transaction?** Dual-write problem: DB can commit while Kafka fails, or vice versa.
2. **How do you guarantee ordering?** Partition by `escrowId` so all events for one escrow hit the same partition.
3. **Why `FOR UPDATE SKIP LOCKED`?** Allows multiple outbox publisher pods to poll concurrently without blocking or duplicating.
4. **How do you handle duplicate messages?** Store `eventId` in `processed_event` (idempotent consumer).
5. **What is a poison pill and how do you handle it?** A message that always fails deserialization/processing; route to a `.DLT` after bounded retries.
6. **What does `acks=all` do?** Waits for all in-sync replicas to write the record.
7. **What does `enable.idempotence=true` do?** Prevents duplicate writes on producer network retries.
8. **What is consumer lag?** Difference between the latest produced offset and the consumer's committed offset.
9. **What happens during a consumer group rebalance?** Partitions are reassigned across active consumers in the group.
10. **Why at-least-once + idempotency over Kafka transactions?** Simpler, works across DB + Kafka without 2-phase commit.
