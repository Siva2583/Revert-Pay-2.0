# Phase 5 — JPA, Hibernate, and the Database Schema

← [[Phase 4 - Auth and Security]] | Next: [[Phase 6 - Transactions and ACID]]

---

## 5.1 The schema (derived from the entity mappings)

There is **no migration file** anywhere in the repo. The schema below is what Hibernate's `ddl-auto=update` generates from the `@Entity` classes. Every table, column, and constraint here is verified against the annotations.

### ER diagram

```mermaid
erDiagram
    users ||--o{ escrow_transaction : "buyer_id"
    users ||--o{ escrow_transaction : "seller_id"
    users ||--o{ accounts : "owner_id (no FK, polymorphic)"
    users ||--o{ password_reset_tokens : "user_id"
    accounts ||--o{ ledger_entry : "account_id"
    escrow_transaction ||--o{ escrow_status_log : "escrow_id"
    escrow_transaction ||--o{ dispute : "escrow_id"
    escrow_transaction ||--o{ ledger_entry : "reference_id (no FK)"
    outbox_event }o--|| escrow_transaction : "aggregate_id (no FK)"

    users {
        bigint id PK
        varchar name "not null"
        varchar email "not null UNIQUE"
        varchar password "not null (hash)"
        varchar role "not null (BUYER|SELLER|ADMIN)"
    }
    accounts {
        bigint id PK
        varchar owner_type "not null (USER|SYSTEM)"
        bigint owner_id "not null, NO FK"
        varchar account_number "not null UNIQUE"
        timestamp created_at "not null"
    }
    escrow_transaction {
        bigint id PK
        bigint buyer_id FK "not null"
        bigint seller_id FK "not null"
        varchar item_name
        numeric amount "not null"
        varchar status "not null"
        timestamp created_at "not null"
        timestamp shipped_at
        timestamp auto_release_at
        timestamp resolved_at
        varchar resolution
        varchar idempotency_key "not null UNIQUE"
        varchar request_hash
        bigint version "optimistic lock"
        timestamp confirmation_deadline
    }
    ledger_entry {
        bigint entry_id PK
        bigint account_id FK "nullable in DDL!"
        varchar type "not null (DEBIT|CREDIT) per Lombok only"
        numeric amount "not null per Lombok only"
        timestamp created_at
        bigint reference_id "not null-by-default 0"
    }
    escrow_status_log {
        bigint id PK
        bigint escrow_id FK "not null"
        varchar from_status "not null"
        varchar to_status "not null"
        bigint actor_id "nullable (NULL for system actions)"
        varchar reason
        timestamp timestamp "not null"
    }
    dispute {
        bigint id PK
        bigint escrow_id FK "not null"
        varchar reason "not null"
        varchar description "not null"
        timestamp created_at "not null"
        varchar status "not null"
        timestamp resolved_at
        varchar seller_response
        timestamp responded_at
    }
    password_reset_tokens {
        bigint id PK
        bigint user_id FK "not null"
        varchar token_hash "not null UNIQUE, length 64"
        timestamp expires_at "not null"
        boolean used "not null"
    }
    outbox_event {
        uuid id PK
        varchar aggregate_id "not null"
        varchar event_type "not null"
        text payload "not null"
        varchar status "not null default PENDING"
        timestamp created_at "not null"
        timestamp published_at
    }
    processed_event {
        uuid event_id PK
        timestamp processed_at "not null"
    }
    audit_log {
        uuid id PK
        uuid event_id "not null"
        varchar event_type "not null"
        varchar aggregate_id "not null"
        timestamp recorded_at "not null"
    }
```

### Table-by-table notes an interviewer will probe

**`users`**
- `email` UNIQUE — enforced by DB, but `AuthService.register` does a check-then-insert (`existsByEmail` first), which is a race: two concurrent registrations both see `false` and one hits `DataIntegrityViolationException` → 500.
- `password` is `@JsonIgnore`d. That annotation is the *only* thing stopping hash leakage because the entity is also used as an API response (`EscrowTransaction.buyer`).
- No `created_at`, no `updated_at`, no `enabled`/`locked` flags, no `token_version` (so JWT revocation is impossible).

**`accounts`**
- `owner_id` is a `Long` with **no foreign key**. It is a *polymorphic* owner: `ownerType=USER` → `users.id`; `ownerType=SYSTEM` → a sentinel `0`. The DB cannot enforce integrity, so an account can point at a deleted user.
- `account_number` UNIQUE — this is the real business key; `ESCROW_HOLDING` is a magic string used in five different classes (`AccountService`, `EscrowService` ×3, `DisputeService`, `AdminLedgerController`). A constant, not a magic string, is the obvious refactor.
- **Balance is not a column.** This is the single most important schema decision in the app (see 5.4).

**`escrow_transaction`**
- `idempotency_key` is `nullable=false, unique=true` → every escrow must carry one. Because `transactionRequest` has no transaction and no retry, duplicate-key races surface as 500.
- `version` is the `@Version` column. `BIGINT`, managed by Hibernate.
- `confirmation_deadline` (40 s window) and `auto_release_at` (5 min after ship) are the two time-boxes. Both are *business rules encoded as data*. Note 40 seconds and 5 minutes are demo-scale values (a real escrow is days) — say so before an interviewer does.
- `resolution` is a free-text `String` while `resolvedAt` is set by nothing — `DisputeService.resolveDispute` transitions the escrow and moves money but **never sets `resolvedAt` or `resolution`**. So `EscrowLedgerDetailsResponse.resolvedAt`/`resolution` are always `null`, and `TransactionDetailsModal` renders "—". Dead columns.
- No index on `status`, `auto_release_at`, `buyer_id`, or `seller_id` except whatever Hibernate creates for FKs (Postgres does **not** auto-index FK columns). The scheduler's `WHERE status=? AND auto_release_at<=?` is a **sequential scan every 5 seconds**.

**`ledger_entry`**
- **Append-only by convention.** No `UPDATE`/`DELETE` path exists in the code. That is what makes the ledger trustworthy.
- `amount` and `type` are `@NonNull` **only in Lombok** — the DDL columns are **nullable** because there is no `@Column(nullable=false)`. The DB would accept a null amount.
- `reference_id` is a plain `long` (primitive) → defaults to `0` if unset, so "no reference" and "reference 0" are indistinguishable. It points at `escrow_transaction.id` but has **no FK**, and `AccountService.createAccount` passes `savedAccount.getId()` (an *account* id) as the reference — so `reference_id` sometimes means escrow, sometimes means account. `LedgerTable.jsx` uses it to fetch `/api/escrow/{reference_id}/ledger-details`, which therefore returns 404/500 for the initial-funding entries. **Real bug**, visible in the UI as an error modal.
- `created_at` set by `@PrePersist` — application-side clock, not DB clock. Two app replicas with clock skew produce an out-of-order timeline.

**`escrow_status_log`**
- The audit trail. Written by `EscrowStatusLogService.logTransition`, called only from `EscrowTransitionService.transition`. That is good discipline: **one writer**.
- `actor_id` is nullable and set to `null` for system actions (`autoReleaseEscrow`, `checkExpiry`) — a deliberate "system actor" convention.
- No index on `escrow_id` → every timeline read scans. There is a derived query `findByEscrowTransaction_IdOrderByTimestampAsc`.

**`dispute`**
- One dispute per escrow is *assumed* by `DisputeRepository.findByTransactionId` returning `Optional`. But the schema allows many: `escrow_id` has no unique constraint. A second `raiseDispute` on an escrow in `UNDER_REVIEW` is blocked by the status check — but only while the status is `UNDER_REVIEW`. After a refund/release the transition table blocks re-review, so the invariant holds by state machine, not by constraint. Fragile.
- `description` is `nullable=false` but `raiseDispute` has no `@Valid` → a null description reaches the DB → `DataIntegrityViolationException` → 500 (see Phase 3).

**`password_reset_tokens`**
- `token_hash` UNIQUE, length 64 (hex SHA-256 — exactly right).
- `expires_at` is `Instant` (UTC) while everything else uses `LocalDateTime`. **Inconsistent time types in one schema.** Mixing is a classic source of timezone bugs; `LocalDateTime` has no zone, `Instant` is UTC.

**`outbox_event` / `processed_event` / `audit_log`**
- Written by nothing (`outbox_event`), read by nothing (`audit_log` is only written by `EscrowEventConsumer`, which only runs if something publishes to Kafka, which never happens).
- `processed_event.event_id` is the PK → dedupe by primary key. Correct design, unused.

### Missing indexes (concrete list)
```sql
CREATE INDEX idx_escrow_status_autorelease ON escrow_transaction (status, auto_release_at);
CREATE INDEX idx_escrow_buyer  ON escrow_transaction (buyer_id);
CREATE INDEX idx_escrow_seller ON escrow_transaction (seller_id);
CREATE INDEX idx_statuslog_escrow ON escrow_status_log (escrow_id, timestamp);
CREATE INDEX idx_ledger_account ON ledger_entry (account_id);
CREATE INDEX idx_ledger_reference ON ledger_entry (reference_id);
```
Every list endpoint and both schedulers would benefit. Postgres indexes PKs and UNIQUEs automatically; **foreign keys are not indexed** — a common misconception.

### Missing constraints
```sql
ALTER TABLE ledger_entry ADD CONSTRAINT chk_amount_positive CHECK (amount > 0);
ALTER TABLE ledger_entry ALTER COLUMN amount SET NOT NULL;
ALTER TABLE ledger_entry ALTER COLUMN type SET NOT NULL;
ALTER TABLE dispute ADD CONSTRAINT uq_dispute_escrow UNIQUE (escrow_id);
ALTER TABLE accounts ADD CONSTRAINT chk_owner CHECK (owner_type <> 'SYSTEM' OR owner_id = 0);
```
The first one is the important one: today the only thing preventing a negative ledger amount is the Java guard in `LedgerService.transfer`.

### A–L on schema design

**A/B/C.** A relational schema exists to enforce invariants the application can forget. Analogy: the ledger table is a *journal* you never erase; the balance is a *calculation* you always re-derive, like adding up a bank statement rather than trusting a margin note.

**D.** You know `CREATE TABLE` and `FOREIGN KEY`; the new part is that Hibernate generates the DDL from annotations, so **the annotations are the schema** — which is exactly why `@Column(nullable=false)` omissions silently weaken the database.

**G. Alternatives.** Hand-written SQL migrations (Flyway/Liquibase) — the production answer. `ddl-auto=validate` + migrations — the safe pairing. Event-store schema for the ledger.

**H. Trade-offs.** `ddl-auto=update` is fast for a portfolio and catastrophic for money: it never drops columns, can't express data migrations, has no history, and differs per Hibernate version. The honest position: "I'd move to Flyway with `ddl-auto=validate` before handling a real rupee."

**I. Failure scenario.** Rename a field in Java; `update` **adds** a new column and leaves the old one with the data. Now two columns, one stale, and no error. Interviewers love this one.

**J/K. Q.** "Where's your schema documented?" A. "Nowhere in the repo — it exists only as Hibernate's output. That is a defect: I'd add `V1__init.sql` with Flyway and set `ddl-auto=validate` so the schema is reviewable in a PR and drift fails the build."

**L. Practice.** Write the Flyway `V1__init.sql` for the five core tables with the constraints above. Expect ~60 lines.

---

## 5.2 Entity lifecycle — the four states

### A. Basic idea
A JPA entity is `transient` (new), `managed` (attached to a persistence context), `detached` (was managed, context closed), or `removed`.

### B. Why it exists
Dirty checking only works for managed entities: Hibernate compares the entity's fields to the snapshot it took at load time and issues `UPDATE` at flush.

### C. Analogy
A library book on the shelf (transient), checked out and tracked (managed), returned (detached), withdrawn (removed).

### E. RevertPay implementation

```java
EscrowTransaction tx = escrowRepository.findByIdForUpdate(id).orElseThrow(...); // MANAGED
tx.setStatus(EscrowStatus.RELEASED);                                            // dirty
// no save() call needed — flush issues the UPDATE
```
`EscrowService.autoReleaseEscrow` **does** call `escrowRepository.save(transaction)`. On a managed entity, `save` is `merge`-ish: it returns the same instance and the `UPDATE` happens at flush. It's redundant but harmless.

`EscrowService.confirmEscrow` also calls `save` on a managed entity. Same story.

Where it *matters*:
- `EscrowScheduler.autoReleaseEscrows` loads `List<EscrowTransaction>` in a **scheduler thread with no transaction**. Those entities are detached (each derived query is its own short transaction). It only uses `transaction.getId()`, so it's safe. If it read `transaction.getBuyer().getName()`, that would be `LazyInitializationException`... except `@ManyToOne` defaults to EAGER, so it would silently trigger extra queries instead. **EAGER masks the bug.**
- `DisputeService.Underreview` loads the escrow with plain `findById`, mutates it through `transitionService`, then calls `escrowRepository.save(transaction)` — redundant but explicit. The `dispute` is a fresh entity → `persist`.

**`@PrePersist` hooks** (`LedgerEntry.prePersist`, `Account.prePersist`) set `createdAt` at flush time. Subtlety: if you insert two entries in the same flush, they can share a timestamp — fine here, but a "strictly increasing ledger time" requirement would break.

**`@Version`** is also managed by the lifecycle: on `UPDATE`, Hibernate adds `WHERE id=? AND version=?` and increments. A `StaleObjectStateException`/`OptimisticLockException` means someone else won.

### F. Execution trace
```
@Transactional fundTransaction
  findById(5)            → SELECT → entity becomes MANAGED, snapshot taken
  transfer(...)          → INSERTs (ledger entries are transient → become managed)
  transition(...)        → setStatus(FUNDED) → dirty, nothing sent yet
  save(tx)               → no-op-ish (already managed)
  [proxy commit]         → flush:
                             UPDATE escrow_transaction
                               SET status='FUNDED', version=1
                               WHERE id=5 AND version=0
                             UPDATE ledger_entry … (none, inserts already flushed)
                           commit → entity becomes DETACHED
```

### G. Alternatives
`EntityManager.persist/merge` directly; JDBC with no lifecycle at all; Spring Data's `save` semantics.

### H. Trade-offs
Dirty checking gives you free updates and free optimistic locking, at the cost of surprise `UPDATE`s (a getter that lazily loads, an `equals` over associations, an accidental mutation in a controller). `save()` on a managed entity is a no-op, which misleads readers into thinking persistence is explicit here.

### I. Failure scenario
`@Transactional` on `confirmEscrow` → inside, `escrowRepository.save(transaction)` → then `ledgerService.transfer` throws "Insufficient available balance". Everything rolls back — including the already-flushed inserts. **Correct.** Now the contrast: `shipTransaction` has **no** `@Transactional`, so `transitionService.logTransition` (which calls `logRepository.save`) commits on its own, then the subsequent `escrowRepository.save` commits on its own. Two separate transactions for one logical operation. If the second fails, the log says "SHIPPED" and the escrow says "FUNDED".

### J/K. Q. "Does `save()` always issue an UPDATE?" A. "No. `SimpleJpaRepository.save` checks `isNew` (id == null) → `persist`, else `merge`. For a managed entity `merge` returns the same instance and the SQL is deferred to flush — and if nothing is dirty, no SQL at all. So `save()` on a managed, unchanged entity is a no-op, and `save()` on a *detached* entity issues a `SELECT` (merge) then an `UPDATE`."

**L. Practice.** In `EscrowService`, find every `save()` call on an entity that was just loaded in the same method. Count how many are redundant. (Answer: at least 4.)

---

## 5.3 `@ManyToOne`, EAGER vs LAZY, and the N+1 problem

### A. Basic idea
`@ManyToOne` maps a foreign key. The `fetch` strategy decides whether the target is loaded now (`EAGER`) or on first access (`LAZY`).

### B. Why it exists
Loading the whole object graph eagerly is wasteful; loading nothing is useless. The default is a compromise — and JPA's default for `@ManyToOne` is **EAGER**, which surprises almost everyone.

### C. Analogy
EAGER: when you order a laptop, they also ship the charger, the manual, and a spare battery. LAZY: the charger comes when you ask for it.

### E. RevertPay implementation — verified fetch behaviour

```java
// EscrowTransaction
@ManyToOne @JoinColumn(name="buyer_id", nullable=false)  private User buyer;   // EAGER (default)
@ManyToOne @JoinColumn(name="seller_id", nullable=false) private User seller;  // EAGER (default)

// Dispute
@ManyToOne @JoinColumn(name="escrow_id", nullable=false) private EscrowTransaction transaction; // EAGER

// EscrowStatusLog
@ManyToOne @JoinColumn(name="escrow_id", nullable=false) private EscrowTransaction escrowTransaction; // EAGER

// LedgerEntry
@ManyToOne private Account account; // EAGER

// PasswordResetToken  ← the ONLY explicit LAZY
@ManyToOne(fetch = FetchType.LAZY, optional = false)
@JoinColumn(name="user_id", nullable=false) private User user;
```

**Consequence 1 — N+1 everywhere it hurts:**
`GET /api/escrow/buyer` → `escrowRepository.findByBuyerId(id)` → Hibernate must populate `buyer` and `seller` eagerly. Depending on the join it chooses, that is 1 query + 2 per row, or 1 query + 1 per row. With 50 escrows: **51–101 queries** for one API call. And because the controller serializes the entity, the *serializer* also touches both associations.

**Consequence 2 — a lazily-guarded secret.** `User.password` is `@JsonIgnore`, which becomes load-bearing because escrow responses include `User` objects.

**Consequence 3 — no `mappedBy` / no `@OneToMany` anywhere.** There is **no bidirectional collection** in this codebase. `User` has no `List<EscrowTransaction>`. That is actually why the N+1 is bounded: there are no collection fetches to explode. The flip side: every list view goes back to the repository.

**Consequence 4 — `EscrowStatusLog.escrowTransaction` is EAGER**, so `findByEscrowTransaction_IdOrderByTimestampAsc(escrowId)` loads each log row *and* its escrow *and* that escrow's buyer and seller. For the timeline in `EscrowLedgerDetailsService.getDetails`, that is a chain of eager loads on every status event.

### F. Execution trace
```
GET /api/escrow/buyer (buyer id 7)
  SELECT * FROM escrow_transaction WHERE buyer_id = 7               ← 1 query, N rows
  for each row: SELECT * FROM users WHERE id = buyer_id            ← N queries
                SELECT * FROM users WHERE id = seller_id           ← N queries
  (Hibernate may batch these only if hibernate.default_batch_fetch_size is set — it is not)
```

### G. Alternatives
`FetchType.LAZY` + `@EntityGraph`/`JOIN FETCH` on the queries that need it; DTO projections; `hibernate.default_batch_fetch_size`; two-step "load ids then load in one `IN` query"; Spring Data projections.

### H. Trade-offs
LAZY everywhere + explicit joins is the professional default (it makes cost visible). EAGER everywhere "just works" until your data grows. With 3 test escrows, EAGER is invisible; with 3000 it's a 10-second response.

### I. Failure scenario
Open `EscrowLedgerDetailsService` outside a transaction: `transaction.getBuyer()` on a `Dispute`'s EAGER `transaction` is fine, but switch that to LAZY and the read-model service would throw `LazyInitializationException: could not initialize proxy - no Session` on the `findById` path. That's exactly the class of bug `@Transactional(readOnly=true)` on `getDetails` is preventing.

### J/K. Q. "How would you fix the N+1 on the escrow list?" A. "Two options. Cheapest: `@EntityGraph(attributePaths = {"buyer","seller"})` on `findByBuyerId`, which turns it into one `LEFT JOIN FETCH`. Better: return a projection `interface EscrowSummary { Long getId(); String getStatus(); BigDecimal getAmount(); String getItemName(); String getSellerName(); }` — a `@Query` projecting `e.seller.name AS sellerName`, so the query fetches exactly what the UI renders and the endpoint stops leaking entities. The projection also removes the `User` serialization risk."

> **Follow-up:** *Why is `@ManyToOne` EAGER by default when every guide says prefer LAZY?*
> **A:** Historical: single-ended associations were assumed cheap (one row by PK). In practice, "one row" × N parents is an N+1. The JPA spec keeps the default for compatibility; Hibernate's own docs recommend `LAZY` + explicit fetching.

**L. Practice.** Count the exact number of SQL statements for `GET /api/escrow/seller` with 3 escrows (assume no batching and no join reuse). Then count for `GET /api/escrow/{id}/ledger-details` with a 5-event timeline.

---

## 5.4 Derived queries, JPQL, and the balance aggregate

### A. Basic idea
Spring Data parses method names into queries. `@Query` lets you write JPQL (entity-oriented SQL) by hand.

### E. RevertPay implementation — every repository method, explained

`EscrowRepository`:
| Method | Kind | Generated/JPQL |
|---|---|---|
| `findByIdempotencyKey(String)` | derived | `where e.idempotencyKey = ?1` → `Optional` |
| `findByStatusAndAutoReleaseAtLessThanEqual(status, time)` | derived | `where e.status=?1 and e.autoReleaseAt <= ?2` → `List` |
| `findByBuyerId(Long)` | derived | `where e.buyer.id = ?1` (property path traversal!) |
| `findBySellerId(Long)` | derived | same |
| `findById(long)` | **declared override** | returns raw entity, shadowing `Optional<T> findById(ID)` |
| `findByStatus(status)` | derived | `where e.status=?1` |
| `findByIdForUpdate(Long)` | explicit `@Query` + `@Lock(PESSIMISTIC_WRITE)` | `SELECT e FROM EscrowTransaction e WHERE e.id=:id` → `SELECT … FOR UPDATE` |

`AccountRepository`: `findByAccountNumber` (derived, `Optional`), `existsByAccountNumber` (derived, `boolean`), `findByIdForUpdate` (`@Lock`).

`LedgerEntryRepository`:
```java
List<LedgerEntry> findByAccountId(Long id);
@Query("SELECT le FROM LedgerEntry le WHERE le.reference_id = :referenceId ORDER BY le.createdAt ASC")
List<LedgerEntry> findByReferenceIdOrderByCreatedAtAsc(@Param("referenceId") long referenceId);

@Query("""
  SELECT COALESCE(SUM(CASE WHEN le.type = com.revertpay.ledger.Type.CREDIT
                           THEN le.amount ELSE -le.amount END), 0)
  FROM LedgerEntry le WHERE le.account.id = :accountId
""")
BigDecimal calculateBalance(@Param("accountId") Long accountId);
```
Note `le.reference_id` (field name) instead of `le.referenceId` — JPQL must use the *field* name, and this class uses a snake_case field, so the query looks like SQL but is not. Also `com.revertpay.ledger.Type.CREDIT` is a fully-qualified enum literal in JPQL — valid, verbose, and it hard-codes the package into a query string.

`PasswordResetTokenRepository`:
```java
Optional<PasswordResetToken> findByTokenHash(String tokenHash);

@Modifying
@Query("UPDATE PasswordResetToken t SET t.used = true WHERE t.user.id = :userId AND t.used = false")
int invalidateUnusedTokensForUser(@Param("userId") Long userId);
```
`@Modifying` is required for `UPDATE`/`DELETE`; without `clearAutomatically`/`flushAutomatically` the persistence context can go stale (a real bug risk for `resetPassword`, which does both the bulk update and per-entity saves).

`OutboxEventRepository` — the one native query:
```java
@Query(value = "SELECT * FROM outbox_event WHERE status='PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED",
       nativeQuery = true)
List<OutboxEvent> findPendingForUpdateSkipLocked();
```
`FOR UPDATE SKIP LOCKED` is the correct multi-worker queue pattern — worker A locks rows 1-50, worker B skips them and takes 51-100. **But nothing writes `outbox_event` rows**, so it always returns empty. It is correct code for a feature that doesn't exist yet.

### F. Execution trace of `calculateBalance`
`LedgerService.transfer` → `calculateBalance(sourceId)` →
```sql
select coalesce(sum(case when le1_0.type='CREDIT' then le1_0.amount else -le1_0.amount end), 0)
from ledger_entry le1_0 where le1_0.account_id=?
```
One row, one `BigDecimal`. On an account with 100k entries this is a full scan of `account_id` (unindexed!) × 100k rows, per transfer. With the index from 5.1 it's an index scan; with millions of entries you'd want a materialised `balance` column updated in the same transaction as the entry, with a periodic reconciliation job — the classic ledger trade-off (derive vs cache).

### G/H. Alternatives & trade-offs
Derived queries: zero code, zero control, name-coupled to properties. JPQL: readable, portable, checked at startup. Native SQL: full power, no portability, no compile check. **For money, an index + derived balance is right until proven slow; then add a cached balance with a reconciliation invariant** (`sum(entries) == cached_balance`) that a nightly job asserts.

### I. Failure scenario
Rename `LedgerEntry.reference_id` to `referenceId` (the Java convention) and the JPQL `le.reference_id` breaks at **startup** — good, loud failure. Rename `EscrowTransaction.buyer` and `findByBuyerId` breaks at startup too. But rename a *DTO* field and nothing fails, because the query doesn't reference it. This is why "derived queries fail fast" is a genuine advantage.

### J/K. Q. "Show me one non-obvious SQL statement in your project and explain it." A. The balance aggregate: `COALESCE(SUM(CASE WHEN type='CREDIT' THEN amount ELSE -amount END), 0)`. It encodes the entire double-entry model in one expression: a balance is credits minus debits; `COALESCE` handles the empty account (SUM of zero rows is NULL); because every `transfer` writes exactly one debit and one credit of equal amount, the sum across all accounts is always zero — which is the invariant an auditor checks.

> **Follow-up:** *How would you prove the ledger balances globally?* A. `SELECT SUM(CASE WHEN type='CREDIT' THEN amount ELSE -amount END) FROM ledger_entry` must be `0`. Add that as an assertion in a nightly job and as a test (`LedgerIntegrityTest` already does the per-transfer version).

### L. Practice
Write a `@Query` that returns the global ledger sum. Then write one that returns, per account, the balance — and explain why `GROUP BY` + a `Map` result is needed instead of `BigDecimal`.

---

## 5.5 Cascade and orphan removal — deliberately absent

There is **no `cascade` and no `orphanRemoval` anywhere** in the codebase. Every relation is single-ended `@ManyToOne` with no inverse. Consequences:

- Saving an `EscrowTransaction` never saves its `User`s (correct — you don't want that).
- Deleting an escrow leaves `escrow_status_log`, `dispute`, and `ledger_entry` rows pointing at it — actually **desirable** for a ledger (immutable history) and **dangerous** for referential integrity. Since `ledger_entry.reference_id` has no FK, nothing prevents orphans.
- There is no delete endpoint for anything, so the issue is latent.

**Interview framing:** "No cascades is a deliberate choice for financial data — a ledger entry must never be deleted because its parent was. The gap is that I rely on *convention* rather than FK constraints; `ON DELETE RESTRICT` on `ledger_entry.account_id` and an explicit no-delete policy on `escrow_transaction` would make that enforceable."

---

## 5.6 Connection pooling and Hibernate internals you should be able to name

- **HikariCP** is the auto-configured pool (`spring-boot-starter-data-jpa` → Hikari). Default `maximumPoolSize=10`. Nothing in `application.properties` overrides it — so 2 K8s replicas × 10 = 20 connections, and Postgres default `max_connections=100`. Fine now, worth knowing the arithmetic.
- **`spring.jpa.open-in-view`** defaults to **true** and is not disabled here. That means the Hibernate `Session` stays open for the whole request, so lazy loading works in the view layer (Jackson serialization) — which is exactly why the N+1 hides: the serializer triggers lazy/eager loads *after* the service returns. The standard production advice is `spring.jpa.open-in-view=false`, which would immediately expose every lazy access that only worked by accident.
- **`spring.jpa.show-sql=false`** — good; but there is no SQL logging config, so you can't see queries. For debugging you'd want `logging.level.org.hibernate.SQL=DEBUG` in a dev profile.
- **First-level cache** (persistence context) is per transaction: `findById(5)` twice in one transaction = one SQL. **Second-level cache** is not configured (no `@Cacheable`, no `hibernate.cache.use_second_level_cache`).
- **Flush timing**: `AUTO` — flush before a query that could be affected, and at commit.

---

## Phase 5 completion checklist

- [ ] I can draw the 10-table schema from memory, including which columns are NOT NULL and UNIQUE.
- [ ] I can explain why `accounts.owner_id` has no FK and what that costs.
- [ ] I can explain why there is no balance column and how the balance is derived.
- [ ] I can name the missing indexes and the scheduler query that needs them.
- [ ] I can explain `@ManyToOne` default EAGER and trace the N+1 on `/api/escrow/buyer`.
- [ ] I can explain `open-in-view=true` and why it hides the N+1.
- [ ] I can write the balance aggregate JPQL and explain `COALESCE`.
- [ ] I can explain the `reference_id` polymorphism bug and its UI symptom.
- [ ] I can explain why `ddl-auto=update` is unacceptable for money.

**Next:** [[Phase 6 - Transactions and ACID]]
