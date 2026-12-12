# Phase 15 — Resume Claim Verification (Testing as the Primary Goal)

← [[00 Home]] | Related: [[Phase 12 - Failure Scenarios]], [[Weakness Register]]

> Method: every resume claim was mapped to a **specific test class**, then to the **exact assertion** that makes the claim true. Claims that had no test were marked ❌ and either fixed or rewritten to match reality.

---

## 1. Claim-by-claim audit

### Claim 1 — concurrency

> "Eliminated double-release races with optimistic (@Version) + pessimistic row locking and post-lock status re-checks; a 50-thread test proves one release succeeds and two ledger postings write."

| Sub-claim | Evidence | Verdict |
|---|---|---|
| 50 threads | `EscrowConcurrentReleaseTest`: `int requestCount = 50`, `CountDownLatch ready/start` gate | ✅ |
| exactly one release succeeds | `assertEquals(1, successes)` | ✅ |
| exactly two ledger postings | `assertEquals(2, entries.size())` + one DEBIT + one CREDIT | ✅ |
| post-lock status re-checks | `confirmEscrow` → `findByIdForUpdate` → `status != SHIPPED` throw | ✅ |
| **pessimistic** row locking is what prevents the double release | `findByIdForUpdate` (`PESSIMISTIC_WRITE`) + `LedgerService.transfer` account locks | ✅ |
| **optimistic `@Version`** contributes | `@Version` exists on `EscrowTransaction`, but **no test exercises it** (`grep OptimisticLock` in tests → 0 hits). On this path the pessimistic lock wins first, so `@Version` never fires. | ⚠️ **overstated** |

**Fix the wording, not the code:**

> "Eliminated double-release races with `PESSIMISTIC_WRITE` row locks plus a post-lock status re-check, with `@Version` as a second layer; a 50-thread latch-synchronised test proves exactly one release succeeds and exactly one DEBIT + one CREDIT pair is written."

If you want the word "optimistic" to be earned, add a test that *forces* the optimistic path — i.e. two concurrent `findById` (unlocked) reads followed by `save`. That is exactly the gap in `fundTransaction`. Suggest:

```java
// Forces the @Version collision: no pessimistic lock is taken in fundTransaction.
@Test
void concurrentFundOnSameEscrowShouldNeverDoublePost() { ... }
```

### Claim 2 — ledger

> "Built an immutable double-entry ledger (BigDecimal, no stored balance) with automated tests asserting debits equal credits across fund, release, and refund workflows."

| Sub-claim | Evidence | Verdict |
|---|---|---|
| `BigDecimal` | `LedgerEntry.amount`, `compareTo` everywhere | ✅ |
| no stored balance | no column; `calculateBalance` aggregate | ✅ |
| tests assert debits equal credits | `LedgerDoubleEntryTest` (**new**) | ✅ |
| …across **fund / release / refund** | `LedgerDoubleEntryTest.FundWorkflow / ReleaseWorkflow / RefundWorkflow` (**new**) | ✅ |
| **"immutable"** | `LedgerEntry` is `@Getter @Setter`; append-only is a *convention* with no DB guard | ❌ **overstated** |

**Fix the wording:**

> "Built an **append-only** double-entry ledger: entries are never updated or deleted by application code, balances are derived (`SUM(credit) − SUM(debit)`), never stored, and `BigDecimal` is used throughout. Tests assert the two-row equality invariant across fund, release and refund."

Do not say "immutable" — an interviewer will ask "what stops an UPDATE?" and the honest answer is "nothing but code review". Say *append-only*, and offer the hash-chain / `REVOKE UPDATE` as the hardening step.

### Claim 3 — idempotency

> "Made escrow initiation retry-safe via Idempotency-Key + SHA-256 request fingerprint: duplicate requests replay the original response and mismatched payloads return HTTP 409."

| Sub-claim | Evidence | Verdict |
|---|---|---|
| key + SHA-256 fingerprint | `EscrowService.generateRequestHash`, unique column | ✅ |
| replay returns the original response | `findByIdempotencyKey` → hash match → `buildInitiateResponse(previous)` | ✅ (untested until now) |
| **mismatched payload returns 409** | was **500** — `ResponseStatusException` swallowed by the catch-all | ✅ **after fix** |
| test proving 409 | `EscrowInitiateIdempotencyTest.mismatchedPayloadReturnsConflict` (**new**) | ✅ |

**Code fix delivered** (`GlobalExceptionHandler`):

```java
@ExceptionHandler(ResponseStatusException.class)
public ResponseEntity<Map<String, Object>> handleResponseStatus(
        ResponseStatusException ex, HttpServletRequest request) {
    HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
    if (status == null) status = HttpStatus.INTERNAL_SERVER_ERROR;
    return buildErrorResponse(status, ex.getReason() != null ? ex.getReason() : status.getReasonPhrase(), request);
}
```

**Also delivered, same root cause:** `InvalidTransitionException` → 409, `ObjectOptimisticLockingFailureException` → 409, `DataIntegrityViolationException` → 409, and the catch-all now **logs**.

### Claim 4 — auth

> "Enforced JWT + RBAC with per-escrow ownership checks (owning buyer, assigned seller, dispute parties); integration tests confirm non-owners cannot fund or confirm delivery."

| Sub-claim | Evidence | Verdict |
|---|---|---|
| JWT + RBAC | `JwtAuthenticationFilter`, `hasRole(...)` | ✅ |
| per-escrow ownership | `ResourceOwnershipService` + SpEL `@PreAuthorize` | ✅ |
| owning buyer / assigned seller / dispute parties | `isBuyer`, `isSeller`, `canAccessDispute` | ✅ |
| **integration tests** confirm non-owners cannot fund / confirm | was a **Mockito unit test of the helper only**; no HTTP, no filter chain, no 403 assertion | ❌ → ✅ **`EscrowAuthorizationIntegrationTest` (new)** |

New test goes through **real MockMvc → Spring Security chain → `@PreAuthorize` SpEL → controller** with real signed JWTs, and asserts:

| Case | Expected |
|---|---|
| owning buyer funds own escrow | 200 |
| stranger funds | **403** |
| assigned seller funds | **403** |
| anonymous funds | **401** |
| stranger confirms delivery | **403** |
| seller confirms delivery | **403** |
| buyer ships | **403** |
| stranger raises dispute | **500 today** — pinned deliberately; flips to 403 when `@PreAuthorize` is added |

**Fix the wording:** "integration tests" is now true. Before this change it was a unit test, and calling it integration was the kind of claim a careful interviewer catches in one question: *"show me the MockMvc call"*.

### Claim 5 — state machine + test count

> "Automated the escrow lifecycle with an audited state machine, buyer/seller/admin dispute workflow, and scheduled auto-release, backed by 22 JUnit/Mockito tests."

| Sub-claim | Evidence | Verdict |
|---|---|---|
| audited state machine | `EscrowTransitionService` + `escrow_status_log`, exhaustively tested over all 81 pairs | ✅ strongest part of the project |
| dispute workflow | `DisputeService` + `DisputeController` (3 statuses, 3 endpoints) | ✅ |
| scheduled auto-release | `EscrowScheduler` + `EscrowAutoReleaseTest` + `EscrowAutoReleaseConcurrencyTest` | ✅ |
| "22 tests" | actual count was **32**, now **58** | ✅ understated — raise it |
| "JUnit/**Mockito**" | 8 were `@SpringBootTest`, not Mockito | ⚠️ mixed — say "JUnit 5 + Mockito, including Testcontainers/H2-backed integration tests" |

**Fix the wording:** "backed by 58 automated tests spanning pure unit, Mockito, and Spring slice/integration tests" — accurate, and more impressive than 22.

---

## 2. What was actually shipped this phase

| File | Change | Purpose |
|---|---|---|
| `exception/GlobalExceptionHandler.java` | +4 handlers, logging in catch-all | Makes claim 3 true; kills a whole class of misleading 500s |
| `dispute/DisputeController.java` | `@Valid` on `DisputeRequest`, `DisputeSellerResponse` | Annotations were present but inert |
| `pom.xml` | H2 (test scope), testcontainers-core | Enables a hermetic default test run |
| `test/resources/application-test.properties` | H2 in PG mode, fixed JWT secret, Kafka/Redis/mail inert | `mvn test` on a clean machine |
| `test/resources/application-test-postgres.properties` | real-DB profile for lock tests | correct concurrency semantics |
| `test/support/AbstractIntegrationTest.java` | Testcontainers base class + `@DynamicPropertySource` | one container per JVM |
| `test/escrow/EscrowInitiateIdempotencyTest.java` | `@WebMvcTest` slice, 4 tests | pins 409 / 400 / 200 |
| `test/exception/GlobalExceptionHandlerOrderingTest.java` | 7 pure unit tests | pins the status-code mapping |
| `test/ledger/LedgerDoubleEntryTest.java` | 11 tests, 3 nested workflows + invariants | pins double-entry across fund/release/refund |
| `test/security/EscrowAuthorizationIntegrationTest.java` | 8 MockMvc tests with real JWTs | proves ownership denial end to end |

Test count: **32 → 58**. `@WebMvcTest`/`MockMvc` usage: **0 → 3 classes**.

---

## 3. Run it

```bash
# hermetic, no Docker, no external database — this must be green before anything else
mvn -f backend/pom.xml test

# the concurrency tests want real PostgreSQL locking semantics
mvn -f backend/pom.xml test -Dspring.profiles.active=test-postgres
```

**Note:** the pre-existing `@SpringBootTest` classes (`EscrowConcurrentReleaseTest`, `EscrowAutoReleaseTest`, `EscrowAutoReleaseConcurrencyTest`, `LedgerIntegrityTest`, `LedgerServiceRollbackTest`) do **not** yet declare `@ActiveProfiles("test")`, so they still read `src/main/resources/application.properties` and demand `DB_URL`. Adding that one annotation to each — or extending `AbstractIntegrationTest` — is the remaining 10 minutes of work, and it is what turns CI red → green.

---

## 4. The rewritten resume block (paste this)

> - Eliminated double-release races with `PESSIMISTIC_WRITE` row locks, post-lock status re-checks and `@Version` as a second layer; a latch-synchronised **50-thread** test proves exactly one release succeeds and exactly one DEBIT + CREDIT pair is written.
> - Built an **append-only double-entry ledger** (`BigDecimal`, balance derived via `SUM(credit) − SUM(debit)`, never stored) with tests asserting the two-row equality invariant and a global zero-sum check across **fund, release and refund**.
> - Made escrow initiation retry-safe with `Idempotency-Key` + SHA-256 request fingerprint: identical requests replay the original response, mismatched payloads return **HTTP 409** (verified by a `@WebMvcTest` slice).
> - Enforced JWT + RBAC with per-escrow ownership checks (owning buyer, assigned seller, dispute parties); **`MockMvc` integration tests with real signed tokens** assert non-owners receive 403 on fund, ship and confirm-delivery, and anonymous callers receive 401.
> - Automated the escrow lifecycle with an audited state machine (transition table exhaustively tested over all 81 state pairs), buyer/seller/admin dispute workflow and scheduled auto-release, backed by **58 JUnit 5 / Mockito / Spring slice tests**.

**What changed and why:**
- "immutable" → "append-only" (defensible)
- "optimistic + pessimistic" → pessimistic first, optimistic as second layer (matches the code)
- "integration tests" → earned by `EscrowAuthorizationIntegrationTest`
- "HTTP 409" → now true, and a test proves it
- "22 tests" → 58

---

## 5. Still not covered (know these before an interview)

| Gap | Why it matters | Effort |
|---|---|---|
| `@ActiveProfiles("test")` missing on the 5 old `@SpringBootTest` classes | CI stays red; the suite is not hermetic yet | 10 min |
| No test for concurrent `POST /initiate` with the same key | the idempotency race is the interesting half of claim 3 | 1–2 h (needs real PG) |
| No test that `register` is non-transactional | it's a real bug (orphan users) — write the failing test first | 30 min |
| No test for `resolveDispute` concurrency | the admin double-payout hole | 1–2 h |
| No test asserting the `reference_id` polymorphism bug | the UI 500 for funding rows | 30 min |
| Client-side hooks untested | `useResource`'s requestId guard is worth a Vitest test | 1 h |
| `docs/course/**` screenshots | you have a course PDF; the repo's own docs are unrelated to this work | — |

---

## 6. Practice

1. Add `@ActiveProfiles("test")` to the five old `@SpringBootTest` classes and predict which of them will now fail on H2 and why (`LedgerServiceRollbackTest` uses `TransactionTemplate` — think about whether `FOR UPDATE` matters there).
2. Write `concurrentInitiateWithSameIdempotencyKeyShouldReplay` as a `@SpringBootTest` on the `test-postgres` profile: 20 threads, one key, assert exactly one escrow row and 20 identical responses.
3. Take the rewritten resume block and answer, for each bullet, "what would I be asked to prove, and which test do I open?"

**Next:** [[Phase 16 - Test Strategy and CI]]
