# Phase 12 — Failure Scenarios and Debugging Drills

← [[Phase 11 - Full Stack Trace]] | Next: [[Phase 13 - Production Readiness and Tech Deep Dive]]

> For each drill: **cause → where → detect → current handling → production fix.** Learn the "detect" column especially — that is what separates an engineer from a tutorial follower.

---

## Drill 1 — Two buyers fund the same escrow simultaneously

**Cause.** Both requests pass `status == CREATED` because `fundTransaction` reads with plain `findById` (no lock).

**Where.** `EscrowService.fundTransaction` (+ `LedgerService.transfer` underneath).

**Detect.** `OptimisticLockingFailureException` / `StaleObjectStateException` in logs (if anything logged it — it isn't). Symptom: one user gets a 500 on a valid-looking action. DB check: `SELECT * FROM ledger_entry WHERE reference_id = ? AND type='DEBIT'` — should be exactly one DEBIT for a fund.

**Current handling.** The account `FOR UPDATE` locks serialise the money step, and `calculateBalance` re-checks under lock; `@Version` rejects the second write. Money is safe; UX is 500.

**Production fix.** `findByIdForUpdate` in `fundTransaction`, catch the domain conflict, return 409 with the current status. Plus a prometheus counter on 409-vs-500 per endpoint.

---

## Drill 2 — The client retries `POST /initiate` (network timeout)

**Cause.** The first request succeeded; the response was lost.

**Where.** `EscrowInitiate.jsx` → `EscrowController.initiate` → `transactionRequest`.

**Detect.** Two rows with the same `idempotency_key` would be the bug — impossible because of the unique constraint. Log the replay: currently the replay path is silent, so you can't tell replays from first calls.

**Current handling.** Correct: same key + same hash → replay the original response. **But** the replay is a `findByIdempotencyKey` read that races with a concurrent duplicate; simultaneous duplicates hit the unique constraint and surface as 500.

**Production fix.** `@Transactional` + `saveAndFlush` + catch `DataIntegrityViolationException` → replay the winner. Add a metric `idempotent_replay_total`.

---

## Drill 3 — The database dies mid-transaction

**Cause.** Postgres failover, network partition, OOM.

**Where.** Any `@Transactional` method; HikariCP surfaces `SQLTransientConnectionException` / `CannotGetJdbcConnectionException`.

**Detect.** Hikari pool metrics (`hikaricp_connections_pending`), `SQLState 08006` in logs.

**Current handling.** The transaction rolls back — no half state. Hikari retries acquiring a connection for `connectionTimeout` (30 s default) then fails the request with 500. Because `@Transactional` never sees a partial commit, correctness survives. **But** if the DB dies *between* two separate transactions in `AuthService.register` (no `@Transactional`), you get an orphan user.

**Production fix.** `@Transactional` on `register`; connection pool sizing (`maximumPoolSize` is unset → 10 per pod × 2 pods = 20); retry with backoff for read-only endpoints; a circuit breaker so a dead DB fails fast instead of queuing 10 waiting threads.

---

## Drill 4 — The JWT expires during a session

**Cause.** 1-hour hard expiry, no refresh token.

**Where.** `JwtService.generateToken` (exp) → `JwtAuthenticationFilter.isTokenValid` → 401 via `RestAuthenticationEntryPoint`.

**Detect.** A sudden burst of 401s per user; the frontend shows error states everywhere with no logout.

**Current handling.** The filter can't validate → no authentication → `AuthorizationFilter` denies → clean 401 JSON. The **frontend** has no 401 handler, so the user is stuck until a manual reload (and even then, `localStorage` still holds the dead token — `App.jsx` renders the workspace and every call fails).

**Production fix.** Short-lived access token (15 min) + refresh token; in `apiRequest`, on 401 with `data.error === "Unauthorized"`, clear `localStorage` and force the login screen. Minimum viable: a `useEffect` in `App.jsx` that logs out when `jwtDecode(token).exp * 1000 < Date.now()`.

**This is the best "I'd fix this first" answer for the frontend**, because it's a one-hour bug with a user-visible outage.

---

## Drill 5 — Frontend sends invalid data

**Cause.** Client bug, curl, Postman, or a bypassed form.

**Where.** Three possibilities, in order of what actually happens:
1. JSON shape wrong → `HttpMessageNotReadableException` → **no handler** → catch-all → 500. (Should be 400.)
2. Bean validation fails (only register/login/initiate) → 400 with a field message ✅.
3. No bean validation (`raiseDispute` description) → reaches the DB → `DataIntegrityViolationException` → 500.

**Detect.** If it's case 1 or 3, the log is empty (catch-all doesn't log). The only evidence is the frontend's generic "could not be completed".

**Current handling.** Partial and inconsistent.

**Production fix.** `@ExceptionHandler(HttpMessageNotReadableException)` → 400; add `@Valid` to every `@RequestBody`; log all 5xx with the stack trace and a correlation id.

---

## Drill 6 — A seller tries to release someone else's escrow

**Cause.** Deliberate or a UI bug.

**Where.** `EscrowController.confirm-delivery` → `@PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")` → false.

**Detect.** `RestAccessDeniedHandler` logs nothing; `logging.level.org.springframework.security=INFO` won't show it either. **You would not notice this attack.**

**Current handling.** 403 JSON: `{"timestamp":…,"status":403,"error":"Forbidden","message":"You do not have permission to access this resource","path":"/api/escrow/21/confirm-delivery"}`. Correct — and note the response deliberately doesn't reveal whether the escrow exists.

**Production fix.** Log every authorization denial at WARN with the principal id, resource id, and endpoint; count them; alert on a spike (that's what credential-stuffing and IDOR enumeration look like).

---

## Drill 7 — The expiry job and a buyer's confirm race

**Cause.** Both `checkExpiry` (scheduler) and `confirmTransaction` (buyer) target a `PAYMENT_INITIATED` escrow at the 40 s boundary.

**Where.** `EscrowScheduler.expireEscrows` → `EscrowService.checkExpiry` vs `EscrowController.confirmTransaction`.

**Detect.** Look for `escrow_status_log` rows with timestamps within milliseconds of the deadline, and for a user complaint "I clicked confirm and got an error".

**Current handling.** Both use `findByIdForUpdate`, so they serialise. The loser sees the new status and throws (`"Transaction cannot be confirmed from status: EXPIRED"`) → 500. Money: nothing moved (correct — expiry and confirmation don't touch the ledger).

**Production fix.** 409 with the terminal status in the body so the UI can render EXPIRED instead of an error toast. Also widen the window or use a DB-side `now()` so clock skew can't move the boundary.

---

## Drill 8 — The auto-release job runs while the buyer confirms

**Cause.** `autoReleaseAt` passed at the same moment the buyer clicks "Confirm delivery".

**Where.** `EscrowScheduler.autoReleaseEscrows` → `autoReleaseEscrow` vs `confirmEscrow`.

**Detect.** A user report of "I confirmed but got an error and the money still went to the seller".

**Current handling.** Both take `findByIdForUpdate`. Winner releases; loser sees `RELEASED != SHIPPED` and throws `IllegalStateException` → 500. Exactly one pair of ledger entries. Covered by `EscrowAutoReleaseConcurrencyTest`.

**Production fix.** 409 (or 200 with the current state — the intent was fulfilled either way, so 200 is arguably better UX). Add a log line at INFO whenever auto-release wins a race, because it means a human was about to do the same thing.

---

## Drill 9 — A transaction rolls back *after* money was written

**Cause.** Any exception thrown after `ledgerService.transfer(...)` but inside the same `@Transactional` method — e.g. `transition()` rejecting an illegal edge, or the `@Version` `UPDATE` failing.

**Where.** `fundTransaction`, `confirmEscrow`, `resolveDispute`.

**Detect.** `LedgerServiceRollbackTest` proves the mechanism. In production: a mismatch between `escrow_status_log` and `ledger_entry` for a `reference_id` (a FUNDED log with no DEBIT/CREDIT pair would be the smoking gun).

**Current handling.** Correct. Because `transfer` joins the caller's transaction (`REQUIRED` propagation), the ledger inserts are rolled back with the status change. This is precisely *why* propagation must not be `REQUIRES_NEW` here.

**Production fix.** A nightly reconciliation job asserting, for every escrow: `FUNDED|SHIPPED|RELEASED ⇒ exists a DEBIT+CREDIT pair for that reference_id`, and `sum(all ledger_entry) == 0`. Alert on any mismatch. This is the single most valuable production addition.

---

## Drill 10 — A repository query returns something unexpected

**Two concrete cases in this repo.**

**(a) `reference_id` is polymorphic.** `AccountService.createAccount` writes `reference_id = account.id` (initial funding); every escrow transfer writes `reference_id = escrow.id`. `LedgerTable.jsx` then calls `GET /api/escrow/{reference_id}/ledger-details` for *any* clicked entry. For an initial-funding entry, that escrow id doesn't exist → `IllegalArgumentException("Escrow not found")` → `ResponseStatusException(404)` → collapses to **500** → the modal shows "Unable to load transaction".

**Detect.** The exact UI symptom: some ledger rows open a details modal, others show an error. Compare `reference_id` against `escrow_transaction.id` and `accounts.id`.

**Fix.** Add `reference_type ('ESCROW'|'ACCOUNT'|'SYSTEM')`; make the UI only call the escrow endpoint when `reference_type = 'ESCROW'`.

**(b) `findById(long)` shadows `findById(ID)`.** `EscrowRepository` declares `EscrowTransaction findById(long escrowId)` next to `JpaRepository`'s `Optional<T> findById(ID)`. Callers using a `long` literal get the raw (nullable) variant; callers using a `Long` object get the `Optional` variant. Same method name, opposite null semantics. **This is a genuine landmine**: `escrowRepository.findById(21L)` (Long) → `Optional`; `findById(21)` (int→long) → may bind to the primitive overload → `EscrowTransaction` that can be null.

**Detect.** An intermittent `NullPointerException` at `transaction.getStatus()` that nobody can reproduce. Check the call site's literal type.

**Fix.** Delete the custom `findById(long)`; use the inherited `Optional` everywhere.

---

## Drill 11 — The React component shows stale data

**Cause.** No polling, no websockets, no `storage` event listener. Two tabs, or a second actor (seller/admin) changing state.

**Detect.** Hard to detect by definition. The tell is a user acting on stale UI and getting a 409/500 (e.g. clicking "Confirm delivery" on an escrow that was auto-released 3 seconds ago).

**Current handling.** `useResource` prevents *out-of-order* staleness within a page (the `requestId` guard) and `refresh()` after every mutation keeps one tab consistent. Cross-tab and cross-user staleness is unaddressed.

**Production fix.** Poll the escrow list every 15–30 s while the tab is focused (`document.visibilityState`); a `storage` listener so a logout in one tab logs out all; optionally SSE for status changes. Server-side, that means an ETag or `updatedAt` so the client can skip re-renders.

---

## Drill 12 — `ESCROW_HOLDING` is missing (or empty)

**Cause A.** The bootstrap runner hasn't run yet (fresh pod started before the DB was ready) — `createEscrowHoldingAccount` throws `NoSuchBean`-style runtime errors on every fund.
**Cause B.** The account exists but has **balance 0**, which is the *normal* state on a fresh DB — and it means registration's ₹5000 demo funding always fails.

**Detect.** `Insufficient available balance` on **registration**, or `ESCROW_HOLDING account not found` on fund/release. `SELECT * FROM accounts WHERE account_number='ESCROW_HOLDING'` and `SELECT COALESCE(SUM(...),0) FROM ledger_entry WHERE account_id = ?`.

**Current handling.** Half-handled: the runner creates the row if absent (with a cross-replica race), but nothing ever *funds* it. The demo is structurally broken from a clean database.

**Production fix.** Move the reference account into a migration (`INSERT … ON CONFLICT DO NOTHING`); fund demo accounts from a separate seeded `SYSTEM_ALLOCATION` account with a starting credit, **never** from `ESCROW_HOLDING`; add a startup health check that fails readiness if the holding account is missing.

---

## Drill 13 — Kafka is down (when the pipeline is wired)

**Cause.** Broker unavailable.

**Where.** `OutboxPublisher.publishPendingEvents` → `kafkaTemplate.send(...).get()`.

**Detect.** `log.error("Failed to publish outbox event …")` (this one *is* logged), plus growing `outbox_event` rows in `PENDING`.

**Current handling.** If it were wired: the publisher catches per-event, leaves the row `PENDING`, retries every 2 s forever. The **risk** is the blocking `.get()` inside the transaction holding row locks. Today: the pipeline is inert, so nothing happens at all.

**Production fix.** Claim → publish → mark (three transactions, no I/O under lock); a `PENDING` age metric with an alert; a bounded retry with `attempt_count` and a dead-letter table.

---

## Drill 14 — Two pods start at the same time on a fresh database

**Cause.** `createEscrowHoldingAccount` is check-then-act; both replicas see "absent".

**Where.** `RevertPayApplication.createSystemAccount` → `AccountService.createEscrowHoldingAccount`.

**Detect.** One pod in `CrashLoopBackOff` with `duplicate key value violates unique constraint` for `accounts.account_number`.

**Current handling.** **Not handled.** One pod fails its `CommandLineRunner`, so the context fails and the pod restarts. Once the other pod has committed, the retry succeeds. In a rolling deploy this looks like a flaky startup.

**Production fix.** Migration-based seeding, or catch `DataIntegrityViolationException` and continue; plus a `readinessProbe` on `/actuator/health` that is currently **401 because it isn't in the `permitAll` list** (see Phase 13) — which means K8s would kill every pod anyway.

---

## Drill 15 — Someone registers as ADMIN

**Cause.** `RegisterRequest.role` is client-supplied and used verbatim.

**Where.** `AuthService.register` → `user.setRole(request.getRole())`.

**Detect.** `SELECT role, count(*) FROM users GROUP BY role` — more admins than you created. Also the registration UI *offers* the ADMIN radio button, so this may already be happening.

**Current handling.** **Nothing.** Immediately after registering, the attacker can call `POST /api/escrow/{disputeId}/resolve` and release or refund any escrow under review.

**Production fix.** Ignore client-supplied roles (default `BUYER`), and have admins provisioned by an existing admin or a migration. Add a test that asserts `POST /api/auth/register {"role":"ADMIN"}` yields a BUYER.

**This is the answer to "what's the most serious bug in your project?"** — have it ready, with the fix, and don't get defensive.

---

## Drill 16 — Someone moves money with `/api/auth/transfer`

**Cause.** `LedgerController.transfer` accepts two account numbers and an amount, with **no authorization check** beyond "is authenticated".

**Where.** `ledger/LedgerController` — mapped under `/api/auth/` (a namespace that looks public but isn't in the `permitAll` list, so it does require a token).

**Detect.** Ledger entries whose `reference_id` doesn't correspond to an escrow or an account provisioning. This is exactly what reconciliation would catch — and there is no reconciliation.

**Current handling.** **Nothing.** Any logged-in buyer can drain any account to any other account. The only guard is `calculateBalance` (can't go negative).

**Production fix.** Delete the endpoint. Internal money movement belongs behind a service, not an HTTP surface. If a transfer API is genuinely needed, it needs ownership checks on both accounts and an idempotency key.

---

## Drill 17 — Hikari pool exhaustion under load

**Cause.** `maximumPoolSize` unset (10). Long-held transactions: `LedgerService.transfer` holds two account row locks *plus* the connection while `calculateBalance` does a full table scan (no index on `account_id`). The scheduler also competes for connections, and `ESCROW_HOLDING` is a single hot row.

**Where.** Any money endpoint at concurrency.

**Detect.** `hikaricp_connections_pending > 0`, request latency climbing, then `Connection is not available, request timed out after 30000ms`.

**Current handling.** Nothing. No pool metrics exposed (`management.endpoints.web.exposure.include=health,info` — no `metrics`, no `prometheus`).

**Production fix.** Index `ledger_entry.account_id` (removes the scan inside the lock); set `maximumPoolSize` explicitly and size it against Postgres `max_connections`; expose `/actuator/prometheus`; bound the scheduler's batch size.

---

## A debugging playbook you can recite

When someone reports "the payment failed", work **outwards from the database**:

1. **Find the row.** `SELECT * FROM escrow_transaction WHERE id = ?` → status, version, timestamps.
2. **Find the history.** `SELECT * FROM escrow_status_log WHERE escrow_id = ? ORDER BY timestamp` → what actually happened and who did it (`actor_id` null = system).
3. **Find the money.** `SELECT * FROM ledger_entry WHERE reference_id = ? ORDER BY entry_id` → you need exactly one DEBIT + one CREDIT per movement, equal amounts, and one pair per state transition that moves money.
4. **Check the balances.** `SUM(credits) − SUM(debits)` per account; the global sum must be 0.
5. **Find the request.** Backend logs: `.filter(logger -> …)` — except the catch-all doesn't log, so absent logs *are* the finding. Frontend: Network tab → status code → compare against the status table in Phase 3.
6. **Reproduce the state.** Build the minimum rows that produce the status, then replay the endpoint with curl and the user's token.

Drill 5 of this playbook (step 3, the ledger pair) catches 80% of real payment bugs.

---

## Practice

1. For each drill, write the one SQL query that would *prove* the failure occurred.
2. Pick the three drills you'd fix first if you had one day. Justify with severity × effort.
3. Explain to a non-engineer why drill 8 (auto-release vs confirm) is *not* a money bug even though it shows an error.

**Next:** [[Phase 13 - Production Readiness and Tech Deep Dive]]
