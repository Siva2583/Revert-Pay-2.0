# RevertPay Backend Engineering Course

This hands-on course uses this repository as its case study and deliberately separates **verified implementation** from proposed architecture. It prioritizes testing and transactional correctness before adding infrastructure. It is designed for a final-year CS student already comfortable with Java, Spring/JPA, REST, JWT, transactions, locking, idempotency concepts, and ledger/escrow business rules.

## Recommended learning order

1. [Big picture](00-big-picture.md) — trace one ₹10,000 release and locate failure boundaries.
2. [Testing](01-testing.md) — unit, integration, PostgreSQL, concurrency and idempotency testing.
3. [Docker](02-docker.md) — package the backend and establish a repeatable local DB lab.
4. [Redis](03-redis.md) — distributed coordination, rate limits, cache safety.
5. [Kafka](04-kafka.md) — event streams, outbox, delivery and deduplication.
6. [Kubernetes](05-kubernetes.md) — probes, rollout, scheduling, resources and scaling.
7. [Putting it together](06-putting-it-together.md) — incident drills, two-week schedule and interview practice.

Every chapter is independently readable; the order is recommended because tests give you a safety net before changing infrastructure.

## Prerequisites

- Java/Spring Boot and JPA fundamentals; PostgreSQL and transaction basics.
- Windows PowerShell (commands favor it); Docker Desktop for container experiments.
- Java version compatible with the project: `backend/pom.xml` declares Java 25 and Spring Boot 4.1.1. Confirm your installed JDK and Maven wrapper compatibility before running tests.
- A disposable local PostgreSQL database and correctly configured `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, and `JWT_SECRET` where the application requires them. Never use production credentials for experiments.
- Redis/Kafka/Kind/Minikube are only needed for their respective proposed labs. This checkout currently does not wire these systems in.

## Time budget

| Chapter | Reading estimate | Hands-on estimate | You should be able to build or demonstrate |
|---|---:|---:|---|
| [00 Big picture](00-big-picture.md) | 45–75 min | 30–45 min | Trace a release across transaction, events, replicas and failures |
| [01 Testing](01-testing.md) | 2.5–4 hours | 4–7 hours | Focused unit tests, PostgreSQL integration tests, concurrency assertions |
| [02 Docker](02-docker.md) | 1.5–2.5 hours | 2–4 hours | Multi-stage image and local PostgreSQL Compose lab |
| [03 Redis](03-redis.md) | 2–3 hours | 2–4 hours | Safe lease demonstration, limiter/cache design and outage policy |
| [04 Kafka](04-kafka.md) | 2.5–4 hours | 3–6 hours | Outbox/consumer design with duplicate-safe processing |
| [05 Kubernetes](05-kubernetes.md) | 2–3 hours | 3–5 hours | Local Deployment, probes, scaling and rollout investigation |
| [06 Putting it together](06-putting-it-together.md) | 1.5–2.5 hours | 3–5 hours | Diagnose incidents and explain implementation honestly |

Estimates assume active reading and notes; they do not include fixing unrelated build/environment issues. Hands-on labs involving infrastructure require first adding the explicitly marked proposed integration.

## How to study

For each chapter, read the Reality Check first. Read the explanation, inspect the cited source, then do one experiment in a disposable environment. Record the observable result, what it demonstrates, and what it does not demonstrate. Answer the assessment before opening its collapsible answer section. Never “break” a shared database or delete a volume unless its contents are disposable and backed up.

Callouts distinguish important failure modes, interview insights, and repository status. Code identified as proposed is not current application code. The course's architecture diagrams describe target designs, not deployed production infrastructure.

## Course outcomes

After completing the course, you should be able to:

- Choose a test boundary and explain why a mocked unit test cannot establish PostgreSQL locking behavior.
- Test real transaction outcomes, duplicate requests, ownership rules, and concurrent escrow release without overstating what one process proves.
- Package a Spring Boot service with a small, safer image and diagnose container networking, readiness, memory and persistent data.
- Explain Redis leases, expiration, compare-and-delete, fencing, rate limiting, and why PostgreSQL remains authoritative for money.
- Explain Kafka partition ordering, consumer groups, dual writes, transactional outbox failure windows, retries and idempotent consumers.
- Operate a Kubernetes Deployment with distinct readiness/liveness behavior, safe rolling changes and realistic database assumptions.
- Investigate incidents from evidence and describe exactly which guarantees exist in this checkout versus which remain proposed.

## Repository status at course creation

Verified source includes Spring Boot/JPA code, escrow transitions, ledger/account code, a PostgreSQL pessimistic-lock query, transactional escrow service paths, and concurrency-oriented tests. The inspected tree has no Testcontainers setup, Redis client/lock/rate limiter, Kafka/outbox consumer, Dockerfile/Compose file, or Kubernetes resources. The full audit and paths are documented in the relevant chapters. This is an educational guide—not a claim of production readiness.
