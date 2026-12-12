# Weakness Register — verified defects, ranked

← [[00 Home]]

Every item here was confirmed against the source, not inferred from the README. Use this as your honest backlog and as your answer bank for "what would you fix?".

Severity: **S1** = security/money correctness, fix before anyone else touches this. **S2** = correctness or deploy-blocking. **S3** = quality/scale. **S4** = hygiene.

---

## S1 — Fix first

| # | Defect | File | Effect | Fix |
|---|---|---|---|---|
| 1 | `POST /api/auth/transfer` moves money between arbitrary accounts with **no authorization** beyond being logged in | `ledger/LedgerController.java` | Any buyer can drain any account to any account | Delete the endpoint; money movement belongs in a service |
| 2 | `RegisterRequest.role` is trusted | `user/AuthService.register`, `dto/RegisterRequest.java` | Anyone self-registers as **ADMIN** and can resolve disputes (release/refund) | Ignore client role; default to BUYER; provision admins out-of-band |
| 3 | `AccountController` exposes account read/create with **no ownership check** and takes the `Account` **entity** as the request body | `account/AccountController.java` | Any user reads any account; can create an account with arbitrary `ownerId`/`ownerType` | DTO + owner checks; admin-only where appropriate |
| 4 | New users are funded ₹5000 **out of `ESCROW_HOLDING`** | `account/AccountService.createAccount` | On a fresh DB registration always fails; on a funded DB it **spends other people's escrowed money** | Fund from a dedicated seeded SYSTEM account, or drop demo funding |
| 5 | `register` is **not transactional** | `user/AuthService.register` | User row commits, account/funding fails → orphan user who can never re-register | `@Transactional` across user + account + funding |
| 6 | Admin dispute resolution has **no lock and no `@Version` on `Dispute`** | `dispute/DisputeService.resolveDispute` | Two admins can both pass `UNDER_REVIEW`; only the holding-account balance prevents a double payout — and it would pay from another escrow's money | `findByIdForUpdate` on the escrow + `@Version` on `Dispute` + conditional update |
| 7 | `/actuator/health` is **not permitted** in the security chain | `config/SecurityConfig` | K8s liveness+readiness get 401 → restart loop, service 502s; Dockerfile `HEALTHCHECK` always unhealthy | `permitAll` for `/actuator/health(/**)` |
| 8 | JWT in `localStorage`, 1h hard expiry, **no revocation**, no refresh | `frontend/src/App.jsx`, `security/JwtService` | XSS exfiltration; stolen session valid for an hour even after a password reset; silent breakage at expiry | `tokenVersion` claim bumped on reset/logout; short access token + refresh; 401 handler |
| 9 | Password reset **does not invalidate existing JWTs** | `user/PasswordResetService.resetPassword` | Attacker with a session survives the victim's reset | Same `tokenVersion` mechanism |

## S2 — Correctness / deploy-blocking

| # | Defect | File | Effect | Fix |
|---|---|---|---|---|
| 10 | `frontend/Dockerfile` **does not exist** but compose + CI reference it | `docker-compose.yml`, `.github/workflows/ci.yml` | Compose fails; CI `docker` job fails | Add multi-stage build + nginx with SPA fallback and `/api` proxy |
| 11 | `@ExceptionHandler(Exception.class)` shadows `ResponseStatusException` | `exception/GlobalExceptionHandler` | Every intended 401/403/404/409 becomes **500** | Add a `ResponseStatusException` handler; add handlers for `InvalidTransitionException`, `DataIntegrityViolationException`, `OptimisticLockingFailureException`, `HttpMessageNotReadableException` |
| 12 | Catch-all **logs nothing** | `exception/GlobalExceptionHandler` | 5xx are invisible in production | Log at ERROR with a correlation id; return the id to the client |
| 13 | `transactionRequest` has **no `@Transactional`**; idempotency is read-then-write | `escrow/EscrowService.transactionRequest` | Concurrent duplicate keys → unique violation → 500 instead of replay | `@Transactional` + `saveAndFlush` + catch `DataIntegrityViolationException` → re-read & replay |
| 14 | `shipTransaction` has **no `@Transactional`** | `escrow/EscrowService.shipTransaction` | `escrow_status_log` can commit while the status update fails | Annotate; single boundary |
| 15 | `fundTransaction` / `shipTransaction` / `cancelTransaction` / `Underreview` read the escrow with plain `findById` | `escrow/EscrowService`, `dispute/DisputeService` | Check-then-act races; losers get 500 | Use `findByIdForUpdate` everywhere, or a conditional `UPDATE … WHERE status = :from` |
| 16 | `DisputeController.raiseDispute` has **no `@PreAuthorize`** | `dispute/DisputeController` | Relies on an inline check; a denial throws inside the controller → **500 instead of 403** | Add the annotation; map `AccessDeniedException` thrown in services |
| 17 | `DisputeController` has validation annotations that **never run** (no `@Valid`) | `dispute/DisputeController`, `dto/DisputeRequest` | `description` can be null → DB constraint violation → 500 | Add `@Valid` |
| 18 | `escrow_status_log` written before status update on untransacted paths, and `dispute.status` never reaches `RESOLVED`; `escrow.resolvedAt`/`resolution` never set | `EscrowService`, `DisputeService`, `EscrowTransaction` | Dead enum constant, dead columns; UI shows "—" | Set them in the resolve transaction |
| 19 | `ledger_entry.reference_id` is **polymorphic** (escrow id for escrow moves, account id for provisioning) | `AccountService.createAccount` | `LedgerTable` details modal 500s for funding rows | Add `reference_type`, or a dedicated reference for provisioning |
| 20 | Derived query override `EscrowTransaction findById(long)` shadows `Optional<T> findById(ID)` | `escrow/EscrowRepository` | Same method name, opposite null semantics → intermittent NPE | Delete it |
| 21 | Backend `mvn test` needs a live DB: no test profile, no Testcontainers usage despite the dependency | `backend/src/test/**` | CI backend job fails; tests are not hermetic | `@Testcontainers` + `@ServiceConnection` + `application-test.properties` |
| 22 | No test asserts HTTP status codes | `backend/src/test/**` | Every S2 status-code bug above is invisible to the suite | `@WebMvcTest` slice tests per controller |
| 23 | `ddl-auto=update` in all environments | `application.properties` | Concurrent startup across 2 replicas can collide; no history; no rollback | Flyway + `ddl-auto=validate` |
| 24 | Two implementations of "balance" (SQL aggregate vs Java loops) | `LedgerEntryRepository.calculateBalance` vs `AccountController.findBalance`, `UserController.getMyAccount` | Divergence risk | One `BalanceService` |
| 25 | `AccountController.findBalance` uses `.get()` on an `Optional` | `account/AccountController` | `NoSuchElementException` → 500 on an unknown account | `orElseThrow` with 404 |
| 26 | `GET /api/accounts/{acc}` returns `Optional<Account>` as the body | `account/AccountController` | Unusable JSON contract | Unwrap into a DTO |
| 27 | Entities returned as API responses (`/api/escrow/buyer|seller|admin`) | `escrow/EscrowController` | Mass assignment/leak risk, N+1, `User.password` protected only by `@JsonIgnore` | Projections or DTOs |

## S3 — Quality and scale

| # | Defect | File | Effect |
|---|---|---|---|
| 28 | **No index** on `ledger_entry.account_id`, `reference_id`, `escrow_transaction(buyer_id, seller_id, status, auto_release_at)`, `escrow_status_log.escrow_id` | schema (Hibernate-generated) | Every balance computation is a full scan **inside a row lock**; schedulers scan every 5 s |
| 29 | `expireEscrows` loads **all** `PAYMENT_INITIATED` rows every 5 s and locks each | `escrow/EscrowScheduler` | O(n) row locks for nothing | Candidate query on `confirmationDeadline <= now()` |
| 30 | Scheduler exceptions are swallowed with no log | `escrow/EscrowScheduler` | A permanently failing escrow is invisible |
| 31 | No leader election for `@Scheduled` under 2 replicas | `EscrowScheduler`, `OutboxPublisher` | 2× work and lock contention | ShedLock / CronJob |
| 32 | `kafkaTemplate.send(...).get()` **inside** a transaction holding `SKIP LOCKED` locks | `kafka/OutboxPublisher` | Pool exhaustion if the broker is slow (once wired) | Claim → publish → mark, three transactions |
| 33 | Kafka path cannot work: no outbox writers, no producer callers, `UUID` vs `Long` id mismatch, **no serializer config** | `kafka/**`, `application.properties` | Pipeline is inert and would fail if wired | Wire it, fix the contract, add Json serializer/deserializer + trusted packages |
| 34 | Consumer dedupe is check-then-act (`existsById` → `save`) | `kafka/EscrowEventConsumer` | Redelivery race → PK violation → infinite retry | Catch the duplicate-key violation |
| 35 | No pagination on any list endpoint | controllers | Unbounded response sizes |
| 36 | Two full in-memory aggregations per admin-ledger request | `ledger/AdminLedgerController` | O(n) heap over unbounded history | `GROUP BY type` in SQL |
| 37 | Client-side N+1: one dispute fetch per escrow row | `SellerEscrows.jsx`, `AdminEscrows.jsx` | 21 requests for 20 disputes | Include dispute in the list DTO |
| 38 | No 401 handling in the frontend | `services/request.js`, `App.jsx` | Session expiry is unrecoverable without a manual reload |
| 39 | Hikari `maximumPoolSize` unset; no pool metrics exposed | `application.properties` | Blind to pool exhaustion; 20 conns for 2 pods |
| 40 | Actuator exposes only `health,info` (no `metrics`/`prometheus`) | `application.properties` | No observability |
| 41 | No `FUNDED → EXPIRED/REFUNDED` edge | `escrow/EscrowTransitionService` | A funded escrow whose seller never ships is **stuck forever**; the buyer can't even dispute (requires SHIPPED) |
| 42 | Single global `ESCROW_HOLDING` account | `AccountService`, `EscrowService` | Hot row; funds are fungible across escrows | Holding account per escrow |
| 43 | `spring.jpa.open-in-view` not disabled | `application.properties` | Hides the N+1 in serialization; lazy access outside the service silently works |
| 44 | `@ManyToOne` EAGER (default) on all associations except one | entities | N+1 on every list endpoint | `LAZY` + `@EntityGraph`/projections |

## S4 — Hygiene

| # | Item | Detail |
|---|---|---|
| 45 | 13 empty Java classes | `JwtConfig`, `CustomUserDetailsService`, `UserService`, `LedgerType`, `EscrowAutoReleaseJob`, `ApiResponse`, `ErrorResponse`, `IdempotencyConflictException`, `ConcurrentModificationException`, `InsufficientFundsException`, `DisputeResolution`, `DisputeResponse`, `DisputeResponseRepository` |
| 46 | 9 empty frontend files | `context/AuthContext.jsx`, `hooks/useAuth.js`, `pages/*.jsx` (3), `routes/AppRoutes.jsx`, `services/authService.js`, `utils/constants.js`, `styles/global.css` |
| 47 | Orphaned components | `Transfer.jsx`, `Dashboard.jsx`, `Navbar.jsx`, `Register.jsx` — not imported by `App.jsx` |
| 48 | Debug endpoints in production | `/api/bruno`, `/api/testy`, `/api/test` |
| 49 | `System.out.println` as logging | `AccountController`, `AccountService`, `EscrowLedgerDetailsController` |
| 50 | Duplicate CORS configuration | `CorsConfig` (dead) vs `SecurityConfig` (live); origin hardcoded to `localhost:5173`; `app.frontend-url` property unused |
| 51 | Dead config | `spring.cache.type=redis` (no `@Cacheable`), `spring.security.user.*` (unused), `app.frontend-url` (unused), `APP_USERNAME` in K8s |
| 52 | Password policy inconsistent | frontend `minLength=6`, reset flow requires 8, `RegisterRequest` has **no** length constraint |
| 53 | Two classes named `InvalidTransitionException` | `escrow/` (thrown) and `exception/` (dead) |
| 54 | `exception/ConcurrentModificationException` shadows `java.util.ConcurrentModificationException` | Genuine trap for a future reader |
| 55 | `@NotBlank` on non-String fields | `dto/EscrowInitiateResponse` (`BigDecimal`, `EscrowStatus`) — meaningless and ignored |
| 56 | Duplicate field assignment | `transactionRequest` sets `createdAt` twice |
| 57 | Inconsistent time types | `LocalDateTime` everywhere except `Instant` in `PasswordResetToken`/`OutboxEvent`/`AuditLog`, and `EscrowEvent` |
| 58 | Secrets committed as placeholders in `k8s/secret.yaml` | Fine as a template, dangerous as a habit |
| 59 | JaCoCo 70% gate never runs in CI | CI runs `mvn test`, the gate is on `verify` |
| 60 | `git log` shows one commit | No history to show incremental engineering — be ready to explain your workflow verbally |

---

## The 5-item answer to "what would you fix first?"

1. **Delete `/api/auth/transfer`** and stop trusting `RegisterRequest.role` — five-line diff, closes an unauthenticated money-movement hole and an admin escalation.
2. **Exception handling**: add `ResponseStatusException`, `InvalidTransitionException`, `DataIntegrityViolationException`, `OptimisticLockingFailureException` handlers, and **log 5xx**. Turns dozens of misleading 500s into correct 4xx and makes failures visible.
3. **`/actuator/health` in `permitAll`** + add the missing `frontend/Dockerfile`. Makes the deployment actually deployable.
4. **`@Transactional` on `register` and `transactionRequest`**, plus `saveAndFlush` + replay-on-conflict for idempotency. Fixes the two "partially applied operation" bugs.
5. **Indexes**: `ledger_entry(account_id)`, `ledger_entry(reference_id)`, `escrow_transaction(status, auto_release_at)`, `escrow_transaction(buyer_id)`, `escrow_transaction(seller_id)`, `escrow_status_log(escrow_id)`. One migration, removes a table scan from inside every row lock.

Then: Flyway, Testcontainers, pagination, a `tokenVersion` for JWT revocation.

---

## What is genuinely strong (say this too)

Do not let the register make you sound like the project is worthless. These are real, and they are above the level of a typical portfolio:

- The **state machine is a single chokepoint** with a whitelist `switch` that has no `default`, and it is **exhaustively tested across all 81 from/to pairs**.
- The **ledger is append-only with a derived balance**, so `SUM(all entries) = 0` is a checkable global invariant.
- `LedgerService.transfer` takes **ascending-id locks** — explicit, correct deadlock avoidance, with a comment explaining it.
- Schedulers use the **candidate-query-then-recheck-under-lock** pattern, which is the correct way to make a time-based job safe at N replicas.
- **Idempotency uses a unique DB constraint plus a SHA-256 fingerprint with `stripTrailingZeros` normalisation**, and distinguishes "replay" from "key reuse with a different payload".
- The client **keeps the idempotency key stable across retries via a `useRef` fingerprint** and rotates it after success.
- **Argon2 with transparent BCrypt upgrade** on login, plus legacy un-prefixed hash support.
- Password reset uses **256-bit random tokens with only the SHA-256 hash stored**, single-use, and invalidates prior tokens.
- `useResource` implements **abort + monotonic request id** (no stale overwrite) and `useAsyncAction` implements **ref-based single-flight** (no double-click).
- `EscrowLifecycle` **refuses to infer** a path for terminal states because the audit log is the source of truth.
- The backend Dockerfile is a **correct multi-stage layered build with a non-root user and container-aware heap**; the outbox design uses **`SKIP LOCKED` correctly**, and the consumer is **idempotent by design**.
