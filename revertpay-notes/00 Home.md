# RevertPay 2.0 — Engineering Vault (Home)

> Repo audited: `Siva2583/Revert-Pay-2.0` (branch snapshot at commit `08243a0`).
> Every claim in these notes is traceable to a file path in the repo. Where the README and the code disagree, **the code wins** and I flag it.

## How to use this vault

1. Read `[[Phase 0 - Repository Audit]]` first. It is the map.
2. Then go phase by phase. Do not skip.
3. Each phase note ends with **Interview Questions** and **Practice**. Answer the practice task in the note (or in chat) before moving on.
4. `[[Weakness Register]]` is your honesty list — the things an interviewer *will* probe.
5. `[[Revision Sheet]]` is the night-before-interview cram sheet.

## Vault map

| File | What it covers |
|---|---|
| [[Phase 0 - Repository Audit]] | Structure, architecture, connection map, implemented vs missing, roadmap |
| [[Phase 1 - Java Foundations]] | Enums, records, switch expressions, Optional, generics, BigDecimal, Lombok, streams |
| [[Phase 2 - Spring Boot Internals]] | IoC, bean lifecycle, DI, layered architecture, scheduling |
| [[Phase 3 - REST and Request Lifecycle]] | DispatcherServlet, DTOs, validation, Jackson, status codes, global errors |
| [[Phase 4 - Auth and Security]] | Argon2/BCrypt, JWT, filter chain, SecurityContext, @PreAuthorize, ownership |
| [[Phase 5 - JPA and Hibernate]] | Entities, relationships, derived queries, JPQL, N+1, DDL, schema |
| [[Phase 6 - Transactions and ACID]] | @Transactional proxy, propagation, rollback, missing boundaries |
| [[Phase 7 - Concurrency and Locking]] | Race conditions, pessimistic locks, @Version, deadlocks, schedulers |
| [[Phase 8 - Escrow State Machine]] | Status table, transition rules, traces, gaps |
| [[Phase 9 - Ledger and Idempotency]] | Double-entry, derived balance, idempotency key, request hash, outbox |
| [[Phase 10 - React Frontend]] | Structure, no-router design, hooks, api layer, auth flow |
| [[Phase 11 - Full Stack Trace]] | Login → initiate → fund → ship → release, end to end |
| [[Phase 12 - Failure Scenarios]] | 12 production drills with detection and fixes |
| [[Phase 13 - Production Readiness and Tech Deep Dive]] | Redis, Kafka, Docker, Kubernetes — verified status + concepts |
| [[Phase 14 - Defence Interview]] | L1–L6 question bank with model answers |
| [[Phase 15 - Resume Claim Verification]] | **Every resume claim mapped to a test** + the rewritten resume block |
| [[Revision Sheet]] | Cheat tables |
| [[Weakness Register]] | Severity-ranked defect list from the code audit |

## The 30-second truth about this project

RevertPay 2.0 is a **single Spring Boot monolith + React SPA** implementing an **escrow money-flow with a double-entry ledger**. The *core* (escrow state machine, ledger, pessimistic locking, JWT auth, idempotency key) is genuinely implemented and tested. The *peripheral infrastructure* (Redis locks, Kafka outbox, caching) is **present as code but not wired into the request path** — the README describes a target architecture, not the running one.

Saying that out loud in an interview is worth more than pretending otherwise.

## Quick facts

| Item | Value (verified) |
|---|---|
| Backend | Spring Boot `4.1.1`, Java `25`, Maven wrapper |
| Frontend | React 19 + Vite 8, no router library, plain `fetch` |
| DB | PostgreSQL 16, `ddl-auto=update` (no Flyway/Liquibase) |
| Auth | JWT HS256, `jjwt 0.13.0`, Argon2 default encoder with BCrypt fallback |
| Money | `BigDecimal`, single currency (INR), no currency column |
| Escrow API base | `/api/escrow` (singular — README's `/api/escrows` is wrong) |
| Escrow states | 9, stored as `EnumType.STRING` |
| Locking | `PESSIMISTIC_WRITE` on escrow + account rows, plus `@Version` |
| Redis in request path | **No** (`RedisLockService` never called from main code) |
| Kafka in request path | **No** (`OutboxEvent` never written by anything) |
| Tests | 34 `@Test` methods, 7 `@SpringBootTest` (need a live Postgres) |
| Coverage gate | JaCoCo, 70% line, at `verify` |
