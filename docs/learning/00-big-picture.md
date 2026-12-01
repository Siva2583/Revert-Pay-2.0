# 00 — Big picture: one escrow release, many guarantees

> [!IMPORTANT]
> This chapter traces a **proposed production architecture**. It is not a claim that all of these components exist in this checkout. The repository currently has a Spring Boot/JPA application, escrow state transitions, ledger code, scheduled release work, and PostgreSQL pessimistic-lock queries. It contains no Redis, Kafka, outbox, Kubernetes, Dockerfile, or Compose configuration. See the Reality Check below and the topic chapters for evidence.

## The ₹10,000 release

A buyer clicks RELEASE. The browser sends an authenticated request carrying an escrow identifier. The money is not a number in a cache: correctness means the escrow state, account balances, and immutable debit/credit ledger records agree after a committed database transaction. Every other mechanism in this architecture exists to protect, distribute, or observe that core change.

```mermaid
flowchart LR
  U[Buyer browser] --> I[Nginx / Kubernetes Ingress]
  I --> S[Backend Service]
  S --> RL[Rate limit: Redis]
  S --> P1[Spring Boot pod A]
  S --> P2[Spring Boot pod B]
  P1 --> L[Redis lock, optional coordination]
  P2 --> L
  P1 --> DB[(PostgreSQL)]
  P2 --> DB
  DB -->|same transaction| O[Outbox row]
  O --> PUB[Outbox publisher]
  PUB --> K[Kafka topic, partition keyed by escrowId]
  K --> C[Consumer group]
  C --> DB2[(ProcessedEvent + audit/business effects)]
  P1 -. readiness/liveness .-> K8[Kubernetes controllers]
  P2 -. readiness/liveness .-> K8
```

## Chronological trace, including the uncomfortable questions

1. **Ingress receives the request.** DNS/TLS termination and Nginx or an Ingress controller route traffic to a backend Service. A Service selects ready pods; it is not the application and does not make a request exactly-once. It can retry or a client can retry after a timeout even though the first attempt committed. The request therefore needs a durable idempotency policy. A load balancer cannot prevent duplicate business operations.

2. **A rate limiter checks abuse.** A Redis counter might bound release attempts per user or IP and return HTTP 429 with `Retry-After`. Rate limiting is capacity/abuse control, not payment correctness. Redis outage policy is feature-specific: a security-sensitive login limit may fail closed; a release operation should never become financially incorrect merely because rate limiting failed. The database remains the authority.

3. **The request reaches one of several Spring Boot pods.** Authentication identifies the principal; authorization checks that this buyer owns this escrow and may release it in its current state. Never trust a user ID supplied only in the body. A second pod can receive a near-simultaneous retry. Stateless pods make horizontal scaling possible, but also remove the assumption that an in-process `synchronized` block coordinates the fleet.

4. **Optional Redis coordination is attempted.** A lock key such as `escrow:release:42` is acquired atomically with a random owner token and a bounded TTL (`SET key token NX PX ...`). A different pod fails fast or retries. The token prevents one owner from deleting another owner's lock. **What if pod A crashes after acquiring it?** The TTL eventually releases the coordination key; the database transaction rolls back when its connection dies, though exact timing depends on the database detecting disconnect. A lock is not a durable record of success.

   **What if Redis expires the lock while A is still running?** Pod B may acquire it. A lease does not stop A's CPU. The database row lock and database constraints still protect the financial invariant; a fencing token can help downstream systems reject stale owners. Choosing a TTL requires operation-time bounds and renewal design, not optimism.

5. **The service opens a PostgreSQL transaction and locks the escrow row.** The checkout's `EscrowRepository.findByIdForUpdate` uses Spring Data `@Lock(PESSIMISTIC_WRITE)` on a JPQL query; `EscrowService.autoReleaseEscrow` calls it inside `@Transactional`. A competing transaction waits (subject to DB timeout) and then re-reads/observes the committed state. The service validates state and deadline after taking the lock. PostgreSQL is the final arbiter for this row-level serialization.

6. **The transaction changes state and posts the ledger.** For a release, the service must atomically mark the escrow released, debit the holding account, credit seller account, and insert the paired ledger entries. If any write fails, rollback should leave none of those writes committed. Database uniqueness/check constraints are valuable extra defenses: application checks alone can be bypassed by races or a second code path.

7. **The same transaction inserts an outbox event.** `EscrowReleased` is written into an outbox table in the transaction with the ledger changes. **What if PostgreSQL commits but Kafka is unavailable?** The event remains pending in PostgreSQL; a publisher retries later. This closes the database/Kafka dual-write gap, not all delivery duplication.

8. **A publisher claims pending rows and sends to Kafka.** Multiple publishers can claim disjoint rows using `FOR UPDATE SKIP LOCKED` inside a short database transaction, then publish. For each message the key `escrowId` maps events for one escrow to the same partition, preserving their order within that partition. Kafka's partition order is not a global order across the topic.

9. **A consumer processes the event.** Consumer group members own partitions. The consumer records event identity in a `ProcessedEvent` table and performs its audit/notification-side database work in one transaction. On a duplicate event, a unique event ID constraint means the effect is not repeated. **What if it crashes after processing but before acknowledging/committing the offset?** Kafka redelivers; deduplication makes retry safe. The dedup record and database effect must commit together. External email cannot be made atomic by this database transaction; use another outbox or an idempotent provider/API.

10. **Kubernetes supervises pods.** A Deployment keeps a desired replica count, Services route to ready pods, probes influence traffic and restarts, and resource limits bound resource use. **What if Kubernetes kills the pod during the operation?** The client may see a connection failure even if the database commit already happened; clients retry with the same idempotency key. A graceful shutdown helps drain work but cannot replace transaction safety. **What if two pods receive the same request?** Idempotency uniqueness and PostgreSQL row locking/constraints decide correctness; Redis can reduce contention but is not the source of truth.

## Component boundaries

| Component | Responsibility | Failure prevented | Failure it cannot prevent |
|---|---|---|---|
| Ingress / Nginx | TLS and routing | Direct exposure, basic routing errors | Duplicate requests or business bugs |
| Backend Service | Stable discovery/load balance | Hard-coded pod addresses | Correct state transition |
| Rate limiter | Bound abusive request rate | Unbounded request pressure | Double posting |
| Redis lock | Coordinate cooperating workers | Some duplicate concurrent work | Stale owner, DB corruption by itself |
| Spring service | Domain rules and authorization | Invalid application paths | Other writers bypassing it |
| PostgreSQL transaction | Atomic database writes | Partial ledger/state commit | Atomic Kafka publication |
| Pessimistic row lock | Serialize competing row updates | Simultaneous transition on locked row | Unlocked tables / external effects |
| Constraints | Enforce durable invariants | Duplicate unique business key | Incorrect rule encoded as constraint |
| Outbox | Persist event intent with business commit | Lost event in DB/Kafka dual write | Duplicate publication |
| Kafka | Durable partitioned event transport | Synchronous coupling and transient outage | Consumer side effects exactly once |
| Consumer dedup | Make retries safe | Repeated DB effects for same event ID | Duplicate with a different ID |
| Kubernetes | Reschedule and scale processes | Some process/node failures | Data correctness or DB HA |

## Four correctness/reliability layers

- **Application correctness:** valid transitions, authorization, amount arithmetic, and retry semantics.
- **Database correctness:** atomic transactions, isolation, row locks, constraints, and durable ledger truth.
- **Distributed correctness:** idempotency, message ordering scope, duplicate handling, coordination and recovery across processes.
- **Infrastructure reliability:** routing, health, restarts, capacity, storage, backups, and observability. Reliability improves availability; it does not repair invalid business logic.

## Repository Reality Check

Verified in source: `backend/src/main/java/com/revertpay/escrow/EscrowTransitionService.java` defines permitted state transitions and logs transitions through `EscrowStatusLogService`; `EscrowRepository.java` declares `findByIdForUpdate` with `PESSIMISTIC_WRITE`; `EscrowService.java` uses it in `autoReleaseEscrow` under `@Transactional`; ledger/account services are present. `backend/src/test/java/com/revertpay/ledger/EscrowConcurrentReleaseTest.java` and `backend/src/test/java/com/revertpay/escrow/EscrowAutoReleaseConcurrencyTest.java` are real concurrency-oriented Spring tests. Redis, Kafka, transactional outbox, Docker and Kubernetes assets are absent from the inspected tree. The complete architecture above is a learning design, not implemented functionality.

## Chapter assessment

1. Why is a Redis lock not the financial source of truth?
2. What exact transaction boundary should include release state and ledger writes?
3. Why can a client retry after a successful commit?
4. What ordering does Kafka provide for a keyed escrow event?
5. Which layer detects a duplicate consumer delivery?
6. Code reading: where is the repository's pessimistic-lock query declared?
7. Code reading: which service method calls it transactionally?
8. Code reading: where is the transition allow-list implemented?
9. Practical: draw the failure path when DB commit succeeds and Kafka is unavailable.
10. Practical: identify two independent protections against duplicate ledger posting.

<details><summary>Assessment answers</summary>

1. Redis is an expiring coordination service and may fail or lose a lease; durable monetary invariants belong in PostgreSQL transactions and constraints.
2. The escrow status, account updates, ledger rows, and (when added) outbox intent must commit or roll back together.
3. The response can be lost after commit, or a proxy/client timeout may hide the result.
4. Ordering within one partition; no total ordering across partitions.
5. A durable processed-event identity, ideally unique and committed atomically with the consumer effect.
6. `backend/src/main/java/com/revertpay/escrow/EscrowRepository.java`.
7. `EscrowService.autoReleaseEscrow`.
8. `EscrowTransitionService.isValid`.
9. Outbox row remains pending and a publisher retries after Kafka recovers; no direct publish-only path.
10. Row lock/state recheck plus idempotency/unique constraint; exact applicable constraints must be verified in entity/schema before asserting they exist.

</details>
