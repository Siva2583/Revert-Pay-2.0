# Phase 7 — Concurrency, Locking, and Race Conditions

← [[Phase 6 - Transactions and ACID]] | Next: [[Phase 8 - Escrow State Machine]]

> This is the phase that separates you from other candidates. Almost nobody can explain their own locking decisions. You are going to be able to.

---

## 7.1 What a race condition looks like in RevertPay

### A. Basic idea
A race condition is when the correctness of an operation depends on *timing* — on which of two requests gets there first.

### B. Why it exists
Two HTTP requests are two threads, two connections, two `EntityManager`s. Neither knows the other exists. Reading a value and then acting on it is only safe if nobody else can change it in between.

### C. Analogy
Two people read "balance: ₹5000" on the same ATM screen, both withdraw ₹5000 at different machines. Both were told the truth at the moment they read it.

### Four real races in this codebase

| Race | Where | Consequence |
|---|---|---|
| **R1. Double fund** | `EscrowService.fundTransaction` uses `findById` (no lock); check `status == CREATED` then transfer | Two concurrent funds: both pass the check → two debits, two credits (balance guard may or may not stop it) |
| **R2. Double release** | `confirmEscrow` (buyer confirm) vs `autoReleaseEscrow` (scheduler) both want `SHIPPED → RELEASED` | Two transfers of the escrow balance to the seller |
| **R3. Duplicate initiate** | `transactionRequest`: read by idempotency key, then insert, no transaction | Unique violation → 500, or duplicate escrow if the key differs |
| **R4. Concurrent bootstrap** | `createEscrowHoldingAccount`: `existsByAccountNumber` then `save` | Second replica's insert violates UNIQUE → startup failure |

---

## 7.2 Pessimistic locking — `SELECT … FOR UPDATE`

### A. Basic idea
Before reading a row you intend to modify, you tell the database "lock it". Everyone else who tries to lock it waits until you commit or roll back.

### B. Why it exists
To turn a read-then-write into an atomic read-lock-write. The lock is held until the transaction ends.

### C. Analogy
Taking the only key to a storeroom. Everyone else queues at the door.

### D. Java foundation
`synchronized` locks an object in one JVM. `SELECT … FOR UPDATE` locks a *row* in the *database*, so it works across JVMs, replicas, and even psql sessions.

### E. RevertPay implementation

Two methods, both `@Lock(LockModeType.PESSIMISTIC_WRITE)`:

`escrow/EscrowRepository`:
```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT e FROM EscrowTransaction e WHERE e.id = :id")
Optional<EscrowTransaction> findByIdForUpdate(@Param("id") Long id);
```
`account/AccountRepository`:
```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT a FROM Account a WHERE a.id = :id")
Optional<Account> findByIdForUpdate(@Param("id") Long id);
```
`PESSIMISTIC_WRITE` on Postgres renders as `SELECT … FOR UPDATE` — an exclusive row lock. (`PESSIMISTIC_READ` → `FOR SHARE`, not used here.)

**Who uses the escrow lock (correct):**
- `autoReleaseEscrow` ✅
- `confirmTransaction` ✅
- `checkExpiry` ✅
- `confirmEscrow` ✅

**Who does NOT (the gap):**
- `cancelTransaction` ❌ `findById`
- `fundTransaction` ❌ `findById`
- `shipTransaction` ❌ `findById`
- `DisputeService.Underreview` ❌ `findById`

So the *create → fund → ship* leg of the lifecycle is unprotected at the row level, and the *release/expire* leg is protected. That asymmetry is the thing to be able to explain.

**Who uses the account lock (correct):** `LedgerService.transfer`, on both accounts, **in ascending id order**:
```java
Long firstId  = Math.min(source.getId(), destination.getId());
Long secondId = Math.max(source.getId(), destination.getId());

Account first  = accountRepository.findByIdForUpdate(firstId).orElseThrow(...);
Account second = accountRepository.findByIdForUpdate(secondId).orElseThrow(...);
```
The ordering is deliberate **deadlock avoidance**: if T1 locks A then B and T2 locks B then A, they deadlock; Postgres detects it after `deadlock_timeout` (1 s) and kills one with `40P01`. A consistent global order makes ABBA impossible.

**Why lock accounts in a ledger that has no balance column?** Because the *invariant* ("balance ≥ amount") is computed from the entries, and the lock is what serialises the compute-then-insert. It's a mutex keyed by account, piggybacking on a row that must exist.

### F. Execution trace — the canonical double-spend, with locks

Buyer balance ₹5000. Two concurrent ₹5000 funds of two *different* escrows.

```
T1 (thread A)                          T2 (thread B)                     PostgreSQL
BEGIN TX-A                             BEGIN TX-B
findById(escrow 1) → CREATED                                              
findById(escrow 2) → CREATED
SELECT a FOR UPDATE WHERE id=10  ────────────────────────────────►  lock row 10 (A)
                                       SELECT a FOR UPDATE id=10  ───►  BLOCKS
INSERT ledger DEBIT 5000 (A)
INSERT ledger CREDIT 5000 (escrow acct)
UPDATE escrow 1 → FUNDED, version 0→1
COMMIT TX-A ─────────────────────────────────────────────────────►  release lock 10
                                       unblocks, re-reads balance = 0
                                       0 < 5000 → IllegalArgumentException
                                       ROLLBACK TX-B
```
Result: one fund succeeds, one fails with a clear business error. **No double spend.**

### G. Alternatives
Optimistic locking + retry; `SERIALIZABLE` isolation; a ledger-level `INSERT … SELECT WHERE balance >= amount` guard (single statement, no explicit lock); Redis lock (see 7.5).

### H. Trade-offs
Pessimistic locks are simple and correct but:
- They **hold a database connection** while waiting → pool exhaustion under contention (Hikari has 10 connections here).
- They **serialise** all traffic on hot rows (the `ESCROW_HOLDING` account is locked by *every* fund and release — a genuine hot row).
- They can **deadlock** if ordering is inconsistent (hence the `min`/`max`).

Optimistic locking never blocks, but you must handle retries; under high contention it degenerates into a retry storm.

### I. Failure scenario — the one that actually bites here (R2)
Buyer clicks "Confirm delivery" at the exact moment the auto-release scheduler fires for the same escrow.
```
Scheduler: findByIdForUpdate(5) → lock, status SHIPPED, auto_release_at passed
           transfer(escrow → seller) → transition RELEASED → COMMIT
Buyer:     confirmEscrow → findByIdForUpdate(5) → BLOCKS
           (scheduler commits)
           → status is now RELEASED, not SHIPPED
           → throw IllegalStateException("Escrow cannot be released from status: RELEASED")
           → 500 to the buyer
```
Money is correct (one release). The buyer sees a 500. The correct response is **409 / 200 with current state**. `EscrowAutoReleaseConcurrencyTest` covers the duplicate-money assertion.

The **dangerous** variant: if `confirmEscrow` had used `findById` instead of `findByIdForUpdate`, both transactions would read `SHIPPED`, both would call `transfer` (which does lock accounts — so the money step is still serialised), and both would write `RELEASED`. The second write would fail on `@Version` at flush → rollback → but **after** the ledger inserts were flushed. Rollback saves you. Three overlapping mechanisms, none designed together.

### J/K. Interview
> **Q:** Walk me through two concurrent "fund" requests on the same escrow.
> **A:** `fundTransaction` loads the escrow with a plain `findById`, so both threads can read `CREATED`. They then both call `LedgerService.transfer`, which takes `PESSIMISTIC_WRITE` locks on the two account rows in ascending id order. The first thread debits the buyer, credits escrow, transitions to `FUNDED`, and commits. The second thread was blocked on the account lock; when it acquires it, `calculateBalance` returns the post-debit balance, so the guard `balance < amount` throws — a second fund of the same amount fails cleanly. If the buyer had enough money for both, the second would succeed at the ledger level and then `@Version` would reject its `UPDATE escrow_transaction` → `OptimisticLockException` → rollback of that whole transaction, ledger included. So the invariant holds, but via two independent mechanisms, and the losing request gets a 500. The right fix is to `findByIdForUpdate` the escrow too, and return 409 on the losing request.

> **Follow-up:** *Why lock the accounts in a fixed order?*
> **A:** Deadlock avoidance. Two transfers in opposite directions (A→B and B→A) would otherwise acquire locks in opposite orders; Postgres would detect the deadlock after ~1s and abort one with SQLSTATE 40P01. A total order on lock acquisition makes that cycle impossible.

> **Follow-up 2:** *What's the cost of that lock?* 
> **A:** Connection hold time and serialisation. `ESCROW_HOLDING` is locked by every fund and release, so it's a contention hotspot; at scale you'd shard the holding account or switch to an append-only ledger with a single-statement balance guard and no row lock at all.

### L. Practice
Write the interleaving for two `ship` requests on the same escrow (`shipTransaction` has no lock and no `@Transactional`). What does the DB end up with, and how many `escrow_status_log` rows?

---

## 7.3 Optimistic locking — `@Version`

### A. Basic idea
Don't block. Give each row a version number. When you update, add `WHERE version = <the version you read>`. If someone else changed the row in between, your `UPDATE` affects 0 rows and Hibernate throws `OptimisticLockException`.

### B. Why it exists
For read-mostly data, or when the critical section is short, blocking every reader is wasteful. Detect the conflict instead of preventing it.

### C. Analogy
Editing a shared document with "track changes": if someone else saved a newer version, your save is rejected and you're asked to re-read.

### E. RevertPay implementation
```java
// escrow/EscrowTransaction.java
@Version
private Long version;
```
That's the entire implementation. Generated SQL:
```sql
UPDATE escrow_transaction
   SET status='RELEASED', version=2, ...
 WHERE id=5 AND version=1;
-- 0 rows affected → StaleObjectStateException → OptimisticLockException
```
**What it protects:** the state machine's write. Two concurrent transitions cannot both succeed; the second fails.

**What it does NOT do:**
- **No retry.** Nothing catches `OptimisticLockingFailureException`. It reaches `GlobalExceptionHandler`'s catch-all → 500 + no log.
- **No protection on `accounts`** (no `@Version` there — the account row is only locked pessimistically, never versioned).
- **No protection on `ledger_entry`** (append-only, so nothing to protect).
- **No protection on `dispute`** — two admins resolving the same dispute concurrently can both pass `status == UNDER_REVIEW` (no lock, no version) and both transfer money. **This is a real double-payout hole** (see R5 below).

### F. Execution trace
```
T1: findByIdForUpdate(5) → status SHIPPED, version 1
T2: findByIdForUpdate(5) → blocked by T1's FOR UPDATE
T1: transfer, set RELEASED, UPDATE ... WHERE id=5 AND version=1 → 1 row → version 2 → commit
T2: acquires lock, re-reads status = RELEASED → guard `status != SHIPPED` → throws IllegalStateException
```
In this ordering, the **pessimistic lock does all the work** and `@Version` never fires. That's the honest analysis: on the paths that use `findByIdForUpdate`, `@Version` is redundant. On the paths that use `findById` (fund/ship/cancel/dispute), `@Version` is the *only* protection for the state write — and for the dispute path, there isn't even that.

### G. Alternatives
Version column (here); timestamp column (`@Version` on a `Date`); "update where status = expected" — a **conditional update** that needs no version column at all:
```java
@Modifying
@Query("UPDATE EscrowTransaction e SET e.status = :to WHERE e.id = :id AND e.status = :from")
int transitionIf(@Param("id") Long id, @Param("from") EscrowStatus from, @Param("to") EscrowStatus to);
```
If it returns 0, someone beat you. This is the cheapest correct concurrency control for a state machine and would let you delete the whole locking story.

### H. Trade-offs
Optimistic: no blocking, high throughput, requires retry logic, and under contention the failure rate rises. Pessimistic: blocks, scaling cost, but the code is a straight line. **Best practice: optimistic at the API boundary (detect), pessimistic around the money (prevent).** This repo does both, unevenly.

### I. Failure scenario — R5, the one to fix first
Two admins both open dispute 7 (escrow in `UNDER_REVIEW`) and both click "Release". Neither path takes a lock and `Dispute` has no `@Version`:
```
Admin A: findById(escrow 9) → UNDER_REVIEW
Admin B: findById(escrow 9) → UNDER_REVIEW
Admin A: transition → RELEASED; transfer(escrow → seller)  → +₹5000 to seller
Admin B: transition → RELEASED; transfer(escrow → seller)  → +₹5000 to seller
```
Wait — `transfer` locks accounts and checks the escrow account balance. After A, escrow balance is 0, so B's transfer throws "Insufficient available balance" and B's transaction rolls back. **Saved by the balance guard**, not by design. If a second escrow had left money in the holding account, B would pay the seller out of *someone else's* escrow. That is the concrete catastrophe this code is one coincidence away from.

### J/K. Q. "What does `@Version` protect in your project, and where is it redundant?" A. "It protects the `escrow_transaction` row from lost updates. On the four paths that take `findByIdForUpdate`, the pessimistic lock already serialises the write, so `@Version` never fires — it's a safety net. On the paths that use plain `findById` (fund, ship, cancel, dispute raise), it is the only guard, and it surfaces as a 500 because nothing maps `OptimisticLockingFailureException`. On the admin dispute-resolve path it protects nothing, because that path never re-reads with a lock and `Dispute` has no version."

> **Follow-up:** *How would you make the state machine conflict-safe with one change?* A. "Replace read-modify-write with a conditional update: `UPDATE … SET status=:to WHERE id=:id AND status=:from`, check the affected-row count, and throw a 409 if zero. That makes the transition atomic in a single statement, removes the need for `FOR UPDATE` on that row, and gives an exact error message."

### L. Practice
Add `@Version` to `Dispute`. Which exceptions change, and does that fix R5? (Answer: it converts a silent double-payout into an `OptimisticLockException` — better, but you also need a lock or a conditional update, because *both* transactions have already moved money before the version check happens at flush.)

---

## 7.4 Schedulers vs requests — the third concurrency axis

Two `@Scheduled` jobs in `EscrowScheduler` and one in `OutboxPublisher` run on Spring's scheduler thread pool (**default size 1**, so the three jobs serialise against each other in one JVM — and run in parallel across replicas).

| Interaction | Handled? |
|---|---|
| `autoReleaseEscrows` vs buyer `confirmEscrow` | ✅ both use `findByIdForUpdate`; loser gets a correct-but-ugly error |
| `expireEscrows` vs buyer `confirmTransaction` / `cancelTransaction` | ⚠️ `checkExpiry` locks; `confirmTransaction` locks; **`cancelTransaction` does not** → a cancel and an expire can both proceed; `@Version` rejects one |
| `autoReleaseEscrows` in replica A vs replica B | ❌ no leader election; both burn queries and contend on locks (correct outcome, wasted work) |
| `OutboxPublisher` in replica A vs B | ✅ `FOR UPDATE SKIP LOCKED` is exactly designed for this |
| scheduler thread vs Hikari pool | ⚠️ a scheduler run holding locks reduces connections available to HTTP |

**The window bug worth knowing:** `expireEscrows` selects **all** `PAYMENT_INITIATED` escrows every 5 s (not just expired ones) and calls `checkExpiry` on each, which opens a transaction and takes a row lock *before* checking the deadline. So with 1000 pending escrows, every 5 seconds the app takes 1000 row locks for nothing. The fix is a candidate query: `findByStatusAndConfirmationDeadlineLessThanEqual(PAYMENT_INITIATED, now)` — mirroring what `autoReleaseEscrows` already does.

### F. Execution trace (expiry)
```
@Scheduled fixedRate=5000 → expireEscrows()
  SELECT * FROM escrow_transaction WHERE status='PAYMENT_INITIATED'     ← all of them
  for each id → escrowService.checkExpiry(id)   ← new TX per id (proxy call)
      findByIdForUpdate(id)                     ← row lock taken
      if status != PAYMENT_INITIATED → return "Not pending confirmation"
      if deadline passed → transition(EXPIRED, actorId=null) → save → commit
      else → return "Still within confirmation window"      ← 99% of cases
```

### I. Failure scenario
A confirmation arrives 1 ms after the deadline. Both `checkExpiry` (expire) and `confirmTransaction` (create) want the row. Whichever gets the lock first wins; the other sees the new status and throws. Business-correct, but the buyer sees "Confirmation window expired. Transaction cannot be confirmed." as a 500. They should get 409 with the terminal status so the UI can render EXPIRED.

### J/K. Q. "How do you stop two scheduler instances from doing the same job?" A. "Correctness-wise, the `SELECT … FOR UPDATE` plus the re-check inside the transactional method makes the operation idempotent — the second instance sees the new status and returns. That's why this code survives two replicas. Efficiency-wise, it's 2× the work and 2× the lock contention; the standard fix is ShedLock (a row in a `shedlock` table) or a Kubernetes CronJob with a single replica."

### L. Practice
Write the candidate query for `expireEscrows` and the index it needs. Then explain why `checkExpiry` must *still* re-check the deadline after locking.

---

## 7.5 Redis locks — what the README claims vs what runs

The README says:
> "`RedisLockService` uses a Lua compare-and-delete script (`setIfAbsent` with TTL) to serialize concurrent escrow transitions across multiple backend replicas before hitting PostgreSQL row locks."

The code:
```java
// common/RedisLockService.java
@Service @RequiredArgsConstructor
public class RedisLockService {
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
        Long.class);

    private final StringRedisTemplate redisTemplate;
    @Value("${app.redis.lock-ttl-seconds:10}") private long defaultLockTtlSeconds;

    public String tryLock(String key, Duration ttl) {
        String lockValue = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, lockValue, ttl);
        return Boolean.TRUE.equals(acquired) ? lockValue : null;
    }
    public boolean releaseLock(String key, String lockValue) {
        Long result = redisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), lockValue);
        return result != null && result > 0;
    }
}
```
**Verified facts:**
- `RedisLockService` is **never injected anywhere**. A grep for `RedisLockService|tryLock` across `src/main` returns **zero** call sites outside the class itself. Only `RedisLockServiceTest` (a Mockito unit test) exercises it.
- `app.redis.lock-ttl-seconds` is not in `application.properties`; the `:10` default applies.
- The bookkeeping is correct textbook: `SET key value NX PX ttl` (atomic acquire with expiry → no permanent lock if the holder dies) and a **Lua compare-and-delete** (atomic release only if you still own it → you can't delete someone else's lock after your TTL expired). This is the right implementation of a naive distributed lock.

**What it would NOT be safe for even if wired in** — worth saying out loud, because it's a classic:
- It is **not** Redlock: a single Redis instance, no quorum, so a failover can lose the lock.
- `tryLock` **does not wait**. It returns `null` immediately if the lock is held, so you'd have to build a retry/backoff loop yourself. Under contention, requests would fail fast rather than queue.
- **No fencing token.** If your critical section outlives the 10 s TTL, the lock expires, another holder enters, and both run concurrently. PostgreSQL row locks don't have this problem (a lock dies with the connection); a Redis lock does. The fix is a monotonically increasing fencing token that the downstream resource validates.
- **Redundant here.** The PostgreSQL row lock already serialises correctly. Adding Redis on top adds a second failure domain (Redis down ⇒ every escrow request fails or every lock is skipped) without improving correctness.

**The honest interview answer:** *"The class is written and unit-tested, but no request path calls it. It was built to demonstrate the pattern — `SET NX PX` plus Lua compare-and-delete — and it's correct as far as it goes, but for this architecture it adds a failure mode without adding safety, because the database row lock is already the authoritative serialiser. If I needed cross-service coordination I'd come back to it with a fencing token."*

---

## 7.6 Concurrency test suite — what it proves and what it doesn't

| Test | Proves |
|---|---|
| `EscrowConcurrentReleaseTest` | N threads calling release produce exactly one pair of ledger entries |
| `EscrowAutoReleaseConcurrencyTest` | buyer-confirm racing auto-release doesn't double-pay |
| `EscrowAutoReleaseTest` | overdue SHIPPED escrow releases exactly once |
| `EscrowSchedulerTest` | scheduler continues after one failure; doesn't call the service when nothing is due |
| `LedgerIntegrityTest` | a transfer writes one debit + one credit of equal amount |
| `LedgerServiceRollbackTest` | rolled-back transfer leaves no entries |
| `RedisLockServiceTest` | lock acquire/release semantics (mocked Redis!) |

**What they don't prove:** that the tests actually *hit* the race. They use `CountDownLatch`-style coordination (check the source) and run against a live DB, so they're probabilistic — they can pass without the lock if the timing is lucky. A rigorous test would use a barrier to force the interleaving, or use `TransactionTemplate` with explicit pause points. Also: all 7 `@SpringBootTest` classes need a real `DB_URL` (no Testcontainers config exists despite the dependency), so on a clean machine they fail to start rather than fail an assertion.

---

## Phase 7 completion checklist

- [ ] I can name the 4 real races (R1–R4) with file + method.
- [ ] I can trace the double-spend interleaving with `FOR UPDATE` and without.
- [ ] I can explain the `min`/`max` lock ordering and the ABBA deadlock it prevents.
- [ ] I can explain why `@Version` is redundant on locked paths and the only guard on unlocked ones.
- [ ] I can explain the admin dispute-resolve double-payout hole and why the balance guard *accidentally* saves it.
- [ ] I can explain the conditional-update alternative and its 409.
- [ ] I can say exactly why `RedisLockService` is not in the request path and what a fencing token is.
- [ ] I can explain how schedulers and requests interact on the same row.

**Next:** [[Phase 8 - Escrow State Machine]]
