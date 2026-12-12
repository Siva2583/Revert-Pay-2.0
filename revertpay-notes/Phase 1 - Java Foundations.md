# Phase 1 — Java Foundations Used in RevertPay

← [[Phase 0 - Repository Audit]] | Next: [[Phase 2 - Spring Boot Internals]]

> Goal: read every line of RevertPay's Java without guessing. This is not "learn Java" — it is "the 10 language features this codebase leans on, and what they cost".

We cover **one concept at a time**. Finish the practice before moving on.

---

## 1.1 `enum` as a domain type (not a constant list)

### A. Basic idea
An `enum` is a fixed set of named values. `EscrowStatus.RELEASED` is not the string `"RELEASED"` — it is one of exactly nine legal objects, enforced by the compiler.

### B. Why it exists
Money states must be exhaustive and closed. With `String status`, a typo (`"RELEASED "`) compiles and silently breaks reporting. With `enum`, `switch` must cover all cases and DB values are constrained by the mapping.

### C. Analogy
A railway signal has red/amber/green. There is no "purple" and no "releasd". The signal box physically cannot display an illegal aspect.

### D. Java foundation
You already know `enum` as a nicer `public static final int`. Here it carries **domain meaning** and is persisted by name.

### E. RevertPay implementation

`backend/src/main/java/com/revertpay/escrow/EscrowStatus.java`
```java
public enum EscrowStatus {
    PAYMENT_INITIATED,
    CANCELLED,
    EXPIRED,
    CREATED,
    FUNDED,
    SHIPPED,
    UNDER_REVIEW,
    RELEASED,
    REFUNDED
}
```

Persisted via `EscrowTransaction`:
```java
@Enumerated(EnumType.STRING)
@Column(nullable = false)
private EscrowStatus status;
```

`EnumType.STRING` means the DB column holds `'RELEASED'`. The alternative, `EnumType.ORDINAL`, stores `7`. **Ordinal is a production landmine**: reorder the enum and every historical row silently changes meaning. This project made the right call.

Three more enums carry the same weight:
- `Role { BUYER, SELLER, ADMIN }` — becomes `ROLE_BUYER` etc. in Spring Security.
- `Type { DEBIT, CREDIT }` — the ledger's direction.
- `DisputeReason`, `DisputeStatus`, `ResolutionType`, `OwnerType` — smaller but same pattern.

`EscrowStatus` is also *not* used as an enum with fields (no `isTerminal()` method). That is a gap: terminality is encoded in a `switch` in another class (`EscrowTransitionService`).

### F. Execution trace
`fundTransaction` → `transitionService.transition(tx, EscrowStatus.FUNDED, …)` → `transaction.setStatus(FUNDED)` → Hibernate writes `UPDATE escrow_transaction SET status='FUNDED', version=? WHERE id=?`. On read, Hibernate calls `EscrowStatus.valueOf("FUNDED")`.

### G. Alternatives
`String` + CHECK constraint; `int` constants; a `status` lookup table with FK; a sealed interface hierarchy of state objects.

### H. Trade-offs
Enum: type-safe, free `switch` exhaustiveness, cheap. But adding a state requires a code deploy, and the DB column has no CHECK constraint here — a bad manual `UPDATE` can insert `'FUNDEDD'` and blow up `valueOf` at read time.

### I. Failure scenario
Someone inserts `INSERT INTO escrow_transaction(status) VALUES ('RELEASED ')`. Later, `findByStatus(EscrowStatus.RELEASED)` misses it, and `GET /api/escrow/buyer` returns a row whose deserialization throws `IllegalArgumentException: No enum constant`. Response: 500 on the whole list.

### J/K. Interview
> **Q:** Why `EnumType.STRING` and not `ORDINAL`?
> **A:** `ORDINAL` stores the declaration index, so inserting or reordering a constant silently rewrites the meaning of every existing row — an unrecoverable data corruption. `STRING` stores the name; it costs a few bytes but the mapping is stable, human-readable in SQL, and safe under refactor.

> **Follow-up:** *Where would you put terminal-state logic?*
> **A:** On the enum itself — `RELEASED, REFUNDED, CANCELLED, EXPIRED` behind an `isTerminal()` method, so the scheduler and the state machine cannot disagree.

### L. Practice
Add (on paper) a method `public boolean isTerminal()` to `EscrowStatus` and list every file that could then delete its own terminal-status check. Expect ≥ 2 files.

---

## 1.2 `record` — immutable data carriers

### A. Basic idea
A `record` is a class whose fields are `final`, whose constructor, getters, `equals`, `hashCode`, and `toString` are generated. It is a *value*.

### B. Why it exists
DTOs, events, and read models are just bundles of data. Writing 80 lines of boilerplate invites bugs (a wrong `equals` silently breaks caching and sets).

### C. Analogy
A printed receipt. You can read it; you cannot edit it; two identical receipts for the same sale are "equal".

### D. Java foundation
Before records: `final` fields + constructor + getters + no setters. Records do it in one line and forbid mutation by design.

### E. RevertPay implementation

`dto/EscrowLedgerDetailsResponse.java` is the best example — a **nested record tree**:
```java
public record EscrowLedgerDetailsResponse(
        Long escrowId, String itemName, BigDecimal amount, EscrowStatus status,
        LocalDateTime createdAt, LocalDateTime shippedAt, LocalDateTime resolvedAt,
        String resolution, Participant buyer, Participant seller,
        List<LedgerMovement> ledgerMovements, List<StatusEvent> timeline,
        DisputeDetails dispute
) {
    public record Participant(Long userId, String name, String email) {}
    public record LedgerMovement(Long entryId, String accountNumber, String accountOwnerType,
                                 Long accountOwnerId, String type, BigDecimal amount,
                                 LocalDateTime createdAt, long referenceId) {}
    public record StatusEvent(Long eventId, String fromStatus, String toStatus,
                              Long actorId, String reason, LocalDateTime timestamp) {}
    public record DisputeDetails(Long disputeId, String reason, String description, String status,
                                 LocalDateTime createdAt, LocalDateTime resolvedAt,
                                 String sellerResponse, LocalDateTime respondedAt) {}
}
```
Used by `EscrowLedgerDetailsService.getDetails` and consumed by `TransactionDetailsModal.jsx`.

Also: `kafka/EscrowEvent.java` (a record — good), `exception/ApiErrorResponse.java` (a record), `AdminLedgerController.AdminLedgerResponse` (a record).

**Contrast:** `dto/EscrowInitiateResponse.java` is a mutable class with `@Getter @Setter` **and** bean-validation annotations on fields. That is a smell — validation belongs on *requests*, not on what the server returns.

### F. Execution trace
`EscrowLedgerDetailsController.getLedgerDetails` → service builds `new EscrowLedgerDetailsResponse(...)` → Jackson serializes records from their accessor methods (no getters needed) → JSON → `TransactionDetailsModal` reads `transaction.ledgerMovements`.

### G. Alternatives
Mutable POJO + Lombok `@Data`; Lombok `@Value`; `Map<String,Object>` (what `UserController.getMyAccount` does — type-unsafe).

### H. Trade-offs
Records are perfect for responses/events, wrong for entities (Hibernate needs mutable state and a no-arg constructor). Records also make Jackson deserialization of *requests* awkward if you need setters/validation ordering.

### I. Failure scenario
A field is added to the record but a client is cached on the old shape → nulls in the UI, not an exception. Records don't version themselves; contract discipline does.

### J/K. Interview
> **Q:** Why can't `EscrowTransaction` be a record?
> **A:** JPA needs (1) a no-arg constructor to instantiate from a `ResultSet`, (2) mutable fields so Hibernate can set generated ids and dirty-check changed values, and (3) non-final fields for `@Version` increments. Records give none of these. So the rule in this codebase is: **record for what leaves the system, class for what persists**.

> **Follow-up:** *`UserController.getMyAccount` returns `Map<String,Object>`. Defend or condemn.*
> **A:** Condemn. It loses the compile-time contract, the response cannot be documented by a schema, and a typo in a key becomes a silent missing field in React. It should be a record.

### L. Practice
Rewrite `UserController.getMyAccount`'s return as a `record MeResponse(UserInfo user, AccountInfo account, BigDecimal balance, List<LedgerEntry> ledger)` on paper. Note which nested types you need.

---

## 1.3 `switch` expressions (arrow form) — the state machine engine

### A. Basic idea
Modern `switch` *returns a value* and uses `->` so there is no fall-through and no `break`.

### B. Why it exists
A transition table written as `switch` is exhaustive: adding a new enum constant makes the compiler complain if the switch is a `switch` *expression* over the enum with no `default`.

### C. Analogy
A vending machine's button matrix: each row is current state, each action tells you the only legal next states.

### D. Java foundation
Old `switch` with `break` and accidental fall-through vs new arrow form that is an expression.

### E. RevertPay implementation
`escrow/EscrowTransitionService.java`:
```java
private boolean isValid(EscrowStatus cur_status, EscrowStatus newStatus){
    return switch (cur_status){
        case PAYMENT_INITIATED ->
                newStatus == EscrowStatus.CREATED
                        || newStatus == EscrowStatus.CANCELLED
                        || newStatus == EscrowStatus.EXPIRED;

        case CREATED -> newStatus == EscrowStatus.FUNDED;
        case FUNDED  -> newStatus == EscrowStatus.SHIPPED;
        case SHIPPED -> newStatus == EscrowStatus.RELEASED
                        || newStatus == EscrowStatus.UNDER_REVIEW;
        case UNDER_REVIEW -> newStatus == EscrowStatus.RELEASED
                        || newStatus == EscrowStatus.REFUNDED;
        case CANCELLED, EXPIRED, RELEASED, REFUNDED -> false;
    };
}
```
This is a **whitelist**: anything not listed is illegal. Note there is no `default` — that is deliberate and good, because a ninth status added tomorrow forces a compile error until the author decides its transitions.

The whole transition method:
```java
public void transition(EscrowTransaction transaction, EscrowStatus new_status,
                       Long actorId, String reason) throws InvalidTransitionException {
    EscrowStatus cur_status = transaction.getStatus();
    if (!isValid(cur_status, new_status)) {
        throw new InvalidTransitionException("Invalid transition: " + cur_status + " -> " + new_status);
    }
    transaction.setStatus(new_status);
    logService.logTransition(transaction, cur_status, new_status, actorId, reason);
}
```

It is tested exhaustively by `EscrowTransitionServiceTest` which builds the same table independently and asserts **every** from/to pair (9×9 = 81) either succeeds or throws.

### F. Execution trace
Buyer calls `POST /api/escrow/5/fund` on a `CREATED` escrow:
`fundTransaction` → `transitionService.transition(tx, FUNDED, buyerId, "Escrow funded successfully")` → `isValid(CREATED, FUNDED)` → `true` → `setStatus(FUNDED)` → `logTransition(...)` inserts `escrow_status_log(from=CREATED,to=FUNDED,actor=buyerId)`. Caller then saves the escrow.

### G. Alternatives
A `Map<EscrowStatus, Set<EscrowStatus>>` table; a `boolean canTransitionTo(EscrowStatus next)` method on the enum; a Spring StateMachine library; a DB-driven transition table.

### H. Trade-offs
`switch` = compile-time exhaustiveness, zero allocation, trivially unit-testable. `Map` = data-driven, could be loaded from config/DB for hot changes, but loses the compiler check. A library (Spring Statemachine) adds listeners/persistence but is heavy for 9 states.

### I. Failure scenario
If someone edits `case FUNDED ->` to allow `RELEASED` directly, money could leave escrow without shipping. Only the state machine stands between a bug and a lost shipment — which is why the exhaustive test matters more here than anywhere else.

### J/K. Interview
> **Q:** Where is the "illegal transition" rejected, and what HTTP status does the client see?
> **Q (harder of the two):** *Actually, trace it.*
> **A:** `EscrowTransitionService.transition` throws `InvalidTransitionException extends RuntimeException`. `GlobalExceptionHandler` has no handler for it, so the catch-all `@ExceptionHandler(Exception.class)` returns **500** with `"An unexpected error occurred"`. That is a defect: an illegal client-driven transition is a **409 Conflict** (or 422), not a server error. To fix: add `@ExceptionHandler(InvalidTransitionException.class)` → `HttpStatus.CONFLICT`. Note there are **two** classes named `InvalidTransitionException` in the repo (`escrow/` and `exception/`), and only the `escrow` one is thrown — a real trap.

> **Follow-up:** *What does the state machine not protect?* 
> **A:** It validates *transitions*, not *actors* or *amounts*. Actor checks live in `ResourceOwnershipService` + service code, and amounts are validated in `LedgerService.transfer`. Three different places — which is why the money path is hard to reason about.

### L. Practice
Write the transition diagram from `isValid` as a table with columns `from | allowed-to | who triggers it (service method) | does money move?`. You should end with 10 rows. Two rows move money on the *release* path and one on *refund*; find them.

---

## 1.4 `Optional<T>` — "maybe absent" in the type

### A. Basic idea
`Optional<T>` is a box that either holds a `T` or is empty. It makes "this might not exist" visible in the method signature instead of a possible `NullPointerException`.

### B. Why it exists
`findById` can legitimately find nothing. Returning `null` forces every caller to remember to check. `Optional` forces the decision at the call site.

### C. Analogy
A locker key: either there is something inside, or the locker is empty. You are told which before you reach in.

### D. Java foundation
You know `null` and `if (x != null)`. `Optional` formalises that with `orElseThrow`, `map`, `orElse`.

### E. RevertPay implementation

Repository returns:
```java
// escrow/EscrowRepository.java
Optional<EscrowTransaction> findByIdempotencyKey(String idempotencyKey);
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT e FROM EscrowTransaction e WHERE e.id = :id")
Optional<EscrowTransaction> findByIdForUpdate(@Param("id") Long id);
```
Consumed with `orElseThrow`:
```java
EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id)
        .orElseThrow(() -> new RuntimeException("Escrow not found"));
```

Clean `Optional` chaining in `security/ResourceOwnershipService.isBuyer`:
```java
return escrowRepository.findById(escrowId)
        .map(EscrowTransaction::getBuyer)
        .map(buyer -> buyer.getId().equals(user.getId()))
        .orElse(false);
```

**Anti-patterns present in the repo:**
- `EscrowRepository.findById(long escrowId)` returns a **raw `EscrowTransaction`** (declared next to `JpaRepository`'s `Optional<T> findById(ID)`). Dueling signatures with different nullability for the same operation.
- `AccountController.findAcc` returns `Optional<Account>` **as a JSON body** — the client will receive `{}` or `{"present":true}`-shaped output depending on Jackson's accessors, never what you want. Controllers should unwrap.
- `accountService.findByAccountNumber(acc_no).get()` in `AccountController.findBalance` — `.get()` without check → `NoSuchElementException` → 500.

### F. Execution trace
`POST /api/escrow/999/fund` → `findById(999)` → empty → `orElseThrow(RuntimeException("Transaction not found"))` → `GlobalExceptionHandler` catch-all → 500 `"An unexpected error occurred"`. A missing resource becomes a server error. Should be `ResponseStatusException(HttpStatus.NOT_FOUND)` or a handled `ResourceNotFoundException` → 404.

### G. Alternatives
`null` + null-checks; `Optional`; a `Result`/`Either` type; `@Nullable` annotations; throwing from repositories.

### H. Trade-offs
`Optional` is a *return* type — do not use it for fields (it is not `Serializable`, JPA cannot map it) or parameters. It costs one allocation per call; negligible. `.get()` erases the whole benefit.

### I. Failure scenario
`getBalance` on a typo'd account number: `findByAccountNumber("ACC999").get()` → `NoSuchElementException` → 500. The correct behaviour is 404 with a message; the user sees "Something went wrong".

### J/K. Interview
> **Q:** Why is `Optional` wrong as an entity field?
> **A:** JPA maps columns, not wrappers; `Optional` is not `Serializable`, has no default constructor, and Hibernate would need a converter. The idiomatic alternative is a nullable column plus a repository method that returns `Optional`.

> **Follow-up:** *`Optional.get()` — what's the rule?*
> **A:** Never in production code. Use `orElseThrow` with a domain exception so the failure is intentional and mapped to an HTTP status.

### L. Practice
Fix on paper: `AccountController.findBalance` (unwrap safely, 404) and `AccountController.findAcc` (return `ResponseEntity<Account>`).

---

## 1.5 Generics — `JpaRepository<Entity, IdType>`

### A. Basic idea
Generics let a class work for many types while the compiler keeps them apart. `JpaRepository<EscrowTransaction, Long>` means "a repository of escrows keyed by `Long`", and `findById` is typed to return `Optional<EscrowTransaction>`.

### B. Why it exists
Without generics you'd write `Object findById(Object id)` and cast at every call — the exact bug class `ClassCastException` that generics eliminate.

### C. Analogy
A labelled parts bin: the label says what's inside, so you don't reach into the "10mm bolts" bin and pull out a washer.

### D. Java foundation
`List<String>` vs raw `List`. `Map<Key,Value>`. Type erasure: generic info disappears at runtime.

### E. RevertPay implementation
Every repository extends `JpaRepository` with concrete type arguments:
```java
public interface EscrowRepository extends JpaRepository<EscrowTransaction, Long> { … }
public interface AccountRepository extends JpaRepository<Account, Long> { … }
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> { … }
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> { … }
```
Note the last one: `UUID` key — Java generics handle it with no extra code, which is exactly the point.

`KafkaTemplate<String, Object>` in `EscrowEventProducer`/`OutboxPublisher` is a **generics smell**: the value type is `Object`, so any object can be sent and the consumer side has no type guarantee. Compare `KafkaTemplate<String, EscrowEvent>` which would be self-documenting.

### F. Execution trace
`escrowRepository.findByBuyerId(id)` — Spring Data reads the interface's generic parameters, resolves `EscrowTransaction`, derives the JPQL `select e from EscrowTransaction e where e.buyer.id = ?1`, and returns `List<EscrowTransaction>` with no cast in your code.

### G. Alternatives
Raw `JpaRepository` + casts; hand-written DAO with `EntityManager`; `JdbcTemplate` + `RowMapper`.

### H. Trade-offs
Generics give compile-time safety for free but are erased at runtime, so you cannot do `if (entity instanceof T)`. Spring Data's derived-query magic depends on *parameter names* matching *property names* — a rename silently changes the SQL (or fails at startup).

### I. Failure scenario
Rename `EscrowTransaction.buyer` to `purchaser` and `findByBuyerId` fails at **application startup** with `PropertyReferenceException`, not at compile time. That is the price of derived queries.

### J/K. Interview
> **Q:** How does Spring Data know what SQL to run for `findByStatusAndAutoReleaseAtLessThanEqual`?
> **A:** It parses the method name into a `PartTree`: `Status` → property, `And` → conjunction, `AutoReleaseAt` → property, `LessThanEqual` → operator, producing `where e.status = ?1 and e.autoReleaseAt <= ?2`. The mapping is validated at context startup.

> **Follow-up:** *Where would a derived query be a bad idea?*
> **A:** When the predicate set is dynamic (search filters) or spans several joins — you get `findByXAndYAndZOr...` monsters. Use `@Query` with JPQL (as this repo does for `calculateBalance`) or Specifications/Criteria.

### L. Practice
Look at `EscrowRepository` and mark each method: derived (name-parsed) or explicit (`@Query`). Then explain why `findByIdForUpdate` *must* be explicit.

---

## 1.6 `BigDecimal` — money is not a `double`

### A. Basic idea
`BigDecimal` is an arbitrary-precision decimal. `0.1 + 0.2` is exactly `0.3`, not `0.30000000000000004`.

### B. Why it exists
`double`/`float` are binary fractions; most decimal amounts have no exact binary representation, so cents drift. In a ledger, drift means your books never balance.

### C. Analogy
Rupees-and-paise are counted in whole paise. `double` tries to store 1/3 of a paise and never finishes.

### D. Java foundation
`int`/`long` for whole numbers; `float`/`double` for approximate; `BigDecimal` for exact decimal.

### E. RevertPay implementation
`escrow/EscrowTransaction.java`: `private BigDecimal amount;`
`ledger/LedgerEntry.java`: `private BigDecimal amount;`
`ledger/LedgerService.transfer` compares with `compareTo`, never `==`:
```java
if (amount.signum() <= 0) throw new IllegalArgumentException("Transfer amount must be greater than zero");
BigDecimal balance = ledgerEntryRepository.calculateBalance(lockedSource.getId());
if (balance.compareTo(amount) < 0) throw new IllegalArgumentException("Insufficient available balance");
```
Balance derivation in SQL (`LedgerEntryRepository.calculateBalance`):
```sql
SELECT COALESCE(SUM(CASE WHEN le.type = com.revertpay.ledger.Type.CREDIT
                         THEN le.amount ELSE -le.amount END), 0)
FROM LedgerEntry le WHERE le.account.id = :accountId
```
`COALESCE(...,0)` matters: `SUM` over zero rows is `NULL`, and `NULL` + `BigDecimal` → NPE.

Validation on the request DTO:
```java
@NotNull @Positive
@Digits(integer = 12, fraction = 2, message = "Amount must have at most 12 integer digits and 2 decimal places")
private BigDecimal amount;
```

**Also correct:** the idempotency fingerprint normalises scale — `req.getAmount().stripTrailingZeros().toPlainString()` — so `100`, `100.0`, and `100.00` hash identically. Without that, a retry with a different JSON scale would look like a *different* request and be rejected as a conflict.

### F. Execution trace
`fundTransaction` → `ledgerService.transfer(buyer, escrowAccount, amount, txId)` → lock both accounts → `calculateBalance(buyerAccount)` returns e.g. `5000.00` → `compareTo(5000.00)` → `0` → not `< 0` → allowed → `doDebit` (5000.00) + `doCredit` (5000.00).

### G. Alternatives
`long` cents; `BigDecimal`; a money value object (`Money(amount, currency)`); DECIMAL column + DB-side arithmetic only.

### H. Trade-offs
`BigDecimal` is exact but heavier and needs a *scale policy*. This repo never sets a scale on writes, so you can end up with `100.0` in one row and `100.00` in another — harmless for sums and comparisons (`compareTo` ignores scale), dangerous for `equals`. There is also **no currency column**: one global currency (INR in the UI formatter).

### I. Failure scenario
Using `equals` instead of `compareTo`: `new BigDecimal("100.0").equals(new BigDecimal("100.00"))` is `false`. If a validation rule said "amount must equal the escrow amount" with `equals`, it would reject valid payments. This repo is careful and uses `compareTo` in `LedgerService`.

### J/K. Interview
> **Q:** Why not `double` for money?
> **A:** IEEE-754 cannot represent most decimal fractions exactly; repeated additions accumulate error and balances fail reconciliation. `BigDecimal` is exact decimal arithmetic, and paired with `DECIMAL(19,2)`-style columns it survives round-trips. And `equals` compares scale, so you compare with `compareTo`.

> **Follow-up:** *What's still missing for real money?*
> **A:** A currency field and per-currency accounts, an explicit rounding policy on every write, and DB-level `CHECK (amount > 0)`. Right now `amount > 0` is enforced only in Java (`LedgerService`), so a direct SQL insert can create a negative entry.

### L. Practice
Given entries `+5000.00`, `-1500.5`, `+0.000`, what does `calculateBalance` return and what does the Java loop in `AccountController.findBalance` return? Are they equal by `equals`? By `compareTo`?

---

## 1.7 `HexFormat` + `MessageDigest` — deterministic fingerprints

### A. Basic idea
`MessageDigest.getInstance("SHA-256")` turns any byte array into a fixed 32-byte fingerprint. `HexFormat.of().formatHex(bytes)` renders it as 64 readable characters.

### B. Why it exists
Two requests are "the same" if their *content* is the same. Hashing content gives a compact, comparable, non-reversible identity.

### C. Analogy
A wax seal on an envelope: same contents → same seal. Change one character → completely different seal.

### D. Java foundation
`byte[]`, `String.getBytes(StandardCharsets.UTF_8)` (always specify the charset), checked exceptions.

### E. RevertPay implementation
`EscrowService.generateRequestHash`:
```java
private String generateRequestHash(EscrowInitiateRequest req){
    try{
        String payload = req.getSellerAccountNumber() + "|" +
                         req.getAmount().stripTrailingZeros().toPlainString() + "|" +
                         req.getItemName();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash);
    } catch(NoSuchAlgorithmException e){
        throw new IllegalStateException("Unable to request hash ", e);
    }
}
```
`user/PasswordResetService` uses the same pattern for reset tokens — but crucially it hashes a **random** token, not user data, so it is a *lookup key without storing the secret*.

### F. Execution trace
Client sends `{sellerAccountNumber:"ACC21", itemName:"Laptop", amount:100.00}` with `Idempotency-Key: u1`.
→ `payload = "ACC21|100|Laptop"` → SHA-256 → `9f2c…` → stored in `requestHash`.
Retry with `amount:100.0` → `stripTrailingZeros()` → `"100"` → **same hash** → replay detected, no duplicate escrow.

### G. Alternatives
Compare full request bodies after loading the row; store a JSON canonical form; `Objects.hash` (too weak/collision-prone); HMAC.

### H. Trade-offs
Concatenation with `|` is fragile: `("A|B", "C")` and `("A", "B|C")` would collide — here only `itemName` is free text at the end, so it is *accidentally* safe, but the pattern is a landmine. Canonical JSON (sorted keys) is the robust version.

### I. Failure scenario
If `generateRequestHash` were called *after* mutating the DTO (e.g. trimming the item name), the hash would differ from what the client sent and every retry would be a false conflict.

### J/K. Interview
> **Q:** Why hash the reset token before storing it?
> **A:** If the `password_reset_tokens` table leaks, a plaintext token is an account takeover. Storing `SHA-256(token)` means the attacker holds only a hash, and lookups still work because the token has 256 bits of entropy (`SecureRandom`, 32 bytes) — no rainbow table can be precomputed for high-entropy input.

> **Follow-up:** *Why not BCrypt for the reset token, as for passwords?*
> **A:** BCrypt is deliberately slow and salted, which prevents brute force of *low-entropy* secrets like passwords. A 256-bit random token has nothing to brute force, so a fast hash is correct and keeps the lookup indexable (`findByTokenHash` is a unique lookup — BCrypt's per-row salt makes indexed lookup impossible).

### L. Practice
Modify the payload separator in your head to a comma. Construct two *different* (account, item) pairs that now collide.

---

## 1.8 Lombok — and where it hides bugs

### A. Basic idea
Lombok is an annotation processor: `@Getter`, `@Setter`, `@NoArgsConstructor`, `@RequiredArgsConstructor`, `@NonNull`, `@Slf4j` generate code at compile time.

### B. Why it exists
`@RequiredArgsConstructor` generates a constructor taking every `final` field — which is exactly what Spring constructor injection wants.

### C. Analogy
A stencil: same pattern drawn every time, perfectly, so you can't forget a getter.

### D. Java foundation
Annotation processing happens before compilation; the generated methods are real bytecode.

### E. RevertPay implementation
`@RequiredArgsConstructor` on services is the idiom:
```java
@Service
@RequiredArgsConstructor
public class LedgerService {
    private final LedgerEntryRepository ledgerEntryRepository;
    private final AccountRepository accountRepository;
}
```
→ Spring sees a single constructor and injects both beans.

`@Getter @Setter @NoArgsConstructor` on entities; `@NonNull` on `Account`/`LedgerEntry`/`User` fields to force null checks in generated constructors.

**Bugs hiding here:**
- `AccountService` has `private final LedgerService ledgerService;` **and** an explicit constructor that also takes it — fine. But `AuthService` declares `private final BCryptPasswordEncoder legacyBcrypt = new BCryptPasswordEncoder();` — a *non-final-injected* field that `@RequiredArgsConstructor` **excludes**. That's intentional, and it silently bypasses Spring's encoder — a deliberate legacy path, but it means password policy is applied by two different objects.
- `LedgerEntry` uses `@NonNull` on `account`, `type`, `amount` **and** declares `@ManyToOne` on `account`. Mixing Lombok null checks with JPA field access is fine, but `@NonNull` is not a substitute for `@Column(nullable=false)`; here the DB column is created **nullable** (no `nullable=false` on the ledger fields), so the null check lives only in Java.
- Records + Lombok `@Getter` (seen on `EscrowLedgerDetailsResponse`? no — clean). But `dto/EscrowInitiateResponse` has `public` fields **and** `@Getter @Setter`: both work, which is exactly the kind of ambiguity that bites during refactor.

### F. Execution trace
Compile `LedgerService` → Lombok generates `public LedgerService(LedgerEntryRepository, AccountRepository)` → component scan instantiates it → constructor injection.

### G. Alternatives
Write constructors by hand (verbose, unambiguous); Java 16 records for DTOs; Kotlin data classes; MapStruct for mappers.

### H. Trade-offs
Lombok cuts noise but couples you to an IDE plugin and to generated-code debugging (stack traces point at generated lines). `@Data` on an **entity** is dangerous: generated `equals`/`hashCode` over lazy associations can trigger N+1 queries and break `Set` semantics. This repo wisely uses `@Getter @Setter` on entities, not `@Data`.

### I. Failure scenario
Adding a `log` field or a second constructor to a `@RequiredArgsConstructor` class changes what Spring injects; with two constructors and no `@Autowired`, Spring fails at startup with `No default constructor found`.

### J/K. Interview
> **Q:** Why do entities have `@NoArgsConstructor`?
> **A:** Hibernate instantiates entities via the no-arg constructor using reflection and then populates fields; without it, `InstantiationException` at read time.

> **Follow-up:** *Why not `@Data` on `EscrowTransaction`?*
> **A:** `@Data` generates `equals`/`hashCode` over all fields including `buyer` and `seller` — two lazy proxies. Calling `hashCode` outside a session could hit the DB, or the proxies compare by identity and break. Entities should use identity equality, and mutable entities shouldn't be hash keys.

### L. Practice
List every `@NonNull` field in `Account` and `LedgerEntry` that has **no** matching `@Column(nullable = false)`. You should find at least five, all on `LedgerEntry`.

---

## 1.9 Collections, streams, and `HashMap` — the read path

### A. Basic idea
`List` = ordered, duplicates allowed. `Map` = keyed lookup. Streams = declarative pipeline over a collection.

### B. Why it exists
Aggregation and projection without manual loops.

### C. Analogy
Streams are an assembly line: `filter` removes rejects, `map` reshapes, `reduce` combines.

### D. Java foundation
`for` loops, `Collections.sort`, then lambdas and `Stream`.

### E. RevertPay implementation

`AdminLedgerController.getHoldingAccount` is the best stream example:
```java
List<LedgerEntry> entries = ledgerEntryRepository.findByAccountId(holding.getId());

BigDecimal totalCredits = entries.stream()
        .filter(entry -> entry.getType() == Type.CREDIT)
        .map(LedgerEntry::getAmount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);

BigDecimal totalDebits = entries.stream()
        .filter(entry -> entry.getType() == Type.DEBIT)
        .map(LedgerEntry::getAmount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);

return new AdminLedgerResponse(..., entries.size(),
        entries.stream()
               .sorted((a,b) -> Long.compare(b.getEntry_id(), a.getEntry_id()))
               .limit(20).toList());
```
Two full passes over a list that could be arbitrarily long — an **in-memory aggregation over an unbounded query**. Correct, but the endpoint degrades linearly with account history. The SQL already knows how to do this (`calculateBalance`); a `GROUP BY type` query would return both sums in one round trip.

`EscrowLedgerDetailsService.getDetails` uses streams to project entities into record DTOs:
```java
List<LedgerMovement> movements = ledgerEntryRepository
        .findByReferenceIdOrderByCreatedAtAsc(escrowId)
        .stream().map(this::toLedgerMovement).toList();
```

`UserController.getMyAccount` uses a `HashMap<String,Object>` response with a manual debit/credit loop — the type-unsafe variant of the same aggregation.

### F. Execution trace
`GET /api/admin/ledger/holding` → controller → `findByAccountId` (one SQL) → two streams in memory → `AdminLedgerResponse` record → JSON.

### G. Alternatives
SQL `GROUP BY`; `Collectors.partitioningBy`; `Collectors.teeing` (one pass, two results).

### H. Trade-offs
Streams read better but hide allocation and iteration count; on hot paths and large result sets, push the work into the database. `.toList()` (Java 16+) returns an unmodifiable list — good, but surprises code that expects to mutate.

### I. Failure scenario
`HOLDING` account has 500k ledger entries. `GET /api/admin/ledger/holding` loads all 500k into the JVM heap, twice. Under Kubernetes's 1Gi limit, that is an OOM kill — and `@Scheduled` rows in the same pod die with it.

### J/K. Interview
> **Q:** When is a stream the wrong tool?
> **A:** When the aggregation is expressible in SQL and the row count is unbounded — you pay network + heap cost for work the database does with an index. Here `AdminLedgerController` should use `SELECT type, SUM(amount) FROM ledger_entry WHERE account_id = ? GROUP BY type`.

> **Follow-up:** *`reduce` vs `collect`?*
> **A:** `reduce` is for immutable combination (as here — `BigDecimal` is immutable, so `BigDecimal::add` with `BigDecimal.ZERO` identity is correct and parallel-safe). `collect` is for mutable containers (`StringBuilder`, `List`) where you must supply supplier/accumulator/combiner.

### L. Practice
Rewrite the two `reduce` calls as a single SQL query and note what changes in `AdminLedgerResponse`.

---

## 1.10 Immutability and thread safety — the honest picture

### A. Basic idea
An immutable object cannot change after construction, so any number of threads can read it without coordination.

### B. Why it exists
Shared mutable state is where concurrency bugs live. Escrow rows are mutated by *requests*, *two schedulers*, and *admin actions* simultaneously.

### C. Analogy
A printed ledger page (immutable) vs a whiteboard (mutable, needs a rule about who holds the marker).

### D. Java foundation
`final` fields, defensive copies, `String` immutability, `Collections.unmodifiableList`.

### E. RevertPay implementation — what's actually true

**Immutable-ish:** `LedgerEntry` is *append-only by convention*, never updated (no code path calls `setAmount` on an existing entry). That is the single most important thread-safety property in the app: the ledger is a **log**, not a mutable balance.

**Mutable and shared:**
- `EscrowTransaction` — mutated by 6+ service methods. Protected by pessimistic row locks in some methods, **not all** (see Phase 7).
- `Account` — mutated? No: only `createdAt` on persist. Balance is derived. So `Account` is effectively immutable after creation.

**Not thread-safe at all:**
- `EscrowService.transactionRequest` — read-then-write on `idempotencyKey` with no lock and no transaction.
- `AccountService.createAccount` — `existsByAccountNumber` then `save` (check-then-act) in `createEscrowHoldingAccount`.
- `RateLimitService.isAllowed` — `INCR` then `EXPIRE` in two commands; if the process dies between them the key never expires (a real Redis bug pattern).

**"Thread safety" that is actually borrowed:** every request runs on a different thread from Tomcat's pool; `@Transactional` gives each thread its own `EntityManager` (thread-bound, not shared). Services are singletons but **stateless** (only `private final` collaborators), which is the actual reason this app works under concurrency. The moment someone adds `private int counter;` to `EscrowService`, correctness dies.

### F. Execution trace
Two Tomcat threads call `fundTransaction` on the same escrow id. Each gets its own connection + `EntityManager`. Thread A takes the row lock; Thread B blocks in PostgreSQL at `SELECT … FOR UPDATE`. But `fundTransaction` uses plain `findById`, so **there is no row lock here** — both read `CREATED`, both call `LedgerService.transfer` (which locks *accounts*, serialising the money step), then both `setStatus(FUNDED)`. `@Version` makes the second `UPDATE` fail with `OptimisticLockException` → 500. Money: protected by the account locks + balance check. UX: 500. → Phase 7 drills this properly.

### G. Alternatives
Immutable domain objects + copy-on-write; event sourcing; `synchronized`/`ReentrantLock` (single JVM only); distributed locks; DB constraints.

### H. Trade-offs
DB locks are the only thing that works across replicas (this app plans for 2+ pods in K8s). In-JVM locks give false confidence the moment you scale horizontally — which is precisely why the README's Redis lock idea exists, even though it isn't wired in.

### I. Failure scenario
Two requests fund the same escrow concurrently. Both pass the `status != CREATED` check. Both debit the buyer. Both credit escrow. Result: **double-funded escrow** unless the account locks + balance check catch it (they do catch the *balance*, not the *duplicate*), and `@Version` rejects one write — after the ledger rows were already inserted in that transaction, which then rolls back. So the money is *probably* safe, but only because two unrelated mechanisms happen to overlap. That's luck, not design.

### J/K. Interview
> **Q:** Is this application thread-safe? Defend it.
> **A:** Partly, and by three different mechanisms that weren't designed together: (1) Spring services are stateless singletons, so there is no shared mutable state *inside* the app; (2) all money movement goes through `LedgerService.transfer`, which takes `PESSIMISTIC_WRITE` locks on both accounts in ascending id order, serialising the critical section and avoiding ABBA deadlocks; (3) `@Version` on `EscrowTransaction` adds optimistic protection for the state row. The gaps are the methods that read the escrow with plain `findById` (`fundTransaction`, `shipTransaction`, `Underreview`) and the non-transactional `transactionRequest`, where a check-then-act race can still produce a duplicate or a confusing 500.

> **Follow-up:** *What single change would most improve this?*
> **A:** Make every escrow mutation use `findByIdForUpdate` **inside** `@Transactional`, and route all of them through `EscrowTransitionService` so the `status` predicate and the lock are always in the same place. That converts "probably safe" into "provably serialised per escrow".

### L. Practice
Find every `escrowRepository.findById(` call in `EscrowService`. For each, decide: should it be `findByIdForUpdate`? Write the list with a one-line reason.

---

## Phase 1 completion checklist

- [ ] I can explain why `EnumType.STRING` beats `ORDINAL` with a data-corruption example.
- [ ] I can explain why entities are classes and responses are records.
- [ ] I can write the transition table from `EscrowTransitionService` and say where `InvalidTransitionException` becomes a 500.
- [ ] I can say why `Optional.get()` in `AccountController.findBalance` is a bug.
- [ ] I can explain `stripTrailingZeros()` in the idempotency hash.
- [ ] I can explain what "the ledger is append-only" does for thread safety.
- [ ] I can name the three thread-safety mechanisms in this app and their gaps.

**Next:** [[Phase 2 - Spring Boot Internals]] — we answer the Phase 0 practice questions there, then go into the IoC container.
