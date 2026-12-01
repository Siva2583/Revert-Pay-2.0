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

## Event contracts and schema evolution

An event is a statement of a fact that has already happened, not an imperative command disguised as a notification. `EscrowReleased` describes a committed transition; `ReleaseEscrow` asks a handler to perform a transition. Confusing the two makes replay dangerous. A useful event envelope contains stable `eventId`, `eventType`, `schemaVersion`, `aggregateId`, `occurredAt`, and payload. Avoid putting access tokens, full user PII, or database credentials in a message. Consumers should validate required fields and reject unsupported versions in a controlled way.

Schema evolution must account for old producers and new consumers overlapping during deployment. Additive optional fields are usually safer than renaming/removing existing ones. A consumer should tolerate unknown fields when the serialization format allows it. A semantic change to an existing field may require a new event version/type. Replay means old records may be processed by code deployed much later, so event payloads should carry the facts needed to interpret the event at the time, not require a mutable database row to reconstruct all meaning. Conversely, copying an entire entity into every event couples schema to persistence and may expose fields accidentally.

## Partitioning, ordering and throughput choices

Kafka ordering is the append order within a partition. A key maps records to a partition according to producer partitioner and current partition count. With one key per escrow, release/shipping/refund events for that escrow can be ordered, while unrelated escrow events run in parallel. A hot aggregate can make one partition a bottleneck; adding more consumers cannot split one partition's ordered sequence. Increasing topic partitions can change key routing and create a transition where old events for an escrow are in one partition and newer events in another, potentially weakening ordering across the change. Partition count is an architectural decision, not a knob to increase casually.

Consumers within one group can process separate partitions concurrently. If a handler starts asynchronous work and acknowledges the record before that work finishes, the visible completion order can differ from log order even though Kafka delivered ordered records. If strict per-escrow processing matters, keep the operation synchronous within partition handling or design keyed serial execution and careful acknowledgements. Avoid global locking for every event; it destroys partition parallelism.

Retention is time/size policy, not a substitute for database archival or audit retention. Compaction retains latest values per key under log-compaction semantics and may remove older records; it is appropriate for changelog/state reconstruction patterns, not automatically for immutable audit history. A financial audit trail needs explicit retention/compliance storage requirements outside a casual Kafka topic configuration.

## Outbox relay state machine and operational design

Define outbox lifecycle states precisely, for example PENDING, CLAIMED with lease, PUBLISHED, and FAILED/QUARANTINED. A publisher claims a bounded batch in a transaction, writes claim owner/expiry, commits, and performs network send outside the row-lock transaction. After acknowledgement it marks published conditionally against its claim token. If the process crashes after claim but before send, lease expiry makes row reclaimable. If it crashes after send but before status update, duplicate publish is expected. If a claim lease expires during a slow send, another publisher may publish simultaneously; use reasonable send timeout/lease, claim renewal or conservative single-flight behavior, while still relying on consumer idempotency.

`FOR UPDATE SKIP LOCKED` is a row-claiming building block, not an end-to-end queue protocol. Query order, batch size, indexes, transaction duration, stale claims and poison rows matter. Index pending status plus creation time (in a way supported by the chosen schema), and avoid scanning an ever-growing published history on every poll. A transaction that locks many rows and then waits on Kafka blocks cleanup and other writers. A publisher should cap batch size and network timeout, record last failure, and use backoff with jitter. Do not retry permanent schema errors at high frequency forever.

Outbox payload retention should be decided with audit/replay needs. Deleting published rows too early makes incident reconstruction harder; retaining them forever can bloat indexes and backups. Archive in bounded batches, and keep enough metadata to establish event identity and publication status. Alert on oldest unprocessed row age, failed-row count, relay heartbeat and publication latency. Alert on backlog trend before database storage reaches exhaustion.

## Offset commit patterns and database effects

With record acknowledgment, a listener typically acknowledges only after processing reaches its configured boundary. A manual acknowledgment API does not itself make DB and Kafka atomic. Consider: consumer DB transaction commits, then offset commit fails. Record returns; dedupe is needed. If offset commits before DB work commits, a crash can lose the effect. Therefore a common robust flow commits the DB transaction first, then Kafka offset; it deliberately accepts redelivery and makes the DB effect idempotent. Framework transaction synchronization can coordinate operations in particular ways, but do not infer a distributed atomic transaction unless both resource managers participate in a supported protocol and its failure/recovery cost is accepted.

For batch listeners, a failure in one record affects what offsets can be committed for the batch. Error handler seek/retry semantics and acknowledgment mode must be understood from the actual Spring Kafka version/configuration. A DLT recoverer may publish the failed record to another topic, but failure during DLT publication has its own retry path. Preserve original topic, partition, offset, key and exception metadata so a replay can be traced. Replaying a DLT record with a new event ID can bypass dedupe; normally retain original event identity.

A consumer's idempotency key may be event ID, but some workflows need a natural business key too. If a producer accidentally emits two distinct event IDs for the same “release” action, event-ID dedupe alone will accept both. The consumer can additionally enforce a unique business operation/reference constraint. This is defense in depth: dedupe handles transport repeats; domain uniqueness handles duplicate intent.

## Poison events and replay governance

Classify failures as transient (DB unavailable, network timeout), throttled (dependency overload), or permanent (invalid schema/domain contradiction). Retry transient errors with bounded exponential backoff and jitter. Too-short retry floods an unhealthy DB; too-long retry delays recovery. Permanent records should eventually be isolated, alerted and assigned to an owner. A replay tool should support dry-run/inspection, authorization, rate limiting, original event identity, and an audit log. Replaying a money-affecting event is not equivalent to “click retry” on a notification.

A DLT does not guarantee successful business processing; it only records a failure according to configured policy. Monitor DLT production and consumer lag. Keep the raw record where lawful, redact secrets, and document who may replay and how duplicate effects are prevented. If a malformed event cannot be deserialized, configure error handling at the deserialization layer; a listener-level handler may never receive a normal object.

## Multi-publisher and multi-consumer failure exercises

For the two-publisher outbox test, create several pending rows, start two publisher workers behind a barrier, and assert each row is claimed without simultaneous active ownership. Kill one after claim and ensure lease recovery. Kill it after broker acknowledgement but before PUBLISHED update and assert duplicate message occurs while consumer database effect remains one. This intentionally tests the expected at-least-once window.

For the consumer crash test, put a deterministic pause between DB commit and offset acknowledgment using a test hook. Terminate the consumer process while paused, restart it, and observe the same partition/offset delivered again. Assert the processed-event unique key and business effect survive. Do not rely on logs alone: query durable records. A one-process test that manually calls the consumer method twice tests idempotent method behavior, but does not test Kafka offset/rebalance behavior.

## Monitoring and debugging sequence

Start with the business symptom and trace identifiers. For missing event, inspect the committed escrow/outbox row first, then relay claim status, send result, broker topic/partition/offset, and consumer group position. For duplicate effect, compare event IDs and offsets, then processed-event rows and transaction boundaries. For lag, distinguish no consumer assignment, slow handler, retry loop, insufficient partitions, hot key, DB bottleneck, and rebalance churn. Check broker ISR and disk/retention before blaming producer code. Capture timestamps with clock-skew awareness; offsets are more reliable ordering coordinates than wall-clock timestamps within a partition.

Avoid high-cardinality metrics by event ID or escrow ID. Put those in structured logs/traces with careful privacy controls. Useful metrics include producer failures/retries, outbox oldest age, rows pending, consumer processing time, lag per partition, rebalance rate, retry count, DLT count, DB dedupe conflicts, and handler failure class. A dashboard showing only total topic messages is not operationally sufficient.

## Replication and availability reasoning

A topic's replication factor is the number of broker copies for each partition. A leader accepts writes and followers replicate. `acks=all` waits for all replicas currently considered in-sync, not necessarily every configured replica if some have fallen out of the ISR. `min.insync.replicas` establishes the minimum healthy replica count for an `acks=all` write; if the cluster drops below it, the producer should receive an error rather than silently accept a weaker durability level. This can reduce write availability during broker failure while preserving the configured durability expectation. A single-node development broker cannot validate this behavior.

Replication is not backup. Accidental deletion or a producer publishing semantically wrong data can replicate everywhere. Retention expiry can remove records by policy. Backups, replication, retention and consumer replay each solve different failure modes. Kafka disk utilization and retention settings need capacity planning; a broker that runs out of disk can stop accepting writes and then cause outbox backlog growth in PostgreSQL.

## Producer retries, delivery timeouts and duplicates

A producer can retry transient broker failures. If the first send succeeded but its acknowledgement was lost, a retry may otherwise append a duplicate. Idempotent producer protocol uses producer identity and sequence numbers to deduplicate eligible retry attempts at the broker. It does not deduplicate a new application-level send on restart with a fresh logical operation, nor two separate producer calls intentionally made for one business event. Stable event IDs and consumer idempotency still matter.

`acks` controls acknowledgment strength; retry count and delivery timeout bound how long a send can remain unresolved. When the timeout expires, the application must treat outcome as potentially uncertain in some failure scenarios and retry through a stable event identity. Do not block a database transaction while waiting for Kafka. The outbox decouples business commit from send latency and retains intent until confirmation. Monitor send latency and retry rates before those timeouts become widespread request-thread pressure.

## Why consumer exactly-once claims need a scope

Kafka transactions can atomically write output records and commit consumed offsets within Kafka for certain consume-transform-produce pipelines. That is useful, but it does not automatically include PostgreSQL writes, SMTP, payment gateways, or arbitrary REST calls. A RevertPay consumer that updates a relational audit table and commits a Kafka offset spans two systems; the common practical design is at-least-once delivery plus database idempotency. If using Kafka transactions, state explicitly which records/offsets are covered and how the external database effect is coordinated.

“Exactly once” can also mean one visible logical outcome rather than one physical execution. A consumer may execute code several times but dedupe to one database effect. Interview answers should distinguish processing attempts, Kafka log records, and business side effects. A phrase like “Kafka guarantees exactly once” without scope is a warning sign.

## Event key and aggregate semantics

Using `escrowId` as a key is appropriate when aggregate-level ordering matters. It is not automatically appropriate for every event. A global account balance might be affected by many escrows, so events for different escrow keys can concurrently update one seller account. The consumer's database transaction must still lock/update the account safely or rely on a version/atomic update/constraint. Partition order per escrow does not serialize cross-escrow account changes. This is a common failure when teams mistake Kafka ordering for database concurrency control.

An escrow aggregate may emit `EscrowShipped`, `EscrowReleased`, and `EscrowRefunded`. Consumers can validate expected version/sequence to detect gaps or out-of-order delivery. Include an aggregate version that increments transactionally with state and outbox event. If a consumer sees version 8 before version 7, it can hold/retry or reconcile; blindly applying it may produce a state regression. The correct policy depends on whether every intermediate event is required or only latest state matters.

## Outbox cleanup and schema index design

Polling the whole outbox table repeatedly is not scalable. Model a query that selects only unpublished/eligible rows ordered by creation time and backed by an index compatible with that predicate. A partial index can be useful in PostgreSQL, but the exact DDL and query plan must be verified against actual schema and database version; this repository has no outbox schema to inspect. Use `EXPLAIN (ANALYZE, BUFFERS)` on a representative disposable dataset and monitor query time. Avoid large delete transactions; archive or delete in bounded chunks after required retention.

One approach is to mark publication with timestamp and periodically archive old published rows. Another is partitioning by time, but operational complexity is justified only at scale. Failed rows need a terminal state or retry schedule; otherwise one old poison row can starve a naive ordered batch. The poller should select eligible rows while allowing later work to proceed according to ordering requirements. If per-aggregate ordering is mandatory, skipping a failed event may violate semantics, so quarantine and operator decision are required.

## Failure-injection matrix

| Injection point | Expected observation | Required safety property |
|---|---|---|
| Before DB commit | No release/outbox event durable | Transaction rollback leaves no partial ledger |
| After DB commit, before relay | Release and pending outbox row exist | Event intent survives process restart |
| Broker unavailable | Pending row/retry state remains | No financial rollback caused by broker outage |
| Broker ack, relay crash before published mark | Duplicate may appear on retry | Consumer effect occurs once per stable event ID |
| Consumer before DB commit | Offset not advanced; record redelivered | Transaction leaves no partial consumer effect |
| Consumer DB commit, offset commit fails | Redelivery occurs | Dedup record prevents duplicate DB effect |
| Malformed payload | Bounded retry then quarantine/DLT | Partition progress policy is explicit and observable |

A useful experiment report records the injection mechanism, event ID/partition/offset, database snapshot before/after, consumer group offset, and recovery action. It should say whether the failure was induced by process kill, network block, broker stop, or thrown exception; these have different timing semantics.

## Interview follow-up traps

If asked “How do you guarantee exactly-once payout from Kafka?”, answer by defining the boundary and rejecting an unqualified guarantee. If Kafka only triggers a notification, idempotent notification requests may be enough. If it triggers money movement, the consumer needs a transaction, unique business operation, ledger invariants and likely another outbox for external effects. If asked “Can I increase consumers to fix lag?”, check partition count, hot keys, database throughput, and whether handlers are actually stuck. If asked “Can I delete the poison record?”, discuss data loss, audit trace, DLT/replay and business recovery first.

## Suggested implementation review checklist

Before merging a Kafka-based change, confirm: event schema and compatibility policy are documented; event ID is stable through relay retries; key semantics are intentional; outbox write shares the business transaction; relay claim/recovery prevents starvation; producer acknowledgment and retry behavior are configured; consumer effect and dedupe share one DB transaction; offsets are committed after the required side effect; poison handling has a bounded policy; DLT has an owner and replay plan; metrics/alerts cover pending age, lag and failures; and tests inject the significant crash windows. A happy-path publish/consume test alone is not sufficient evidence.

## Choosing whether Kafka is justified

A modular monolith can often perform a small follow-up action through a database-backed job without operating a distributed log. Kafka is valuable when multiple independent consumers need durable replayable events, throughput/partitioning matter, teams need loose temporal coupling, or stream processing is part of the product. It adds brokers, schema evolution, consumer operations, lag monitoring, retention policy, retries, DLT governance, and another security surface. For an early RevertPay deployment, first identify a concrete need: for example, reliable asynchronous notifications that must not delay release. Then compare a simple outbox worker with Kafka. The outbox is useful even if the first relay is not Kafka; the durable event intent solves a separate consistency problem.

Do not publish an event merely because an architecture diagram contains Kafka. A direct method call inside one transaction is simpler when the work is small, required synchronously, and shares the same process/database. Use asynchronous messaging when the failure isolation and independent consumption benefits outweigh operational cost. Design events around business facts, but avoid turning every entity update into a message; event volume and schema ownership have ongoing costs.

## Chapter wrap-up: explain the exact guarantee

A defensible design statement should identify the event creation transaction, publisher retry behavior, Kafka acknowledgment level, partition key, consumer offset boundary, dedupe key, database transaction, and external side effects. Example: “The database transaction atomically stores the release and event intent. The relay publishes with stable event ID and retries; it can publish duplicates. Kafka orders events per escrow partition. The consumer commits its database effect and processed-event record together, then acknowledges the offset, so offset failures can cause redelivery without repeating that DB effect. Email is separately idempotent/outboxed.” That is longer than “Kafka is exactly-once,” and much more useful.

## Final Kafka principle

Every delivery claim should name its boundary. Kafka can durably replicate a log record according to broker configuration; a consumer can reprocess it; a database can commit an effect; an external provider can send a notification. Those are separate events. Stable identity, explicit offsets, transactional database effects, retries and operational ownership connect them into a reliable workflow. No single broker setting erases all failure windows.

A strong practical submission includes both a happy path and at least one injected failure at each boundary, with stable IDs and durable-state assertions. If the exercise only shows a console consumer printing a message, it has learned Kafka transport but not reliable business processing.

## Choosing event payloads for financial audit

A notification event can often contain an escrow ID and a minimal display-safe summary; an accounting consumer may need amount, currency, actor, and committed aggregate version. Do not let every consumer independently query mutable escrow state and assume it represents the exact state at event time. Conversely, duplicate sensitive monetary data in a stream increases retention and access-control obligations. Define consumers, fields, retention, encryption and access scopes before producing an event. Treat schema review as a security review as well as a compatibility review.

A topic ACL should grant producer write access only to required topics and consumers read access only to required topics. TLS protects transport; it does not validate business correctness. Credentials should be rotated and not embedded in images or logs. Local broker configuration is often permissive; do not copy that security posture into a shared environment.

## Ordering versus parallel database effects

Suppose two different escrows release to the same seller. Their `escrowId` keys can land in different Kafka partitions and consumers can process concurrently. Even if each event is ordered for its own escrow, both may credit the same account. The account-level invariant therefore belongs in a database transaction with suitable locking/atomic update and ledger uniqueness, not in partition ordering. This is a useful design review test: identify the aggregate that owns each invariant, then make the message key and database concurrency control reflect the actual scope.
