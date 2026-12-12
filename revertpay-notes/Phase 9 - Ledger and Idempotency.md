# Phase 9 — Ledger Accounting and Idempotency

← [[Phase 8 - Escrow State Machine]] | Next: [[Phase 10 - React Frontend]]

---

## 9.1 Why a ledger instead of a balance column

### A. Basic idea
Instead of storing `balance = 5000` and updating it, you store **every movement** as a row (`DEBIT`/`CREDIT` + amount + account + reference) and compute the balance by summing the rows.

### B. Why it exists
A `balance` column is a *cache* of a fact that already exists in the movements. If it drifts (bug, crash, concurrent write), you have no way to prove what the right number was. With an append-only journal, the balance is always derivable, and every rupee has a provenance: who, when, and which escrow.

### C. Analogy
A bank passbook vs a running total written on the cover. The passbook can always be re-added. The cover total can be wrong and nobody knows why.

### D. Java foundation
This is the same idea as an **immutable log** — you don't mutate history, you append to it. It's why `LedgerEntry` has no setters called anywhere in the code.

### E. RevertPay implementation

`ledger/LedgerEntry`:
```java
@Entity @Getter @Setter
public class LedgerEntry {
    @PrePersist public void prePersist(){ this.createdAt = LocalDateTime.now(); }

    @ManyToOne private Account account;
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private long entry_id;
    @Enumerated(EnumType.STRING) private Type type;     // DEBIT | CREDIT
    private BigDecimal amount;
    private LocalDateTime createdAt;
    private long reference_id;                          // escrow (or account) id
}
```
`ledger/LedgerService`:
```java
public void doDebit (Account account, BigDecimal amount, long referenceId) { /* INSERT type=DEBIT  */ }
public void doCredit(Account account, BigDecimal amount, long referenceId) { /* INSERT type=CREDIT */ }

@Transactional
public void transfer(Account source, Account destination, BigDecimal amount, long referenceId) {
    // null / same-account / non-positive guards
    Long firstId  = Math.min(source.getId(), destination.getId());
    Long secondId = Math.max(source.getId(), destination.getId());
    Account first  = accountRepository.findByIdForUpdate(firstId).orElseThrow(...);
    Account second = accountRepository.findByIdForUpdate(secondId).orElseThrow(...);
    Account lockedSource = source.getId().equals(firstId) ? first : second;
    Account lockedDestination = destination.getId().equals(firstId) ? first : second;

    BigDecimal balance = ledgerEntryRepository.calculateBalance(lockedSource.getId());
    if (balance.compareTo(amount) < 0) throw new IllegalArgumentException("Insufficient available balance");

    doDebit(lockedSource, amount, referenceId);
    doCredit(lockedDestination, amount, referenceId);
}
```
Balance is derived, always:
```sql
-- LedgerEntryRepository.calculateBalance
SELECT COALESCE(SUM(CASE WHEN le.type = CREDIT THEN le.amount ELSE -le.amount END), 0)
FROM LedgerEntry le WHERE le.account.id = :accountId
```

**Sign convention matters — say it precisely:** in this model, `CREDIT` **increases** an account's balance and `DEBIT` **decreases** it. That is the *asset/liability* convention ("credit to the account"), not the bank-statement convention ("credit = money in" is actually the same thing here, which is convenient). So:
- Buyer funds: `DEBIT buyer`, `CREDIT ESCROW_HOLDING`.
- Release: `DEBIT ESCROW_HOLDING`, `CREDIT seller`.
- Every transfer is one DEBIT + one CREDIT of equal amount ⇒ **global sum is always 0**. That is the double-entry invariant.

`AdminLedgerController` uses `totalCredits` and `totalDebits` separately, and the frontend renders credit as `+` / green and debit as `−` / red. Consistent.

### F. Execution trace (fund, with the numbers)
```
accounts: ACC7 (id 12) balance 5000.00, ESCROW_HOLDING (id 1) balance 0.00
transfer(ACC7 → HOLDING, 5000.00, ref=21)
  min(12,1)=1 → FOR UPDATE accounts id=1
  max(12,1)=12 → FOR UPDATE accounts id=12
  calculateBalance(12) → SUM(credits) - SUM(debits) = 5000.00
  5000.00 >= 5000.00 ✔
  INSERT ledger_entry(account=12, type=DEBIT,  amount=5000.00, ref=21, created_at=now)
  INSERT ledger_entry(account=1,  type=CREDIT, amount=5000.00, ref=21, created_at=now)
commit
→ ACC7 balance 0.00, HOLDING balance 5000.00
```

### G. Alternatives
Balance column + `UPDATE balance = balance - ?` with a `CHECK (balance >= 0)`; append-only ledger (here); event sourcing; a `balance` materialised from the ledger with periodic reconciliation (the production hybrid).

### H. Trade-offs
**Derived balance** = always correct, arbitrarily slow (a full aggregate per read), and needs an index on `account_id`. **Cached balance** = O(1) reads, but you now have two sources of truth and must reconcile. The industry answer: ledger as source of truth + a materialised balance updated in the same transaction + a nightly job asserting `sum(entries) == cached_balance`. RevertPay is at the "pure derived" end, which is the correct place to *start* and the wrong place to stay at scale.

Specific measured concern here: `calculateBalance` has **no index on `ledger_entry.account_id`**, so every single money movement does a sequential scan of the whole ledger table. With 1M entries, every fund/release is a full table scan while holding row locks. **This is the highest-severity performance defect in the app**, and it's a one-line migration.

### I. Failure scenario
Someone adds an admin "fix balance" endpoint that calls `UPDATE ledger_entry SET amount = …`. The ledger is no longer append-only, the audit trail lies, and no reconciliation can detect the change. The lack of a DB-level `REVOKE UPDATE` or a trigger is the only thing making "append-only" real — and nothing enforces it. Worth naming: append-only is a **convention backed by code review**, not a constraint.

### J/K. Interview
> **Q:** Why not store the balance?
> **A:** "Because the balance is a derived value, and derived values rot. The ledger is the source of truth: every movement is a row, and the balance is `SUM(credits) − SUM(debits)` per account. That gives me three things a balance column doesn't: an audit trail with a `reference_id` back to the escrow, a provable global invariant (`SUM(all entries) = 0`), and crash safety — a half-written transfer can't leave the books unbalanced because both rows are in one transaction. The cost is read performance, so the next step would be a materialised balance updated in the same transaction, with a reconciliation job."

> **Follow-up:** *What does `COALESCE(..., 0)` protect against?*
> **A:** `SUM` over zero rows returns `NULL`, and `NULL.compareTo(amount)` throws `NullPointerException`. `COALESCE` makes an empty account report `0`, which is also semantically correct.

> **Follow-up 2:** *Your escrow holding account is a single row locked by every transfer. What happens at scale?*
> **A:** "It's a contention hotspot — every fund and release serialises on `ESCROW_HOLDING`'s row lock. At low volume it's fine and it gives me a simple, auditable 'total money held' number. At high volume I'd shard it per-escrow (a holding account per escrow, or per currency bucket) so locks are disjoint, which is exactly what real escrow providers do."

### L. Practice
Write the SQL that proves the ledger balances globally, and one that finds any account whose derived balance is negative (a state that should be impossible).

---

## 9.2 How double-spending happens — and where this code stops it

### The three ways to double-spend
1. **Lost update.** Two readers see balance 5000, both write a debit, balance goes negative. → Prevented by `FOR UPDATE` in `transfer`.
2. **Duplicate operation.** The same payment request is retried; both create a movement. → Addressed by the idempotency key (only on `initiate`, see 9.3) and by state guards (`status == CREATED`).
3. **Replay after timeout.** The client times out but the server succeeded; the client retries and a *new* operation starts. → Same as (2).

### Test: is a given endpoint double-spend safe?

| Operation | Guard | Result |
|---|---|---|
| `fundTransaction` | `status == CREATED` + account locks + balance check | Safe (loser gets 500, not a double debit) |
| `confirmEscrow` (release) | `status == SHIPPED` + `findByIdForUpdate` + balance check | Safe |
| `autoReleaseEscrow` | `findByIdForUpdate` + status + deadline re-check | Safe |
| `resolveDispute` | `status == UNDER_REVIEW`, **no lock, no version** | ⚠️ guarded only by the holding-account balance — unsafe if the holding account has other money |
| `LedgerController.transfer` | balance check + locks | Safe from negative balance, **but unauthenticated in terms of ownership** — any user can move any money |
| `initiate` | idempotency key (unique) | Safe from *duplicate escrow* only via the DB constraint; surfaces as 500 |

**The pattern to state:** every money path is protected by (a) a **state guard** (the business precondition), (b) a **row lock** (the concurrency precondition), and (c) a **balance guard** (the accounting precondition). Where one is missing, the other two usually catch it — and "usually" is the problem.

---

## 9.3 Idempotency — the request-level duplicate defence

### A. Basic idea
An idempotency key is a client-generated unique id for "this logical operation". The server stores it with the response; if the same key arrives again, the server replays the stored response instead of doing the work again.

### B. Why it exists
Networks fail in the ambiguous middle: the client sends, the server processes, the response is lost. The client cannot know whether to retry (risking a duplicate) or not (risking a lost order). An idempotency key makes retrying safe.

### C. Analogy
A numbered receipt. Hand in the same receipt number and the clerk says "already processed — here's your copy", instead of ringing it up again.

### E. RevertPay implementation

**Client side** — `EscrowInitiate.jsx` generates the key and *reuses* it until the payload changes:
```js
const idempotencyRef = useRef({ fingerprint: null, key: null });

const payload = {
  sellerAccountNumber: sellerAccountNumber.trim(),
  itemName: itemName.trim(),
  amount: Number(amount),
};
const fingerprint = JSON.stringify(payload);

if (idempotencyRef.current.fingerprint !== fingerprint) {
  idempotencyRef.current = { fingerprint, key: crypto.randomUUID() };
}

await apiRequest(API.escrowInitiate, {
  token, method: "POST",
  headers: { "Idempotency-Key": idempotencyRef.current.key },
  body: payload,
});
// after success:
idempotencyRef.current = { fingerprint: null, key: null };   // new key for the next logical operation
```
That is a genuinely thoughtful client implementation: the key is stable across retries of the *same* payload (React state changes don't regenerate it), and it rotates after success so a deliberate second escrow gets a new key.

**Server side** — `EscrowController.initiate`:
```java
String idempotencyKey = request.getHeader("Idempotency-Key");
if (idempotencyKey == null || idempotencyKey.isBlank())
    throw new RuntimeException("Idempotency-Key header missing");
return escrowService.transactionRequest(req, token, idempotencyKey);
```
`EscrowService.transactionRequest`:
```java
String requestHash = generateRequestHash(req);

Optional<EscrowTransaction> existing = escrowRepository.findByIdempotencyKey(idempotencyKey);
if (existing.isPresent()) {
    EscrowTransaction previous = existing.get();
    if (!previous.getRequestHash().equals(requestHash)) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Idempotency key reused with different request data");
    }
    return buildInitiateResponse(previous);         // ← replay
}
// ... validations ... INSERT with idempotencyKey + requestHash
```
Plus the DB constraint: `@Column(nullable=false, unique=true) private String idempotencyKey;`

**The fingerprint** (`generateRequestHash`): `SHA-256(sellerAccountNumber + "|" + amount.stripTrailingZeros().toPlainString() + "|" + itemName)`. Storing it is what lets the server distinguish "same request retried" (replay) from "same key, different request" (a client bug → 409). Most implementations skip this and silently return the wrong transaction. **This is a strong point to make in an interview.**

### F. Execution trace — the three cases

**Case 1 — normal retry after a lost response**
```
POST /initiate  Idempotency-Key: k1  {ACC13, Laptop, 50000}      → INSERT (id=21, hash=h1) → 200
(200 lost in the network)
POST /initiate  Idempotency-Key: k1  {ACC13, Laptop, 50000}      → findByIdempotencyKey(k1) = row 21
                                                                 → hash matches
                                                                 → return the SAME response for escrow 21
```
No second escrow. Correct.

**Case 2 — same key, different body (client bug)**
```
POST /initiate  Idempotency-Key: k1  {ACC13, Laptop, 60000}      → hash h2 ≠ h1
                                                                 → ResponseStatusException(409)
                                                                 → ⚠️ becomes 500 via the catch-all
```
Correct intent, wrong status code (see Phase 3).

**Case 3 — same key, two requests in flight simultaneously (the real problem)**
```
T1: findByIdempotencyKey(k1) → empty
T2: findByIdempotencyKey(k1) → empty          ← T1 hasn't inserted yet
T1: INSERT escrow(id=21, key=k1) → OK
T2: INSERT escrow(id=22, key=k1) → DataIntegrityViolationException → 500
```
The **unique constraint** is what actually prevents the duplicate — not the read, which is a check-then-act race. Because `transactionRequest` has no `@Transactional` and no `saveAndFlush`, T2 gets an ugly 500 instead of a replay of T1's response.

**The correct implementation:**
```java
@Transactional
public EscrowInitiateResponse transactionRequest(...) {
    // 1. Try the happy path, let the DB be the arbiter
    try {
        EscrowTransaction tx = new EscrowTransaction(); /* … */
        tx = escrowRepository.saveAndFlush(tx);        // ← flush, so the violation throws HERE
        return buildInitiateResponse(tx);
    } catch (DataIntegrityViolationException e) {
        // 2. Someone won the race — replay their result
        EscrowTransaction winner = escrowRepository.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("constraint fired but no row", e));
        if (!winner.getRequestHash().equals(requestHash))
            throw new IdempotencyConflictException("key reused with different payload");
        return buildInitiateResponse(winner);
    }
}
```
And a dedicated `idempotency_record` table is the scalable version (store key, hash, *status*, and the response body, so you can replay a 500-flagged key or return "in progress" for a concurrent duplicate) — this repo has an **empty** `IdempotencyConflictException` class waiting for exactly that.

### G/H. Alternatives & trade-offs
- **DB unique key** (here): simple, correct, needs a retry-on-violation path, works across replicas.
- **Redis `SET NX`**: fast, but a lost key after a Redis restart re-opens the window. Fine for dedupe, not for money.
- **Client-generated request id column on the target table** (what this does — `escrow_transaction.idempotency_key`): cheap, but only dedupes that one operation. Real systems use a separate table so one key can span several resources.
- **TTL**: this implementation has no expiry. Idempotency keys should be kept for ~24 h; `escrow_transaction` rows live forever, so long-term key storage is unbounded. Harmless here (one escrow per key), a real concern at scale.

### I. Failure scenario
A client retries `POST /initiate` after a 30 s timeout but the first request actually succeeded and returned 200 to nobody. Case 1 applies → the client gets the original escrow back. Good. **Now the same client retries `POST /{id}/fund` after a timeout** — there's no idempotency key on fund. But the state guard (`status == CREATED`) means the retry fails rather than double-funding. So the *design* is "idempotency key on create, state guards on transitions". That's a legitimate strategy and worth articulating explicitly, because it shows you chose it rather than forgot it.

### J/K. Interview
> **Q:** Design idempotency for your escrow creation endpoint.
> **A:** "Client generates a UUID and sends it in `Idempotency-Key`, keeping it stable across retries of the same payload. Server stores the key plus a SHA-256 fingerprint of the canonical request in a unique column on the escrow. On a repeat key: if the fingerprint matches, replay the original response; if it differs, 409 — the client sent a different request under the same key, which is a bug I must not silently accept. Crucially the uniqueness must be enforced by the database, not by a SELECT-then-INSERT, because two concurrent requests both see nothing. So I do `saveAndFlush` inside a transaction and catch `DataIntegrityViolationException` to replay the winner's row."

> **Follow-up:** *Why hash the payload instead of storing it?*
> **A:** "A hash makes the comparison O(1) and constant-size, avoids storing potentially sensitive payloads, and normalises scale differences — I use `stripTrailingZeros()` so 100, 100.0, and 100.00 fingerprint identically, otherwise a harmless JSON formatting difference would look like a conflicting request."

> **Follow-up 2:** *What happens if the same key is used for two *different* escrows deliberately?*
> **A:** "It can't be — the key has a unique constraint on `escrow_transaction`, so the second insert fails and the client gets a 409. That's the desired behaviour: a key identifies one logical operation, forever."

### L. Practice
Find the three ways the current implementation can still produce a confusing result (concurrent duplicate, mismatched key, missing header) and write the exact status code each *should* return.

---

## 9.4 Settlement accounting — the part that's missing

A real escrow platform has **more accounts than this one**, and knowing the gap is impressive.

What exists:
```
ACC<userId>        (one per buyer/seller)  ownerType=USER
ESCROW_HOLDING     (one, global)           ownerType=SYSTEM, ownerId=0
```
What a payment platform needs:
- **Per-escrow holding** — so one escrow's money isn't fungible with another's (this app's global holding account is exactly why the dispute double-resolve bug can pay out of someone else's escrow).
- **Fee/revenue account** — no platform fee exists anywhere.
- **Pending/settlement account** — bank transfers take T+1; the ledger here assumes instant settlement.
- **Reconciliation** — an external statement vs the ledger. Absent.

What exists and *is* right: `reference_id` ties every movement to an escrow (mostly — see the bug below), so per-escrow provenance is achievable even though the account is shared.

**The `reference_id` defect (repeat it here because it's accounting-relevant):** `AccountService.createAccount` funds new users with `ledgerService.transfer(holding, newAccount, 5000, savedAccount.getId())` — passing the **account** id as the reference. Every escrow transfer passes the **escrow** id. So `ledger_entry.reference_id` is polymorphic with no type discriminator, and `LedgerTable.jsx`'s "transaction details" call (`GET /api/escrow/{reference_id}/ledger-details`) will 404/500 for those initial-funding rows — a visible UI error caused by a data-modelling shortcut. The fix is either a separate `reference_type` column or a dedicated reference for account provisioning.

---

## 9.5 The outbox pattern — implemented but unused (and why it's still worth knowing)

### A. Basic idea
Writing to the DB and publishing to Kafka are two systems; you can't commit both atomically. So: write the event to an `outbox_event` table **in the same DB transaction** as the business change. A separate poller reads unpublished rows and publishes them, marking each `PUBLISHED`. If the poller dies, it retries. The DB transaction is the single source of truth.

### E. RevertPay implementation

`kafka/OutboxEvent` — the table:
```java
@Entity @Table(name = "outbox_event")
public class OutboxEvent {
    @Id @GeneratedValue(strategy = GenerationType.UUID) private UUID id;
    @Column(nullable=false) private String aggregateId;
    @Column(nullable=false) private String eventType;
    @Column(nullable=false, columnDefinition="TEXT") private String payload;
    @Column(nullable=false) private String status = "PENDING";
    @Column(nullable=false) private Instant createdAt = Instant.now();
    private Instant publishedAt;
}
```
`kafka/OutboxEventRepository` — the claim query:
```java
@Query(value = "SELECT * FROM outbox_event WHERE status = 'PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED",
       nativeQuery = true)
List<OutboxEvent> findPendingForUpdateSkipLocked();
```
`kafka/OutboxPublisher`:
```java
@Scheduled(fixedDelay = 2000)
@Transactional
public void publishPendingEvents() {
    List<OutboxEvent> pending = outboxEventRepository.findPendingForUpdateSkipLocked();
    for (OutboxEvent event : pending) {
        try {
            kafkaTemplate.send(EscrowEventProducer.TOPIC, event.getAggregateId(), event.getPayload()).get();
            event.setStatus("PUBLISHED");
            event.setPublishedAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) { log.error("Failed to publish outbox event {}", event.getId()); }
    }
}
```
**Verified status: this is correct code for a feature that is not connected.**
- `grep -rn "new OutboxEvent\|outboxEventRepository.save" src/main` → **no producers**. Nothing ever inserts an outbox row. `findPendingForUpdateSkipLocked` always returns an empty list, so the poller logs nothing and does nothing every 2 s.
- `EscrowEventProducer.publish(...)` is **never called** from any service. `new EscrowEvent(...)` appears only in a test.
- Therefore `EscrowEventConsumer` never receives anything in production; `audit_log` is never written; `processed_event` is never written.

**What the code *does* demonstrate correctly (say this, precisely):**
1. `FOR UPDATE SKIP LOCKED` — the canonical multi-worker queue claim. Worker A locks 50 rows, worker B skips them and takes the next 50. No duplicate publication, no waiting, safe across replicas.
2. `acks=all` + `enable.idempotence=true` (from `application.properties`) — the producer waits for all in-sync replicas and dedupes broker-side retries.
3. A `DefaultErrorHandler` with `FixedBackOff(1000, 3)` and a `DeadLetterPublishingRecoverer` to `revertpay.escrow.events.DLT` — poison messages are retried 3× then parked.
4. Consumer-side dedupe via a `processed_event` PK — the idempotent-consumer pattern (at-least-once delivery ⇒ you must dedupe).
5. A versioned event contract (`schemaVersion`) — the right instinct for an event that will evolve.

**What's broken even as a demo:**
- `KafkaTemplate<String, Object>` with no serializer configured in `application.properties`. Spring Boot's auto-config for `spring-kafka` will use `StringSerializer` for the value by default (or fail), so sending an `Object`/`String` payload and consuming an `EscrowEvent` cannot round-trip. It needs `spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer` + matching deserializer + `spring.json.trusted.packages`. **This is why the path is not just unwired but currently non-functional.**
- `EscrowEvent` has `UUID` ids for escrow/buyer/seller while the actual entities use `Long` ids — the event schema doesn't match the domain. A consumer could never join it back.
- No `@Transactional` boundary issue to worry about (there are no producers), but there IS one in the publisher: `kafkaTemplate.send().get()` blocks inside a transaction holding `SKIP LOCKED` row locks. The right shape is: claim and mark `SENDING` in one transaction, publish outside the transaction, then mark `PUBLISHED` in a third.

### I. Failure scenario (if it were wired)
If the outbox were written and the publisher blocked on Kafka for 30 s, the transaction would hold row locks on 50 outbox rows and one connection from a 10-connection pool. Two such stalls and HTTP requests start timing out on connection acquisition — a messaging failure becomes an API outage. That coupling is precisely what "don't do I/O in a transaction" is warning about.

### J/K. Interview
> **Q:** Why not just publish to Kafka after committing the escrow update?
> **A:** "Because there's a window: the commit succeeds, the process dies, and the event is never published — or the publish succeeds and the transaction rolls back, so consumers act on a state that never existed. The outbox puts the event in the same transaction as the state change, so they are atomic together, and a separate poller gives me at-least-once delivery with a retry loop I control. The consumer then dedupes on the event id, turning at-least-once into effectively-once."

> **Follow-up:** *Is your outbox actually running?*
> **A:** "No — and I'd rather say that than have you find it. The table, the poller, the `SKIP LOCKED` claim, the DLT and the consumer are all implemented, but no service writes an outbox row and `EscrowEventProducer.publish` has no callers, so the pipeline is inert. Also the event schema uses UUIDs while the domain uses Long ids, and there's no JSON serializer configured, so wiring it up needs those fixed first."

> **Follow-up 2:** *Describe `SKIP LOCKED`.*
> **A:** "It lets a locking read skip rows another transaction has already locked instead of blocking. For a work queue it means N workers partition the backlog with no coordination: each locks a disjoint batch and commits, releasing the locks. Without it, all workers would queue on the same first row — a serialised queue at exactly 1× throughput."

### L. Practice
Write the three-transaction version of `publishPendingEvents` (claim → publish → mark) and explain what each transaction guarantees.

---

## Phase 9 completion checklist

- [ ] I can explain why the balance is derived and what breaks if it's a column.
- [ ] I can state the sign convention and why `SUM(all entries) = 0`.
- [ ] I can name the three double-spend defences and which path lacks one.
- [ ] I can explain the missing index on `ledger_entry.account_id` and its cost under lock.
- [ ] I can describe the idempotency key lifecycle on both client and server.
- [ ] I can trace the concurrent-duplicate race and the `saveAndFlush` + catch fix.
- [ ] I can explain why the fingerprint hash exists and why `stripTrailingZeros` matters.
- [ ] I can explain the outbox pattern AND state honestly that it is not wired up.
- [ ] I can explain `SKIP LOCKED` and `acks=all` + idempotent producer.

**Next:** [[Phase 10 - React Frontend]]
