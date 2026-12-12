# Phase 6 — Transactions, ACID, and Isolation

← [[Phase 5 - JPA and Hibernate]] | Next: [[Phase 7 - Concurrency and Locking]]

---

## 6.1 What a transaction actually is here

### A. Basic idea
A transaction is a group of statements that either all commit or all roll back. In Spring it is a *proxy* around a method that begins a JDBC transaction, binds a connection and an `EntityManager` to the thread, and commits or rolls back at the end.

### B. Why it exists
Money must move atomically. If the debit commits and the credit fails, cash disappears.

### C. Analogy
A bank transfer slip: the teller does not "halve" a transfer. Either both rows are written or the slip is torn up.

### D. Java foundation
`Connection.setAutoCommit(false)` … `commit()` / `rollback()`. Spring wraps this in an AOP advice.

### E. RevertPay implementation — the complete inventory

`@Transactional` appears in exactly these places:

| Class.method | Annotation | Why it matters |
|---|---|---|
| `EscrowService.autoReleaseEscrow` | `@Transactional` | money + state + log, atomic |
| `EscrowService.cancelTransaction` | `@Transactional` | state + log |
| `EscrowService.confirmTransaction` | `@Transactional` | state + log |
| `EscrowService.checkExpiry` | `@Transactional` | state + log |
| `EscrowService.fundTransaction` | `@Transactional` | **money + state + log** |
| `EscrowService.confirmEscrow` | `@Transactional` | **money + state + log** |
| `EscrowService.transactionRequest` | **NONE** | create path — no atomicity |
| `EscrowService.shipTransaction` | **NONE** | state + log across two autocommits |
| `LedgerService.transfer` | `@Transactional` | its own boundary **when called directly** |
| `DisputeService.Underreview` | `@Transactional` | dispute + transition + save |
| `DisputeService.respondToDispute` | `@Transactional` | single save |
| `DisputeService.resolveDispute` | `@Transactional` | transition + money |
| `PasswordResetService.requestPasswordReset` | `@Transactional` | token write + email |
| `PasswordResetService.resetPassword` | `@Transactional` | password + token |
| `EscrowEventConsumer.consume` | `@Transactional` | dedupe + audit |
| `OutboxPublisher.publishPendingEvents` | `@Transactional` | `SKIP LOCKED` + status update |
| `EscrowLedgerDetailsService.getDetails` | `@Transactional(readOnly = true)` | read model + lazy access |
| `AuthService.register` | **NONE** | user + account + funding — no atomicity |

### F. Execution trace — what the proxy actually does

```java
// What you write:
@Transactional
public EscrowInitiateResponse fundTransaction(Long id, String token) { ... }

// What Spring executes (CGLIB subclass, conceptually):
public EscrowInitiateResponse fundTransaction(Long id, String token) {
    TransactionStatus status = txManager.getTransaction(definition);
    try {
        EscrowInitiateResponse result = super.fundTransaction(id, token);  // your body
        txManager.commit(status);      // flush → UPDATEs → COMMIT
        return result;
    } catch (RuntimeException | Error e) {
        txManager.rollback(status);    // undo everything
        throw e;
    }
}
```
Key facts:
- The proxy is entered **only from outside the bean**. `EscrowScheduler` → `escrowService.autoReleaseEscrow(...)` crosses the proxy (separate beans). A call from `EscrowService.this.foo()` would **not**.
- The connection is bound to the **thread** (`TransactionSynchronizationManager`). Any repository call on that thread joins the same transaction via propagation `REQUIRED`.
- Default rollback rule: **RuntimeException and Error roll back; checked exceptions do not.** All of this app's exceptions are unchecked, so rollback works — accidentally but consistently.

### G. Alternatives
Programmatic `TransactionTemplate` (used in the tests!), `@Transactional` AOP, manual JDBC, `@Transactional` on the repository, saga/compensating transactions for cross-service flows.

### H. Trade-offs
The declarative proxy is invisible, which is both the point and the danger: **a self-invocation silently loses the transaction**. Programmatic templates are explicit but verbose. For money, explicit is often preferable.

### I. Failure scenario — the classic
```java
@Transactional
public void a() { b(); }        // self-invocation

@Transactional(propagation = REQUIRES_NEW)
public void b() { ... }         // annotation IGNORED
```
No proxy is involved in `this.b()`, so `b` runs in `a`'s transaction (or none). This is the #1 Spring transaction question, and this codebase is one refactor away from it: if someone moved the `ledgerService.transfer(...)` call into a private helper on `EscrowService` and annotated that helper, the annotation would do nothing.

### J/K. Interview
> **Q:** How does `@Transactional` work internally?
> **A:** `@EnableTransactionManagement` (auto-configured) registers an `InfrastructureAdvisorAutoProxyCreator` plus a `BeanFactoryTransactionAttributeSourceAdvisor`. Beans with `@Transactional` are wrapped in a proxy (JDK if an interface exists, CGLIB otherwise — `EscrowService` has no interface, so CGLIB). The `TransactionInterceptor` resolves the `TransactionAttribute` from the method/class annotation, gets a `PlatformTransactionManager` (`JpaTransactionManager` here), and surrounds the invocation with begin/commit/rollback. Rollback is triggered for `RuntimeException`/`Error` by default.

> **Follow-up:** *`EscrowService` has no interface. What proxy is used, and what breaks?*
> **A:** CGLIB subclass. `final` classes or `final` methods cannot be proxied — the transaction silently wouldn't apply. `EscrowService` is neither, so it's fine, but it's a rule to remember.

### L. Practice
Look at `EscrowScheduler`: it calls `escrowService.autoReleaseEscrow(id)` inside a `for` loop. Explain how many transactions run for 3 escrows, and what happens if escrow 2 throws.

---

## 6.2 Propagation — and where this repo could get it wrong

### A. Basic idea
Propagation defines what happens when a transactional method calls another transactional method: join the existing transaction (`REQUIRED`, default), always start a new one (`REQUIRES_NEW`), demand one (`MANDATORY`), forbid one (`NEVER`), etc.

### E. RevertPay implementation
**Every** `@Transactional` in the codebase uses the default `REQUIRED` — there is not a single explicit `propagation` attribute. That is the right default and it produces the correct behaviour here:

```
fundTransaction  (REQUIRED → opens TX-1)
  └─ ledgerService.transfer      (REQUIRED → joins TX-1)
       └─ doDebit / doCredit     (no annotation → joins TX-1)
  └─ transitionService.transition (no annotation → joins TX-1)
       └─ logService.logTransition (no annotation → joins TX-1)
```
**One transaction, one commit, one rollback boundary.** Debating `transfer` separately: `LedgerService.transfer` is annotated, but when called from `fundTransaction` it *joins* — so its annotation only matters when someone calls it directly (as `LedgerIntegrityTest` and `AccountService.createAccount` do).

If someone changed `transfer` to `REQUIRES_NEW`, a `fundTransaction` rollback would leave the money moved. That is the propagation bug to be able to describe.

### F. Execution trace — where `REQUIRED` saves you
`fundTransaction` debits the buyer, credits escrow, then `transitionService.transition` throws `InvalidTransitionException`. With `REQUIRED`: the whole thing rolls back, ledger entries vanish. With `REQUIRES_NEW` on `transfer`: the ledger inserts are already committed by the time the transition throws → **money moved, escrow still CREATED**. Unrecoverable without manual reconciliation.

### G/H. Alternatives & trade-offs
`REQUIRES_NEW` is for genuinely independent work — audit logging that must survive a rollback, or sending a notification. `NESTED` (savepoints) exists but is rarely worth it with JPA. The rule: **default to `REQUIRED`; use `REQUIRES_NEW` only for side effects you must keep even when the business operation fails** — and never for money movement that belongs to the same business fact.

### I. Failure scenario
`OutboxPublisher.publishPendingEvents` is `@Transactional` and calls `kafkaTemplate.send(...).get()` — a **blocking external call inside a transaction** that holds `FOR UPDATE SKIP LOCKED` row locks for the Kafka round trip. If Kafka is slow, the transaction is long, locks pile up, and the connection pool (10) is exhausted by a scheduled job. This is the textbook "don't do I/O inside a transaction" antipattern. Same shape as `PasswordResetService` sending email inside the transaction.

### J/K. Q. "You're sending an email and writing a row. One transaction?" A. "No — split them. Commit the row, then send the email after commit (`@TransactionalEventListener(AFTER_COMMIT)`) or via an outbox. Otherwise a slow SMTP server extends your transaction and holds row locks, and a rollback after the email sends leaves a link that points at nothing."

> **Follow-up:** *How do you test that rollback happens?* A. `LedgerServiceRollbackTest`: it runs `transfer` inside a `TransactionTemplate`, then throws, and asserts the ledger rows are gone. That's the right shape — you assert post-rollback state, not that an exception was thrown.

### L. Practice
`AuthService.register` has no annotation but calls `accountService.createAccount`, which calls `ledgerService.transfer` (annotated). Trace the transaction boundaries: how many transactions, and which rows survive the `Insufficient available balance` exception? (Answer: `save(user)` and `save(account)` are their own transactions and survive; the ledger inserts roll back.)

---

## 6.3 ACID, concretely, against this schema

| Property | Meaning | Where RevertPay gets it | Where it doesn't |
|---|---|---|---|
| **Atomicity** | all-or-nothing | `@Transactional` on `fundTransaction`/`confirmEscrow`/`resolveDispute` — money + status + log commit together | `register` and `shipTransaction` have no boundary |
| **Consistency** | invariants hold before and after | state machine + `LedgerService` guards + UNIQUE constraints | `ledger_entry.amount`/`type` nullable in DDL; no CHECK; `owner_id` has no FK |
| **Isolation** | concurrent transactions don't see each other's partial work | Postgres default `READ COMMITTED` + explicit row locks | derived balance read without a serializable guarantee on *other* rows |
| **Durability** | committed = survives crash | Postgres WAL, `synchronous_commit=on` (default) | the app's `@PrePersist` timestamps are app-clock, so ordering across replicas isn't guaranteed |

### Postgres default isolation — and why it matters for the balance check

RevertPay never sets an isolation level, so every transaction runs at **`READ COMMITTED`**. Under `READ COMMITTED`:
- A `SELECT` sees only committed rows as of the *statement* start.
- Two concurrent `SELECT SUM(...)` for the same account can see the same total — so the balance check alone does **not** prevent double spending.

That is exactly why `LedgerService.transfer` takes `SELECT … FOR UPDATE` on the account rows *before* computing the balance:
```java
Account first  = accountRepository.findByIdForUpdate(firstId).orElseThrow(...);
Account second = accountRepository.findByIdForUpdate(secondId).orElseThrow(...);
BigDecimal balance = ledgerEntryRepository.calculateBalance(lockedSource.getId());
if (balance.compareTo(amount) < 0) throw new IllegalArgumentException("Insufficient available balance");
```
The lock makes the read-sum-write sequence exclusive per account pair. **This is the correct pattern and the most important thing in the file.** The `firstId < secondId` ordering prevents the ABBA deadlock.

**But note the subtlety:** the lock is on the `accounts` row; the sum is over `ledger_entry` rows. That works because every writer must take the account lock first. If anyone ever writes a `ledger_entry` without going through `transfer`, the lock guarantees nothing. Convention, not constraint.

### Dirty reads / non-repeatable reads / phantom reads

| Anomaly | Possible here? |
|---|---|
| **Dirty read** (uncommitted data) | **No** — Postgres never allows dirty reads, even at `READ UNCOMMITTED`. |
| **Non-repeatable read** (same row, different value, same tx) | **Yes** at `READ COMMITTED` — but every money path holds `FOR UPDATE`, which pins the row. Read-only paths (`getDetails`) can see a status change mid-request. |
| **Phantom read** (new rows matching a predicate) | **Yes** — and it's harmless here: a new escrow appearing mid-list is exactly what a list endpoint should allow. It would be fatal for `SELECT … WHERE status='SHIPPED'` in the scheduler *if* the scheduler didn't re-check under lock. It does. |
| **Lost update** | Prevented by `@Version` (optimistic) and `FOR UPDATE` (pessimistic). |

### I. Failure scenario
Buyer has exactly ₹5000. Two requests, ₹5000 each, to two *different* sellers, arrive simultaneously.
```
T1: lock account(buyer) … succeeds
T2: lock account(buyer) … blocks
T1: balance=5000 → ok → debit → credit escrow → commit → unlock
T2: lock acquired → balance now 0 → 0 < 5000 → IllegalArgumentException("Insufficient available balance") → rollback
```
Correct. Remove the lock (pretend `transfer` used `findById`) and both read 5000, both debit, balance becomes −5000. **That single line is the whole double-spend defence.** Practice explaining it exactly like this.

### J/K. Q. "What isolation level do you run at, and is it enough?" A. "Postgres default `READ COMMITTED`, not overridden. For the balance check it isn't sufficient on its own — two transactions can read the same sum — so I rely on `SELECT … FOR UPDATE` on the account rows to serialise the read-check-write. That's optimistic-by-default with pessimistic locking only in the critical section, which is the right cost/benefit: no global serialisation, full safety on the accounts involved."

> **Follow-up:** *When would you use `SERIALIZABLE`?* A. "For invariants that span many rows and can't be pinned with row locks — e.g. 'total escrow exposure must not exceed X' — where a phantom insert could break the invariant. Postgres `SERIALIZABLE` (SSI) detects such conflicts and aborts one transaction, which means I'd need retry logic."

### L. Practice
Write the exact interleaving that produces a negative balance if `findByIdForUpdate` were replaced with `findById` in `LedgerService.transfer`. Use T1/T2 rows with timestamps.

---

## 6.4 Read-only transactions and why `getDetails` needs one

`EscrowLedgerDetailsService.getDetails` is `@Transactional(readOnly = true)`.

Two effects:
1. `Hibernate` sets `FlushMode.MANUAL` → no dirty checking flushes; cheaper.
2. `Hikari`/PG may use a read-only connection, and some drivers reject writes.

**The real reason it's there:** the method walks lazy/eager associations (`dispute.getTransaction()`, `entry.getAccount()`, `escrow.getBuyer()`) and builds the record tree. Without an open transaction (`open-in-view` is true, so it would *usually* still work), a detached proxy would throw `LazyInitializationException`. The annotation is a correctness guard, not a micro-optimisation.

**Interview point:** `readOnly=true` is a *hint*, not an enforcement. It does not prevent writes — a `save()` inside it would still execute.

---

## 6.5 The missing transactions — a ranked list

| # | Method | What can go wrong | Severity |
|---|---|---|---|
| 1 | `AuthService.register` | user + account + ledger in 3 separate transactions; failure leaves an orphan user who can never register again | **High** |
| 2 | `EscrowService.transactionRequest` | no atomicity for idempotency read-then-write; check-then-act race → unique violation → 500 | **High** |
| 3 | `EscrowService.shipTransaction` | `escrow_status_log` commit can survive a failed status update | Medium |
| 4 | `AccountService.createEscrowHoldingAccount` | check-then-insert race across replicas | Medium |
| 5 | `DisputeService.Underreview` — actually annotated ✅ | — | — |
| 6 | `AccountController.saveAccount` | creates an account with no validation and no transaction, and **skips the ₹5000 funding** that `register` does (different path, different behaviour) | Medium |

### I. Failure scenario for #2 (the best interview story)
Two identical `POST /api/escrow/initiate` requests with the same `Idempotency-Key` arrive within 5 ms (a client retry on timeout).
```
T1: findByIdempotencyKey("k1") → empty
T2: findByIdempotencyKey("k1") → empty        (T1 hasn't committed)
T1: INSERT escrow (idempotency_key='k1') → OK
T2: INSERT escrow (idempotency_key='k1') → DataIntegrityViolationException → 500
```
The unique constraint saved the data; the client got a 500 instead of a replay. And since there's no transaction, if the second request had instead failed *earlier* (e.g. seller lookup), nothing would have rolled back anyway.

**The fix:** `@Transactional` + `try { saveAndFlush } catch (DataIntegrityViolationException e) { re-read by key and return the existing response }`. `saveAndFlush` is essential — without the flush, the constraint violation surfaces at commit, outside your try/catch.

### J/K. Q. "How do you make an idempotent create atomic?" A. "Unique constraint on the key, do the insert, and let the database be the arbiter. Catch the violation and re-read the winner's row to return the same response. Wrap in a transaction and use `saveAndFlush` so the violation happens inside your try block. The constraint is the only thing that's actually atomic."

---

## Phase 6 completion checklist

- [ ] I can draw the proxy begin/commit/rollback flow for `fundTransaction`.
- [ ] I can explain why self-invocation loses `@Transactional`.
- [ ] I can list the 6 `@Transactional` methods in `EscrowService` and the 2 that are missing.
- [ ] I can explain what breaks if `LedgerService.transfer` were `REQUIRES_NEW`.
- [ ] I can explain why `READ COMMITTED` is insufficient for the balance check and how the row lock fixes it.
- [ ] I can describe a dirty/non-repeatable/phantom read in this schema.
- [ ] I can explain `readOnly=true` on `getDetails`.
- [ ] I can trace the concurrent-`initiate` race and the `saveAndFlush` fix.

**Next:** [[Phase 7 - Concurrency and Locking]]
