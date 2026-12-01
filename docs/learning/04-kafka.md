# 04 — Kafka: durable event streams without pretending to get exactly once

Escrow release succeeds. Notifications, audit reporting, analytics, and downstream workflows now need to react. If the escrow service synchronously calls each one, a slow mail provider can delay money release and a failed analytics service can turn a successful operation into an error. Asynchronous events separate the core transaction from downstream work—but introduce retries, ordering scope, duplicates, and dual-write failure.

> [!TIP]
> REALITY CHECK: No Kafka dependency, topic configuration, `OutboxEvent`, `OutboxPublisher`, `ProcessedEvent`, or `EscrowEventConsumer` exists in the inspected repository. The outbox and consumer code described here are proposed architecture, not current behavior.

## Kafka map

```mermaid
flowchart LR
  P[Producer] --> B1[Broker leader]
  B1 -->|replicate| B2[Broker follower]
  B1 --> T[Topic: escrow-events]
  T --> PA[Partition 0: ordered offsets]
  T --> PB[Partition 1: ordered offsets]
  PA --> C1[Consumer group member A]
  PB --> C2[Consumer group member B]
```

A **topic** is a named stream divided into **partitions**. Each partition is an ordered append-only log with offsets. Brokers store log segments and retention policies; replication places copies on other brokers. A partition has a leader for reads/writes and followers that replicate. A producer serializes a record and chooses a partition, commonly by key hash. Consumers pull records and track offsets. Members of one consumer group divide partitions; one partition is assigned to one member of that group at a time, while different groups independently consume the stream.

For events about one escrow, key by stable `escrowId`: all events for the same escrow map to the same partition, preserving order there. Random keys distribute load but destroy per-escrow ordering; no key can lead to round-robin/sticky assignment depending on producer settings, also not a business ordering guarantee. Same key does not mean global order across all escrows, and increasing partition count can remap key-to-partition assignments. Events must include event ID, aggregate ID, event type, schema version, occurrence time, and enough payload for consumers without leaking sensitive data.

## The dual-write trap

**DB first:** transaction commits escrow `RELEASED` and ledger rows, then Kafka send fails or process crashes. Money is committed, event absent; notifications/audit downstream may never occur.

**Kafka first:** event publishes successfully, then database transaction rolls back. Consumers act on a release that never committed. A Kafka producer transaction cannot enlist PostgreSQL's ordinary JDBC transaction into one atomic commit. Simply calling `kafkaTemplate.send` inside `@Transactional` does not turn two resource managers into a single atomic system; ordering and callbacks still leave failure windows.

## Transactional outbox

Create an outbox table with stable event ID, aggregate ID, type, version, JSON payload, created time, published time/status, attempt count and last error. In the same PostgreSQL transaction that changes escrow and writes ledger, insert an outbox row. Either all commit or all roll back. A publisher claims rows, publishes to Kafka, then marks them published. A sequence diagram:

```mermaid
sequenceDiagram
  participant API as Spring service
  participant DB as PostgreSQL
  participant O as Outbox publisher
  participant K as Kafka
  participant C as Consumer
  API->>DB: BEGIN; update escrow + ledger + outbox
  DB-->>API: COMMIT
  O->>DB: claim pending rows (short transaction)
  DB-->>O: rows claimed
  O->>K: publish event (key escrowId)
  K-->>O: broker acknowledgement
  O->>DB: mark published
  K->>C: deliver record
  C->>DB: dedupe + effect + commit
  C-->>K: commit offset / acknowledge
```

Multiple publishers can select eligible rows with `FOR UPDATE SKIP LOCKED` in a transaction. Publisher A locks rows 1–2; publisher B's query skips those locked rows and can claim rows 3–4. This avoids both claiming the same rows simultaneously, provided the claim transaction and row status design are correct. Keep the DB transaction short; do not hold row locks while waiting on slow Kafka I/O. A robust pattern claims rows into a lease/status, commits, publishes, then marks complete; stale claims need recovery. Exact implementation complexity should be tested under crash and concurrent publisher scenarios.

There is still a duplicate window: Kafka acknowledges publication, publisher crashes before marking outbox row published, then retry publishes again. Thus outbox prevents lost event intent but normally gives at-least-once publication. Do not mark published before send; that changes duplicates into lost events. Monitor oldest pending age, backlog, retries, and poison events; cleanup only after retention/audit requirements are met.

## Delivery and consumer idempotency

At-most-once may lose work but avoids redelivery; at-least-once retries until acknowledged and can duplicate; “exactly once” is scoped, not magic across arbitrary external side effects. Kafka producer idempotence can deduplicate producer retries within Kafka's protocol/session semantics; it does not make consumer email/payment effects idempotent and does not solve DB/Kafka dual write.

A consumer inserts the event ID into `ProcessedEvent` with a unique constraint and applies DB effects in one transaction. If ID already exists, it treats delivery as duplicate and does not repeat effect. If effect commits but offset commit fails, Kafka redelivers; unique event ID prevents repeated DB effect. If dedupe record and effect are separate transactions, a crash between them can either duplicate or suppress work incorrectly. For external notification, write a second outbox or use provider idempotency keys.

**Proposed consumer transaction:** deserialize/validate schema; begin DB transaction; insert processed-event ID; apply audit/business DB changes; commit; then commit Kafka offset. A database duplicate-key error means prior event processed, but distinguish it from unrelated constraints. Event IDs must be globally stable across publisher retries; generating a fresh ID on each republish defeats dedupe.

## Producer reliability knobs

`acks=0` waits for no broker acknowledgement (lowest latency, highest loss risk); `acks=1` waits for leader; `acks=all` waits for required in-sync replicas. `enable.idempotence=true` works with producer retries to avoid duplicate log entries from certain retry scenarios, subject to compatible configuration and producer identity. Retries need delivery timeout and backoff bounds. Replication factor determines copies; `min.insync.replicas` with `acks=all` requires a minimum healthy replica count, trading availability for durability. A single-broker local lab cannot demonstrate production replication guarantees.

## Consumer failures, offsets, poison records

Auto-commit can advance offsets before business processing finishes, risking loss after a crash. Manual/record/batch acknowledgment policies allow processing-aware commits, but exact Spring Kafka semantics depend on listener/container configuration. Rebalances happen when members join/leave or fail; partitions are reassigned, in-flight work may repeat, and long processing beyond poll intervals can trigger group instability. Keep processing bounded, configure heartbeat/poll intervals coherently, and make effects idempotent.

A poison message always fails (malformed JSON, incompatible schema, impossible validation). Retrying forever blocks later records on that partition when offset progression is held behind the failed record. Spring Kafka's `DefaultErrorHandler` can apply bounded backoff and recover to a dead-letter topic (DLT) through a recoverer. DLT records need alerting, retention, ownership, and replay procedures; publishing to DLT itself can fail. A DLT is not a trash can that makes the original business event safe to ignore.

## Break-it lab (requires adding Kafka; not wired currently)

No Kafka service/topic exists in this repository. First create a local Kafka-compatible broker via Docker Compose using a maintained Kafka image and documented KRaft configuration for its exact version; do not assume Zookeeper is required—modern Kafka can run KRaft, while older/chosen images may require Zookeeper. Verify broker readiness and create `escrow-events` with an explicit partition count using that image's documented CLI. The application needs a Kafka dependency, bootstrap-server property, serializer, producer/consumer beans and outbox implementation before app experiments can run.

After implementing: publish two records with the same escrow key and inspect partition/offset; publish duplicate event ID and assert one `ProcessedEvent`/one audit effect; kill a consumer after DB commit but before offset acknowledgement and confirm redelivery does not duplicate DB effect; send malformed JSON and confirm bounded retries then DLT; stop broker and confirm outbox backlog grows while business transaction still succeeds; restart and observe backlog drain. Expected logs should include event ID, partition/offset, retry count and DLT routing without secrets. Use `docker compose logs -f kafka`, `docker compose ps`, and broker CLI appropriate to the selected image. Cleanup only disposable local containers/volumes; removing broker volumes deletes lab messages.

## Debugging and trade-offs

Check producer send result/exception, broker health, topic partition count, ISR, consumer group assignment, committed offsets, lag, rebalance logs, outbox age, retry/DLT counts, and schema errors. A consumer with zero lag can still be applying wrong effects; an outbox with zero pending rows can still have lost events if code marked them before sending. Keep event schemas backward compatible: add optional fields, version meaning changes, and plan consumer deployment order. Kafka adds operational complexity and is not justified for a single synchronous feature with no asynchronous requirement.

## Interview preparation: ten questions

1. **How guarantee ordering?** Key by escrow ID to one partition and preserve order there; no global topic order. Keep partition strategy stable and understand partition expansion.
2. **Why not publish inside DB transaction?** Two resource managers do not share an atomic commit; either DB or Kafka can succeed alone.
3. **What is outbox?** Persist event intent with business writes in one DB transaction; a relay publishes later, generally at least once.
4. **How does `SKIP LOCKED` help?** Concurrent publishers skip rows already locked by another claim transaction and process disjoint work.
5. **Why at-least-once?** Retries reduce loss; duplicates are handled through idempotent consumers rather than pretending a distributed end-to-end exactly-once transaction exists.
6. **What is consumer idempotency?** Reprocessing the same stable event ID leaves the same durable effect, typically via unique processed-event record in same DB transaction.
7. **What is poison message?** A record that repeatedly cannot be processed; bounded retry/DLT prevents indefinite partition blockage while preserving investigation/replay.
8. **What happens during rebalance?** Partition assignments change, in-flight work may repeat, and consumers coordinate a new group generation.
9. **Does producer idempotence make consumers idempotent?** No; it addresses producer retry duplication in Kafka, not downstream side effects.
10. **What is outbox's remaining failure window?** Broker accepts event, relay crashes before marking published, causing duplicate publish.

## Chapter assessment

1. Explain both DB-first and Kafka-first dual-write failures.
2. What ordering does an escrow key provide?
3. Why can outbox publish duplicate records?
4. Why must processed-event insert and DB effect share a transaction?
5. What can a poison record do to later records in one partition?
6. Code reading: verify whether `OutboxEvent` exists in this repository.
7. Code reading: identify any Kafka dependency in `backend/pom.xml`.
8. Code reading: explain current ledger transaction evidence without claiming event delivery.
9. Practical: outline a crash-after-commit redelivery test.
10. Practical: define DLT ownership and replay policy for a failed audit event.

<details><summary>Assessment answers</summary>

1. DB-first can lose event; Kafka-first can announce rolled-back state.
2. Per-partition ordering for records mapped to that partition, not global order.
3. Kafka accepted it but publisher crashed before its DB status update.
4. Otherwise crash between records and effect can cause duplicate or lost work.
5. Depending on error strategy and offset progression, it may stall subsequent records.
6. No such class exists in inspected tree.
7. None is declared.
8. Escrow/ledger work is database application behavior; no event publisher exists.
9. Commit DB effect + dedupe, simulate failure before offset commit, allow redelivery, assert one effect.
10. Alert, preserve original metadata, assign a team, inspect/correct cause, replay with stable event ID and auditable approval.

</details>
