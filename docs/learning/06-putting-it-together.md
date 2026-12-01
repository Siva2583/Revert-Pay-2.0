# 06 — Putting it together: incidents, practice plan, and honest interview stories

The goal is not to memorize five product names. It is to reason from a customer-visible symptom to a durable invariant, gather evidence, isolate the failure boundary, mitigate safely, and prevent recurrence.

## Six incident drills

### 1. Escrow appears released twice
**Symptoms/impact:** seller balance is too high or two credits exist; buyer reports duplicate payout. **Evidence:** query escrow state, ledger rows grouped by reference/type, request/idempotency records, application logs with operation IDs, DB deadlock/lock-wait logs. Start with read-only queries and verify data before repair. Inspect `EscrowService` release path and `EscrowRepository.findByIdForUpdate`; compare each writer path, including scheduler. Determine whether the duplicate is two ledger writes, display duplication, or duplicated account balance calculation. Current test evidence includes `EscrowConcurrentReleaseTest` expecting one success and two ledger entries, and `EscrowAutoReleaseConcurrencyTest` racing buyer confirmation with scheduler release. A single-process test does not establish distributed behavior. **Root-cause candidates:** missing lock on one path, state check before lock, idempotency uniqueness absent, ledger operation not in same transaction, or query counting wrong records. **Fix:** correct transactional boundary, lock/recheck state, enforce unique business operation key, reconcile affected ledger with auditable compensating entries—never silently delete accounting rows. Add multi-process PostgreSQL test and alert on invariant violations. **Interview lesson:** distinguish detection from prevention and explain what evidence actually exists.

### 2. Kafka consumer appears stuck (future architecture)
**Symptoms:** outbox publishing continues, consumer lag rises, downstream audit/notifications stale. **Evidence:** group description/assignment, committed offsets, lag by partition, consumer logs, rebalance frequency, processing latency, retry/DLT counts, DB pool and locks. First decide if no members, hot partition, repeated poison record, DB outage, or slow handler. Do not restart without preserving failing record identity. A poison record can block its partition depending on offset/error policy. **Fix:** bounded retry, route poison record to DLT with metadata, repair schema/handler, controlled replay; rebalance instability requires poll/processing design. Prevent with lag/oldest-event alarms and idempotent handlers. **Interview lesson:** lag is a symptom, not root cause; this repo currently has no Kafka consumer.

### 3. Backend OOMKilled
**Symptoms:** pod/container restarts, requests fail, `OOMKilled`, perhaps heap dump absent because kernel killed process. Inspect Kubernetes events, restart count, `kubectl describe pod`, `kubectl logs --previous`, container memory metrics, JVM heap/native configuration, thread count, request sizes, DB pool and recent deploy. Distinguish Java heap OOM from cgroup kill. Reproduce with profiling/load test in safe environment. Mitigate traffic/resource pressure, identify leak or unbounded buffering, size heap below limit with native headroom, set realistic requests/limits. Prevention: memory dashboards, load test, bounded queues, heap/native metrics. Never increase limits blindly if node capacity is exhausted. This repository currently has no Docker/Kubernetes resource configuration.

### 4. Redis unavailable (future architecture)
**Symptoms:** lock/rate/cache paths time out; releases slow or 5xx. Determine which feature depends on Redis, Redis health/latency, connection pool, DNS/network, memory/eviction, and whether DB fallback is safe. If Redis only reduces contention, a controlled fallback to PostgreSQL locking may preserve correctness while adding load; if capacity cannot support fallback, reject transiently. Never skip DB protection. Login rate limits may require fail-closed while public display cache can fail open to DB. Add circuit-breaking/bounded timeouts and mode-specific alerts, not unbounded retry. Current repo has no Redis client or outage behavior to diagnose.

### 5. Outbox table grows indefinitely (future architecture)
**Symptoms:** DB storage growth, old pending events, publisher lag. Query counts/age by status and type; inspect publisher errors, Kafka reachability, claim leases, lock contention, malformed payloads, DB transaction age, and cleanup policy. Determine whether rows are pending, repeatedly failing, or published but never archived. Do not delete rows to make metrics green. Fix publisher, poison event handling, claim recovery, or broker config; retain published records according to audit/replay policy and archive in batches. Alert on age, not just row count. Current repository contains no outbox implementation.

### 6. Duplicate audit records
**Symptoms:** same release appears twice in audit/notifications. Compare event IDs, aggregate IDs, Kafka offsets, producer logs, outbox publication timestamps, processed-event uniqueness, and whether the duplicate is genuinely repeated or two distinct events with identical text. If same event ID processed twice, dedupe transaction/unique constraint likely broken or not atomic. If IDs differ, producer/transaction path may create duplicate intent. Fix stable event identity and transactionally coordinate dedupe with effects; external notifications need idempotency key or another outbox. Retain raw event and replay trail. Current repo has `EscrowStatusLog`/service for transition logging, but no Kafka processed-event audit pipeline; do not conflate them.

## Two-week hands-on schedule

Plan roughly 1.5–3 focused hours a day, with experiments and coding rather than passive reading. Repository build prerequisites include Java 25 per POM, Maven wrapper, configured test database environment, and Docker for container labs.

### Day 1 — Testing foundations
Read `01-testing.md` sections “What to test” and “JUnit + Mockito.” Run `./mvnw -f backend/pom.xml test` (PowerShell: `./mvnw.cmd -f backend/pom.xml test`).. Observe configuration failure if DB env is missing; do not point at production. Break: deliberately assert the wrong transition result in a temporary test and see it fail. Implement a proposed `EscrowTransitionServiceTest`. Self-check: unit/integration distinction; why mock log collaborator; what `assertThrows` proves; why no ownership test here; what a mock cannot emulate. Done: test passes in an isolated configured environment and assertions state behavior.

### Day 2 — Mockito and negative cases
Read Mockito patterns and interview section. Add tests for valid transition, invalid transition, and no log on rejection; use `ArgumentCaptor` only if argument contract needs inspection. Break: remove the status mutation and observe assertion failure. Self-check: stub/mock/spy; `verify`; void exception; over-mocking; exception contract. Done: no Spring context and deterministic tests.

### Day 3 — Spring slices
Read test slice and transaction behavior. Map existing `@SpringBootTest` usage. Add a small web or repository slice only after selecting an actual target. Break: remove a required test property and inspect context failure. Self-check: what each slice loads; rollback default; why full context costs; test profile role; why a test-managed transaction can mask commit. Done: identify the lightest useful test type for three behaviors.

### Day 4 — PostgreSQL integration / Testcontainers design
Read Testcontainers section and inspect `pom.xml`. Current repo has no Testcontainers setup. Prototype compatible dependencies on a working branch only after checking Boot 4.1.1 dependency management. Start disposable PostgreSQL and run repository tests. Break: violate a unique/constraint or induce lock conflict in a controlled test. Self-check: H2 differences; container lifecycle; committed fixture visibility; SQL dialect; Docker requirement. Done: repeatable DB test without production credentials.

### Day 5 — 50-request test analysis
Read concurrency section and source test. Run existing concurrency test where DB configured. Break: temporarily bypass lock in local-only copy and compare repeated runs; restore immediately. Self-check: latch semantics; future exception behavior; why worker transactions are independent; expected ledger rows; what single process cannot prove. Done: write a test report with evidence and caveats.

### Day 6 — Rollback, ownership, idempotency
Read corresponding testing section. Add a negative ownership test after mapping actual current `EscrowService` behavior; add same-key payload tests only if actual implementation supports it, otherwise document and design missing behavior. Break: force exception within transaction and verify from fresh transaction. Self-check: hash canonicalization; unique key; buyer/seller policy; transaction proxy; why a broad catch is dangerous. Done: tests cover one allowed and two rejected cases.

### Day 7 — Docker basics
Read `02-docker.md` through multi-stage. Create proposed Dockerfile and `.dockerignore`; build only after verifying JDK image supports Java 25. Break: add a harmless source change and observe dependency layer cache. Self-check: image/container; context; layer; runtime stage; non-root. Done: reproducible image build with no secret baked in.

### Day 8 — Compose and failure handling
Read Compose and experiments. Add disposable Compose PostgreSQL; configure backend only with local credentials. Break: stop DB and inspect backend failure, then restore. Self-check: service DNS; volume; health/readiness; `depends_on`; restart policy. Done: teammate can start local DB from documented commands.

### Day 9 — Redis mechanics
Read `03-redis.md` fundamentals and lock timeline. Start disposable Redis. Break: two `SET NX PX` attempts and observe winner. Self-check: atomic command; TTL; network latency; persistence; why not financial truth. Done: explain the lease lifecycle without claiming app integration.

### Day 10 — Lock safety and rate policy
Read lock-vs-DB, TTL, rate limiting. Run stale-owner plain-DEL demonstration on a disposable key; then compare-delete Lua. Self-check: token ownership; fencing; TTL expiry; fail-open/closed; Redis vs PostgreSQL. Done: write a feature-specific outage decision table.

### Day 11 — Kafka concepts and dual writes
Read Kafka fundamentals and dual-write sections. Start a local broker only after selecting/versioning a documented image; create a lab topic. Break: publish keys and inspect partitions. Self-check: offset; group; partition ordering; DB-first failure; producer idempotence. Done: explain why direct send is not atomic.

### Day 12 — Outbox and consumer safety
Read outbox/delivery sections. Design schema/transaction and consumer dedupe before implementing; current source lacks them. Break: model crash after broker ack before status update; test duplicate event. Self-check: `SKIP LOCKED`; at-least-once; atomic dedupe; poison records; DLT. Done: reviewed sequence diagram and test cases.

### Day 13 — Kubernetes local control loop
Read Kubernetes architecture/objects/probes. Use Kind or Minikube after building a working image. Break: delete pod and observe replacement; inspect events. Self-check: Deployment/ReplicaSet; readiness/liveness/startup; Service; context safety; DB statefulness. Done: local backend pod becomes ready with truthful probes (requires implementing health support).

### Day 14 — Production integration and rehearsal
Read `06-putting-it-together.md` and revisit diagrams. Run one chosen incident drill in a disposable environment; prepare a short explanation of actual code versus proposals. Self-check: six incident causes; migration compatibility; connection pool scaling; idempotent consumer; evidence versus assumption. Done: present a design review naming guarantees, failure windows, observability and unimplemented parts.

## Interview explanations (about 60 seconds each)

### A. Transactional outbox
“If I commit an escrow release to PostgreSQL and then publish directly to Kafka, I have a dual-write gap: a crash after commit can lose the event, while publishing first can announce a transaction that later rolls back. I would insert an outbox row in the same transaction as the escrow state and ledger writes. A separate relay publishes pending rows and marks them done. The relay can crash after Kafka acknowledges but before marking the row, so publication is at least once; consumers use a stable event ID and a unique processed-event record in the same transaction as their DB effect. In this repository I can point to transactional escrow/ledger work, but outbox and Kafka are not implemented, so I would describe this as a design, not shipped functionality.”

### B. Redis + PostgreSQL lock layering
“Redis can reduce duplicate work across backend replicas with a lease acquired atomically using a unique token and TTL. Release must compare the token before deleting, because an old owner can wake after expiry and otherwise delete a new owner's lock. But Redis leases can expire while work continues, so I still use PostgreSQL transactions, row locking and constraints as the financial guard. The current RevertPay source has a pessimistic-lock repository query and a transactional auto-release path; I found no Redis integration. I would not claim Redis is currently protecting the service.”

### C. 50-concurrent-request test
“The existing concurrency test creates 50 worker tasks, waits until they are ready on a latch, then releases a start latch so they contend on the same escrow. It awaits futures and checks one successful release, final RELEASED status, and exactly one debit/credit pair. That checks a durable invariant rather than just HTTP responses. It runs in one application process against its configured database, so it is not proof of distributed lock behavior across replicas. I would improve exception reporting and run it repeatedly against PostgreSQL/Testcontainers, then use two app processes for a multi-instance experiment.”

### Follow-up questions

1. **How do you know the test is not only passing because threads serialize?** The latch synchronizes readiness but not SQL instruction simultaneity. Check the DB lock path, repeat runs, inspect lock waits, and test two processes. Repository evidence: concurrent test and `findByIdForUpdate`; no proof of every schedule.
2. **What if Kafka is unavailable after release?** In an outbox design, DB commit and event intent persist; relay retries. This repository has no outbox/Kafka evidence, so current downstream event behavior must not be claimed.
3. **Why not trust Redis lock alone?** Lease expiration/stale holder and Redis outage; DB transaction/constraints enforce durable money invariants. Evidence: actual JPA pessimistic lock; no Redis client found.
4. **How do you avoid double credit?** Serialize/recheck state, ensure ledger writes are transactional, add durable uniqueness/idempotency constraints, and test final rows/balances. Evidence: transactional escrow code and concurrency assertions; inspect exact schema constraints before claiming a unique invariant exists.
5. **What production gap would you address first?** Repeatable PostgreSQL test environment and failure-safe release/idempotency assertions, then migrations/observability/deployment. Evidence: concurrency tests exist, but no Testcontainers, Docker, Redis, Kafka or Kubernetes assets were found.

**Potential interviewer pressure points:** POM declares Java 25 and Boot 4.1.1—be prepared to discuss tested runtime compatibility, not assume a local JDK. Current `ddl-auto=update` is not a migration strategy. A test's broad exception catch may conceal infrastructure failures. There is no evidence of multi-instance test, Redis, Kafka, outbox, or production deployment. Honest precision beats inflated project claims.

## Glossary

- **Acknowledgment:** Signal that a record was processed to a chosen boundary.
- **Atomicity:** All writes in a transaction commit together or none do.
- **At-least-once:** Retry delivery that may repeat a message.
- **Branch coverage:** Fraction of conditional outcomes executed by tests.
- **Cache stampede:** Many callers reload the same expired item at once.
- **Consumer group:** Kafka workers sharing partitions of one topic subscription.
- **Container:** Isolated process started from an image.
- **Dead-letter topic:** Separate stream for records that could not be processed normally.
- **Deployment:** Kubernetes controller maintaining a set of application replicas.
- **Fencing token:** Increasing number used to reject stale lock owners.
- **Idempotency:** Repeating the same operation does not repeat its effect.
- **Image:** Packaged filesystem and metadata used to start containers.
- **Integration test:** Test that exercises multiple real components together.
- **Liveness probe:** Check that can trigger a container restart.
- **Offset:** Position of a record in a Kafka partition.
- **Outbox:** Database table storing event intent beside business changes.
- **Partition:** Ordered subset of a Kafka topic.
- **Pessimistic lock:** Database lock that makes competing writers wait.
- **Readiness probe:** Check controlling whether a pod receives new traffic.
- **Replica:** Another running copy of a service.
- **Test slice:** Spring test context loading a focused part of the application.
- **TTL:** Time after which a key/lease expires.
- **Transactional boundary:** Set of database operations committed or rolled back together.

## Chapter assessment

1. Why is “restart the service” not a root-cause analysis?
2. Which evidence distinguishes OOMKilled from Java heap OOM?
3. Why can duplicate audit rows have either same or different event IDs?
4. Why does an outbox table grow even when Kafka is online?
5. What is the most important caveat in each of the three interview explanations?
6. Code reading: name two actual concurrency test classes in this repository.
7. Code reading: name one implemented DB coordination mechanism.
8. Code reading: name three absent infrastructure components.
9. Practical: write an investigation sequence for duplicate ledger posting without modifying data.
10. Practical: prepare an honest 60-second description separating implemented feature from proposed architecture.

<details><summary>Assessment answers</summary>

1. It may erase evidence and does not explain mechanism or prevent recurrence.
2. Pod/container termination reason and memory metrics versus JVM exception/heap dump/logs.
3. Same ID suggests repeated delivery/dedupe failure; different IDs suggest duplicate event creation or distinct actions.
4. Publisher errors, poison rows, stuck claims, failed status updates, or cleanup policy can retain rows.
5. Explicitly state outbox/Redis are proposed, DB lock is actual, and single-process test is not distributed proof.
6. `EscrowConcurrentReleaseTest` and `EscrowAutoReleaseConcurrencyTest`.
7. PostgreSQL pessimistic row lock via `findByIdForUpdate`.
8. Redis, Kafka/outbox, Docker/Kubernetes (among others).
9. Read-only query state and ledger by reference, correlate operation logs, inspect transaction/lock path, preserve evidence, then propose compensating entries only with audit approval.
10. Cite exact classes/tests and clearly label absent systems as future design.

</details>

## Daily self-assessment question bank

Use these after the day's lab, not as a substitute for doing it. Answers should be spoken aloud and tied to evidence, including the limits of that evidence.

| Day | Five questions |
|---|---|
| 1 | What behavior is a unit test isolating? Why is the escrow entity real in this test? What does the mocked transition logger hide? How is `assertThrows` used? What is the smallest meaningful assertion for a legal transition? |
| 2 | What is the difference between a stub and a mock? When is `ArgumentCaptor` clearer than inline verification? Why can spies be risky? Which invalid transition is explicitly rejected? How would you prove rejection produced no audit call? |
| 3 | What beans does a JPA slice intentionally omit? Why does a full context take longer? Does a rollback-after-test prove production rollback? When does `@WebMvcTest` need extra security configuration? How would you test an unauthenticated release request? |
| 4 | Which PostgreSQL behavior is H2 least able to represent faithfully for this case? What determines container lifetime? Why do worker threads need committed fixtures? What does a PostgreSQL container not prove about production? How would you capture SQLSTATE on failure? |
| 5 | What does each latch coordinate? What does a future expose that a shared counter does not? How many successes should occur? What exact ledger invariant is checked? Why is one JVM not a distributed-lock test? |
| 6 | What makes two idempotency requests semantically identical? Why hash canonical request fields? Which actor is allowed to release? How do you observe rollback after commit boundary? What does a broad runtime catch conceal? |
| 7 | What is image versus container? Why copy the POM before source? Which files belong in `.dockerignore`? Why is the build context a security boundary? Why must Java 25 compatibility be verified in the builder image? |
| 8 | What address does `localhost` mean inside a container? What does a Compose volume preserve? How does health differ from process state? What happens when PostgreSQL is stopped during a request? Why is `down -v` destructive? |
| 9 | Why is a Redis command fast but not free? What does `NX` do? Why does `PX` matter? What does a TTL fail to guarantee? Which database invariant still protects release? |
| 10 | Why must release compare owner tokens? What is the stale-owner race? What is fencing? Which limiter might fail closed and why? What does Redis outage fallback do to DB connection capacity? |
| 11 | What is a partition offset? Why key by escrow ID? What ordering is not guaranteed? What breaks in DB-first dual write? Why does producer idempotence not protect a consumer side effect? |
| 12 | What does outbox commit atomically with escrow state? What does `SKIP LOCKED` allow two relays to do? How can duplicate publish happen? Why is dedupe in the effect transaction? Who owns DLT replay? |
| 13 | Which object recreates a deleted pod? What is readiness behavior? What is liveness behavior? What does a PVC provide and not provide? Why can HPA overload PostgreSQL? |
| 14 | What evidence would you preserve in a duplicate-credit incident? How do you identify a poison-message stall? What distinguishes OOMKilled from Java heap OOM? What does a healthy restart fail to prove? Which claims about this repository are actual versus proposed? |

## Capstone exercise: design a release pathway by invariants

Write the invariant before choosing technology: “For one escrow, the transition from SHIPPED to RELEASED can be committed at most once, and its monetary ledger effects reconcile exactly to the escrow amount.” Then draw the transaction boundary. Identify the row(s) that must be locked and the uniqueness constraints needed. Define authorization inputs and idempotency behavior. Decide whether a Redis lease adds enough value to justify its outage mode and operational cost. If events are required, write the outbox record in the same DB transaction and describe what the consumer dedupes. Finally, specify measurable evidence: release success count, ledger reconciliation query, DB lock wait, outbox age, consumer lag, pod readiness and OOM restart count.

For each failure point—before DB transaction, after acquiring lock, during DB writes, after DB commit but before HTTP response, after outbox publish but before marking, during consumer DB effect, after consumer commit before offset commit—state what the caller sees, what durable state exists, what retry occurs, and which idempotency boundary absorbs it. If any answer is “we restart it,” identify why that restart is safe and how the operation is resumed.

## Limitations and how to keep learning honestly

This course is based on the repository state inspected during its preparation, not a claim that every test is passing or that the sample infrastructure has been deployed. Infrastructure chapters use proposed manifests/commands because the corresponding integrations are absent. Before implementation, verify current Spring Boot, Spring Kafka, Testcontainers, Redis, base image, Kafka broker and Kubernetes versions against their official version-specific documentation. Run all commands only in disposable local environments first. The course does not replace review of PCI/security obligations, threat modeling, financial reconciliation requirements, operational runbooks, or professional production readiness review.
