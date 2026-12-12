# Phase 14 — The Full Project Defence

← [[Phase 13 - Production Readiness and Tech Deep Dive]] | Next: [[Revision Sheet]]

> How to use this: **cover the answers.** Answer out loud, then check. Aim for 60–90 seconds per answer, structured as **claim → evidence (file/class) → trade-off → what I'd change**.
>
> The single biggest mistake candidates make with a project like this is overselling. Every strong answer below follows the same shape: *"Here's what I built, here's the exact class, here's the limitation, here's the fix."*

---

## LEVEL 1 — Basic understanding

**1. What is RevertPay in one paragraph?**
A full-stack escrow platform with a double-entry ledger. A buyer initiates a payment against a seller, confirms it within a 40-second window, and funds it — money moves from their account into a single `ESCROW_HOLDING` account. The seller ships, and the buyer confirming delivery (or a timeout job) releases the funds to the seller. A buyer can dispute after shipment, which moves the escrow to `UNDER_REVIEW` for admin resolution with either a release or a refund. Every movement is an immutable `ledger_entry` row, and every state change is an `escrow_status_log` row, so balances are derived rather than stored.

**2. What's the tech stack?**
Spring Boot 4.1.1 on Java 25, Spring Security with JWT, Spring Data JPA + Hibernate on PostgreSQL 16, Redis, Kafka, React 19 + Vite 8. Docker Compose and raw Kubernetes manifests. Maven.

**3. Why escrow at all — what problem does it solve?**
Trust between strangers. The buyer doesn't want to pay before receiving; the seller doesn't want to ship before being paid. A third party holds the money and releases it on a verifiable condition. The whole app is the mechanism for "hold the money, then decide who gets it, and prove it later".

**4. Walk me through the escrow states.**
Nine: `PAYMENT_INITIATED → CREATED → FUNDED → SHIPPED → RELEASED`, plus `UNDER_REVIEW` (from SHIPPED, on dispute), `REFUNDED` (from UNDER_REVIEW), `CANCELLED` and `EXPIRED` (both from PAYMENT_INITIATED only, both terminal).

**5. Which layers exist in the backend?**
Controllers (`EscrowController`, `AuthController`, `AccountController`, `DisputeController`, `LedgerController`, `AdminLedgerController`, `EscrowLedgerDetailsController`, `UserController`), services (`EscrowService`, `LedgerService`, `AccountService`, `AuthService`, `DisputeService`, `EscrowTransitionService`, `PasswordResetService`, `EscrowLedgerDetailsService`, `JwtService`, `ResourceOwnershipService`), repositories (Spring Data interfaces), entities (10 tables), and a security filter chain.

**6. How does the frontend talk to the backend?**
A single `fetch` wrapper, `apiRequest` in `frontend/src/services/request.js`. It attaches `Authorization: Bearer <jwt>` from `localStorage`, JSON-encodes the body, and throws a typed `ApiError` for non-2xx. URL paths live in `services/api.js`. In dev, Vite proxies `/api` to `:8080`; in the K8s manifest the Ingress routes `/api` to the backend Service. The paths are relative, so the same build works in both.

**7. Where is the money stored?**
Not in a column. `ledger_entry` holds one row per movement (`DEBIT`/`CREDIT`, amount, account, reference), and the balance is `SUM(credits) − SUM(debits)` computed by `LedgerEntryRepository.calculateBalance`.

**8. What's `ESCROW_HOLDING`?**
A single system-owned `accounts` row (`ownerType=SYSTEM`, `ownerId=0`) that holds funds between funding and release. Created at startup by the `CommandLineRunner` in `RevertPayApplication` calling `AccountService.createEscrowHoldingAccount`.

---

## LEVEL 2 — Implementation understanding

**9. Show me where the state machine lives and how it validates.**
`escrow/EscrowTransitionService.transition(...)`. It reads the current status, calls a private `isValid(from, to)` built as a `switch` **expression** over `EscrowStatus` with **no `default` branch**, so adding a state fails compilation until the author declares its edges. Invalid ⇒ `InvalidTransitionException`. Valid ⇒ `setStatus` plus an `escrow_status_log` insert through `EscrowStatusLogService.logTransition`, in the same call — so a transition and its audit row are inseparable.

**10. What happens when the buyer funds an escrow?**
`POST /api/escrow/{id}/fund` → `@PreAuthorize("@resourceOwnershipService.isBuyer(...)")` → `EscrowController.fundTransaction` → `EscrowService.fundTransaction` (`@Transactional`): validate token and ownership, check `status == CREATED`, look up `ACC<buyerId>` and `ESCROW_HOLDING`, call `LedgerService.transfer(buyer, holding, amount, escrowId)`, then `transition(FUNDED)`, then save. `transfer` locks both account rows `FOR UPDATE` in ascending id order, recomputes the source balance, throws `IllegalArgumentException("Insufficient available balance")` if it's short, then writes one DEBIT and one CREDIT.

**11. How is the JWT created and validated?**
`JwtService.generateToken` builds HS256 with `subject = user id`, claims `email` and `role`, 1-hour expiry, signed with `Keys.hmacShaKeyFor(jwt.secret)`. `JwtAuthenticationFilter` (a `OncePerRequestFilter`) reads the `Authorization` header, validates the signature and expiry via `Jwts.parser().verifyWith(key)`, extracts the user id, **reloads the `User` from the database**, and sets a `UsernamePasswordAuthenticationToken` with `ROLE_<role>` into the `SecurityContext`. If anything fails it clears the context and lets the chain continue anonymously — the `AuthorizationFilter` then produces 401.

**12. How are passwords stored?**
`DelegatingPasswordEncoder` with `argon2` as the encode default and `bcrypt` registered for verification. Hashes look like `{argon2}$argon2id$...`. `AuthService.verify` also handles legacy un-prefixed `$2a$/$2b$/$2y$` BCrypt hashes via a `new BCryptPasswordEncoder()`, and **re-hashes to Argon2 on successful login** — transparent migration.

**13. How do you prevent double-funding?**
Three overlapping mechanisms: (a) the `status == CREATED` business guard; (b) `LedgerService.transfer` takes `PESSIMISTIC_WRITE` locks on both account rows before reading the balance, so the read-check-write is exclusive; (c) `@Version` on `EscrowTransaction` makes the second `UPDATE` fail. The honest caveat: `fundTransaction` itself reads the escrow with plain `findById`, so (a) is a race and (b)/(c) are what actually hold. The loser gets a 500 rather than a 409.

**14. How does idempotency work on create?**
The client sends `Idempotency-Key` (a `crypto.randomUUID()` in `EscrowInitiate.jsx`, stable across retries of the same payload and rotated after success). The server stores it with a SHA-256 fingerprint of the canonical request in `escrow_transaction.idempotency_key` (unique) and `request_hash`. On a repeat key with a matching hash it replays the original response; with a different hash it intends to return 409 (in practice 500, because `ResponseStatusException` is swallowed by the catch-all).

**15. How does the audit trail work?**
`escrow_status_log` — `from_status`, `to_status`, `actor_id` (nullable: `null` means the system did it), `reason`, `timestamp`. Written only from `EscrowTransitionService`. `EscrowLedgerDetailsService` reads it as the escrow timeline for the UI modal.

---

## LEVEL 3 — Internal working

**16. How does `@Transactional` actually apply to `EscrowService`?**
The class has no interface, so Spring uses a **CGLIB** subclass proxy. The `TransactionInterceptor` wraps each method annotated (or class-annotated) `@Transactional`, gets a `JpaTransactionManager`, begins a transaction (binding a connection + `EntityManager` to the thread via `TransactionSynchronizationManager`), invokes the real method, then commits — flushing dirty entities and issuing `UPDATE`s — or rolls back on `RuntimeException`/`Error`. A self-invocation (`this.otherMethod()`) bypasses the proxy entirely and runs with no transaction.

**17. Why does `LedgerService.transfer` sort account ids before locking?**
Deadlock avoidance. If T1 transfers A→B and T2 transfers B→A, unordered acquisition creates an ABBA cycle; Postgres detects it after `deadlock_timeout` and aborts one with SQLSTATE 40P01. A global total order on acquisition makes a cycle impossible.

**18. What does `@Lock(PESSIMISTIC_WRITE)` generate, and what does it block?**
`SELECT ... FOR UPDATE`. It takes an exclusive row lock: other transactions' `FOR UPDATE` and `FOR NO KEY UPDATE` on that row block, plain `SELECT`s don't (MVCC reads the last committed version). The lock is held until commit/rollback and dies with the connection, so a crashed client can't leave a permanent lock.

**19. What does `@Version` do, and when does it fire?**
Hibernate adds `AND version = <value read>` to the `UPDATE` and increments it. Zero rows updated ⇒ `StaleObjectStateException` ⇒ `OptimisticLockException`. It fires **at flush**, i.e. at commit — *after* your Java code (including ledger inserts) has run, which is why a rollback is essential rather than optional.

**20. Why is the balance not a column?**
Because a stored balance is a cache of a derived fact, and caches drift. A journal of entries is audit-provable: you can recompute at any time, and `SUM(all entries) = 0` is a global invariant you can assert. The cost is that every read is an aggregate — so the production shape would be a materialised balance updated in the same transaction, with a nightly reconciliation job.

**21. Explain `COALESCE` in `calculateBalance`.**
`SUM` over zero rows returns `NULL`, and `NULL.compareTo(x)` throws NPE. `COALESCE(..., 0)` makes an empty account report zero, which is also the semantically correct answer.

**22. What's the N+1 situation?**
`@ManyToOne` defaults to `FetchType.EAGER`, and nothing here overrides it except `PasswordResetToken.user` (`LAZY`). So `findByBuyerId` returns N escrows each with eager `buyer` and `seller` → the list endpoint is 1 + 2N queries. It's invisible because `spring.jpa.open-in-view` defaults to `true`, so lazy loads during Jackson serialization still work. The fix is `@EntityGraph(attributePaths={"buyer","seller"})` or, better, a projection that returns only what `EscrowCard` renders.

**23. Why does the auto-release scheduler re-check the status inside the service?**
Because the candidate query (`findByStatusAndAutoReleaseAtLessThanEqual`) is only a filter taken *outside* any lock. Between the query and the update another actor (the buyer, or the other replica's scheduler) may have changed the row. So `autoReleaseEscrow` takes `findByIdForUpdate`, re-verifies `status == SHIPPED` **and** re-verifies `autoReleaseAt <= now()`, and only then moves money. That double-check-under-lock is what makes the job safe at 2 replicas.

**24. What does `Claims` validation actually check?**
`parseSignedClaims` verifies the HMAC signature over `header.payload` and enforces `exp`/`nbf` (throwing `ExpiredJwtException` / `PrematureJwtException`). The code additionally compares `exp` to now. It does **not** check issuer or audience — those claims aren't set.

---

## LEVEL 4 — Failure scenarios

**25. Two buyers fund the same escrow at the same instant. Trace it.**
Both pass the `CREATED` check because the escrow read is unlocked. Both enter `transfer`, which locks the account pair `FOR UPDATE`; the second blocks. The first debits, credits, transitions to FUNDED, commits, releases the lock. The second now recomputes the balance: if the buyer had enough for one fund only, the guard throws `IllegalArgumentException` → 400. If they had enough for two, the ledger succeeds and the `@Version` `UPDATE` on the escrow fails → `OptimisticLockingFailureException` → 500, and the whole second transaction rolls back including its ledger rows. Money correct; UX wrong. **Fix:** `findByIdForUpdate` in `fundTransaction` + 409.

**26. A request is sent twice with the same idempotency key, simultaneously.**
Neither sees the other's insert (no transaction, read-then-write). One insert wins; the other hits the unique constraint on `idempotency_key` → `DataIntegrityViolationException` → 500. The **constraint** is what actually protects you, not the lookup. **Fix:** `saveAndFlush` inside `@Transactional`, catch the violation, re-read the winner by key, verify the hash, return the same response.

**27. The database dies between the debit and the credit.**
Impossible as two separate failures: both inserts are in the same transaction as the status change (`REQUIRED` propagation, `transfer` joins the caller's transaction). Either all commit or none. `LedgerServiceRollbackTest` asserts it. The gap is the *untransacted* paths: `shipTransaction` and `register` have no `@Transactional`, so their writes are separate transactions.

**28. A JWT expires mid-request.**
If it expires between the filter and the service, the filter already validated it (signature+exp at that moment) and set the authentication, so the request proceeds — the service's own `isTokenValid(token)` call is what would reject it, throwing `AccessDeniedException` inside the controller → catch-all → 500. On the next request the filter fails, no authentication is set, and `AuthorizationFilter` gives a clean 401 via `RestAuthenticationEntryPoint`. **The frontend has no 401 handler**, so from the user's perspective the app silently breaks until they clear `localStorage`.

**29. A seller tries to release someone else's escrow.**
`@PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")` resolves the SpEL bean, loads the escrow, compares `buyer.id` to the principal. False ⇒ `AccessDeniedException` from the method-security interceptor, which is downstream of `ExceptionTranslationFilter` ⇒ `RestAccessDeniedHandler` ⇒ 403 JSON. Nothing about it is logged, so you would never notice the attack.

**30. The expiry job runs while the buyer confirms.**
Both use `findByIdForUpdate`; they serialise. The loser sees the other's status and throws — `"Confirmation window expired"` or `"Transaction cannot be confirmed from status: EXPIRED"` → 500. No money moves either way. **Fix:** return 409 with the terminal status so the UI can render it.

**31. A repository query returns something unexpected.**
Two real cases. (a) `EscrowRepository` declares `EscrowTransaction findById(long)` next to `JpaRepository.findById(ID)` returning `Optional` — same name, opposite null semantics, and the primitive overload can silently win for a `long` literal, producing an NPE at `getStatus()`. (b) `ledger_entry.reference_id` is polymorphic: escrow id for escrow movements, account id for initial funding — so `LedgerTable`'s `GET /api/escrow/{reference_id}/ledger-details` 500s for funding rows.

**32. A React component shows stale data.**
Within a page, `useResource`'s monotonic `requestId` prevents an older response overwriting a newer one, and every mutation calls `refresh()`. Across tabs and across users there is **no** synchronisation: no polling, no websocket, no `storage` listener. The symptom is a user acting on stale state and receiving a 409/500.

**33. What happens if Redis goes down?**
Nothing — no request path touches it. If it were wired into the escrow lock, every escrow mutation would fail (or silently skip the lock, which is worse). That's exactly why "add a distributed lock you don't need" is a net-negative change.

**34. What happens if Kafka goes down?**
Nothing today, because nothing publishes. If the outbox were wired, `OutboxPublisher` would catch the failure per event, leave the row `PENDING`, and retry every 2 s — while holding `SKIP LOCKED` row locks and one DB connection for the duration of the blocking `.get()`. That is the design flaw to fix before wiring it: claim, publish outside the transaction, then mark.

---

## LEVEL 5 — Architecture and trade-offs

**34a. Why a monolith rather than microservices?**
Because the entire business invariant is *one* atomic fact: "money leaves A, enters holding, and the escrow status changes" must commit together. Across services that becomes a saga with compensations, and compensation for a ledger movement is a reversing entry — i.e. more money bugs. A modular monolith with a single database gives me ACID for free. I'd split only where the boundary is already asynchronous (audit/notifications — which is exactly what the outbox is *for*).

**35. Why is CQRS not here?**
One write model and one read model share the same tables. The closest thing to a read model is `EscrowLedgerDetailsService`, which aggregates the transaction, ledger movements, timeline, and dispute into one immutable record DTO for the UI. That's a *view*, not a separate store. I'd introduce a real read model only if the details query became the bottleneck.

**36. Justify pessimistic locking over optimistic for the account rows.**
The critical section is short (an aggregate + two inserts) and the failure mode of optimistic is a retry loop that the client can't drive — a buyer doesn't know how to retry a payment. Blocking for a few milliseconds and returning 409 is a better contract than "try again and maybe it works". I use `@Version` as a second layer on the escrow because that row is touched by schedulers and humans, where a conflict is a genuine race and a clean rejection is fine.

**37. Your `ESCROW_HOLDING` account is a single hot row. Defend it, then attack it.**
**Defend:** it gives one auditable number — "total money held" — and it makes the double-entry story simple (every escrow movement has a system counterparty). **Attack:** every fund and release serialises on that row's `FOR UPDATE`, so throughput is capped by lock hold time; and because the money is fungible, a bug in one escrow's resolution can pay out of another escrow's funds — which is exactly the risk in the dispute double-resolve path. The fix is a holding account **per escrow**, so locks are disjoint and provenance is structural.

**38. Why `ddl-auto=update` and what would you replace it with?**
`update` because it made iteration fast and the schema is still moving. It's wrong for money: no history, no reversibility, can't express data migrations, concurrent startup across replicas can collide, and a field rename leaves a stale column with data rather than failing. Replacement: Flyway with `V1__init.sql`… plus `spring.jpa.hibernate.ddl-auto=validate`, so drift fails at startup instead of being silently "fixed".

**39. Why no interface on `EscrowService`?**
YAGNI — there's one implementation and no alternate. Interfaces earn their keep at module boundaries you actually mock, and Mockito mocks concrete classes fine. The cost is CGLIB proxies for `@Transactional`, which is fine because the class isn't `final` and its methods aren't `final`. If I later needed a JDK proxy (e.g. for a different AOP setup) I'd extract the interface then.

**40. Where does authorization belong?**
Ideally in one place that can't be forgotten: an owner-scoped repository query (`findByIdAndBuyerId`) used by every mutating method, so a missing annotation can't open a hole. Currently it's split across `@PreAuthorize` SpEL ownership checks, inline service checks, and URL rules — three layers that each cover different endpoints. The gap is proof: `DisputeController.raiseDispute` has no annotation and only the inline check, and a denial there becomes a 500.

**41. Rate limiting design.**
`RateLimitService` is a fixed-window `INCR` + `EXPIRE`, unused. The design is wrong in two ways: the two commands aren't atomic (a crash between them leaves a key with no TTL), and fixed windows allow a 2× burst at the boundary. The fix is either a Lua script doing `INCR`+`EXPIRE` atomically, or a token bucket / sliding-window log. Placement matters more than the algorithm: it should protect `/api/auth/login` and `/api/auth/forgot-password` first, keyed by IP + email, failing **closed** for auth and **open** for reads.

**42. What's the correct use of a distributed lock here?**
None, currently. PostgreSQL row locks are the authoritative serialiser and they die with the connection. A Redis lock adds a second failure domain and, without a fencing token, is unsafe the moment the critical section outruns the TTL. If a future service needed to coordinate with this one, I'd add Redis with fencing tokens, a documented fail-open policy, and a longer TTL than the measured p99 critical section.

---

## LEVEL 6 — Production engineering

**43. Your pods are in `CrashLoopBackOff` right after deploy. Where do you look?**
First: the probe. `readinessProbe`/`livenessProbe` hit `/actuator/health`, and `SecurityConfig` permits only the four auth endpoints — so the probe gets 401, readiness never passes, liveness fails and the kubelet restarts the container. `kubectl describe pod` shows `Liveness probe failed: HTTP probe failed with statuscode: 401`. One line fixes it (`permitAll` for `/actuator/health`). Second: the startup race on `ESCROW_HOLDING` across two replicas. Third: a missing `DB_URL` env (fail-fast at context startup, visible in logs before the probe even matters).

**44. What would you add for observability on day one?**
Correlation ids (a filter generating/propagating `X-Request-Id`, included in the error body and every log line), structured JSON logs, logging in the catch-all (currently silent), `/actuator/prometheus` exposure, and four business metrics above all technical ones: `escrow_transitions_total{from,to}`, `ledger_entries_total{type}`, `idempotent_replay_total`, and `authorization_denied_total`. Plus an alert on `SUM(credits) − SUM(debits) != 0` — that single alert is worth more than any dashboard.

**45. Design the reconciliation job.**
Nightly, per escrow reference: exactly one DEBIT and one CREDIT of equal amount for each money-moving transition, mapped from `escrow_status_log`; every `FUNDED|SHIPPED|RELEASED` escrow must have a funding pair; every `RELEASED` must have a release pair; every `REFUNDED` must have a refund pair. Globally, `SUM(credits) − SUM(debits) = 0`. Any mismatch pages someone. This is the check that turns "I think the ledger is right" into "the ledger is provably right".

**46. How would you scale to 10k escrows/day?**
In order: (1) index `ledger_entry(account_id)` and `(reference_id)`, `escrow_transaction(status, auto_release_at)`, and the FK columns — the aggregate inside the lock is currently a table scan; (2) replace the derived balance with a materialised balance column updated in the same transaction, reconciled nightly; (3) per-escrow holding accounts to remove the hot row; (4) `ShedLock` for the schedulers so only one replica runs them; (5) paginate the list endpoints (none are paginated today); (6) Flyway + `ddl-auto=validate`; (7) add `@EntityGraph`/projections to kill the N+1s; (8) then think about splitting the audit/notification path onto the outbox that's already designed.

**47. Multi-region / DR?**
Single-region Postgres with PITR backups and a read replica; Redis is disposable (locks); Kafka would need RF ≥ 3 across zones (currently RF=1 in compose/K8s, which makes `acks=all` meaningless). Cross-region active-active for a ledger needs a single-writer-per-account discipline — realistically you'd keep writes in one region and scale reads out. Say you'd not attempt active-active for money without a strong reason.

**48. How would you make the ledger tamper-evident?**
Chain each entry's hash to the previous entry's hash (a hash chain), or sign batches and publish the root, or append to an append-only store (S3 Object Lock / a WORM bucket). Right now the ledger is append-only **by convention** — nothing in the DB prevents an `UPDATE ledger_entry`.

**49. What's your rollout plan for the security bugs?**
Priority order, all small diffs: (1) delete `LedgerController`'s `/api/auth/transfer` (unauthenticated money movement); (2) stop trusting `RegisterRequest.role` (privilege escalation to ADMIN); (3) add ownership checks to `AccountController` (BOLA); (4) add `@ExceptionHandler(ResponseStatusException.class)` and handlers for `InvalidTransitionException`/`DataIntegrityViolationException`/`OptimisticLockingFailureException`; (5) log 5xx with an id; (6) 401 handling in the frontend; (7) `permitAll` on `/actuator/health`; (8) make `register` transactional and stop funding new users from `ESCROW_HOLDING`.

**50. If you had one more week on this project, what would you ship?**
"Truthful version: the three things that make it *defensible* rather than the three that make it look bigger. One: the security fixes above — the transfer endpoint and the role escalation are the kind of thing that ends an interview if I miss them and I find them. Two: proper HTTP semantics — 404/409/mapped domain exceptions plus `@WebMvcTest` slice tests asserting them, because right now no test would catch a wrong status code. Three: Testcontainers + a `test` profile so `mvn test` is hermetic and CI is green. Then, if there's time, wire the outbox so the Kafka path is real rather than designed."

---

## The three questions you must not fumble

**A. "Tell me about a bug you found in your own code."**
Use the `reference_id` one or the `raiseDispute` 403→500 one. Both are discoveries, both have a concrete fix, and neither undermines the core. Do **not** claim there are no bugs.

**B. "What are you least happy with?"**
"`EscrowService`. It's 430 lines with eight transaction-script methods, it re-parses JWTs in six of them, and half of them take locks while the other half don't. The 8 methods should each be a straight line: load with a lock, validate the edge, call the ledger, transition, return a DTO — and the token parsing should disappear entirely in favour of the principal from the `SecurityContext`."

**C. "Why should I believe you wrote this?"**
Then walk the `EscrowInitiate.jsx` idempotency `useRef` mechanism, the `firstId/secondId` deadlock ordering, the `stripTrailingZeros` in the request hash, and the `EscrowLifecycle` decision to render nothing for terminal states because the audit log is the source of truth. **Those four details together are impossible to memorise from a README** — they're the fingerprints of authorship. Have them loaded.

---

## Self-scoring rubric

| If you can… | You're at |
|---|---|
| name the states, layers, and endpoints | L1–2, junior |
| trace a fund/release with SQL and locks | L2–3, mid |
| explain propagation, the proxy, EAGER/N+1, and the balance aggregate | L3, strong mid |
| run a concurrency trace unaided and name the losing request's status | L4, senior-ish |
| defend a locking choice and name where it's redundant | L5, senior |
| give the 5 reasons the Kafka path can't work and a prioritised fix list | L6, senior/staff-adjacent |

**Next:** [[Revision Sheet]] and [[Weakness Register]]
