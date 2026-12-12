# Phase 16 — Testing Masterclass

**From zero to defending every claim on your resume.**

You know Java, Spring and JPA basics. You have never studied testing formally. This note
starts at *"what is a test"* and ends at *"explain every one of the 19 test files in this
repo to an interviewer."*

Every statement below was checked against the actual files in `backend/src/test/`. Where a
test is weak, the note says so.

---

## Contents

1. [Part 0 — What a test actually is](#part-0--what-a-test-actually-is)
2. [Part 1 — The four kinds of test](#part-1--the-four-kinds-of-test)
3. [Part 2 — JUnit 5 from zero](#part-2--junit-5-from-zero)
4. [Part 3 — Mockito from zero](#part-3--mockito-from-zero)
5. [Part 4 — MockMvc from zero](#part-4--mockmvc-from-zero)
6. [Part 5 — All 19 test files, one by one](#part-5--all-19-test-files-one-by-one)
7. [Part 6 — The concurrency tests, slow motion](#part-6--the-concurrency-tests-slow-motion)
8. [Part 7 — Glossary](#part-7--glossary)
9. [Part 8 — Self-test](#part-8--self-test)
10. [Part 9 — Honest scoreboard](#part-9--honest-scoreboard)
11. [Part 10 — Study plan and timings](#part-10--study-plan-and-timings)

---

# Part 0 — What a test actually is

## 0.1 Three steps, always

Every one of your 58 tests does the same three things.

```mermaid
flowchart LR
    A["1. ARRANGE<br/>build the world"] --> B["2. ACT<br/>call ONE method"]
    B --> C["3. ASSERT<br/>compare result to expectation"]
```

- **Arrange** — create objects, decide what the fake database will answer.
- **Act** — call exactly **one** method. Call two and you have two tests glued together.
- **Assert** — compare what happened against what you expected.

That is called **AAA**. In your files the arrange step is usually `@BeforeEach setUp()`,
and the test body is act + assert.

```mermaid
flowchart TD
    S["@BeforeEach setUp()<br/>shared arrange"] --> T1["@Test 1<br/>act + assert"]
    S --> T2["@Test 2<br/>act + assert"]
    S --> T3["@Test 3<br/>act + assert"]
```

JUnit runs `setUp()` fresh **before every test**. That is why one test can set
`transaction.setStatus(CANCELLED)` without breaking the next test, which still gets a clean
`PAYMENT_INITIATED` object.

## 0.2 Why test at all

| Reason | What it means | Example from this repo |
|---|---|---|
| **Catch your own bug** | Trust execution, not memory | The 500-instead-of-409 bug |
| **Freeze a decision** | "This must never change" becomes executable | `EscrowTransitionServiceTest` pins the state machine |
| **Back a claim** | A resume bullet is an opinion until a test proves it | "409 on mismatched payload" |

The third one is why you are reading this. **A resume claim without a test is a sentence, not
evidence.**

## 0.3 The one idea that makes everything click

> A test can only promise things about the code it **actually ran**.
> Everything above that it **assumed**.

Replace the database with a fake object and the test has no opinion about your SQL. Replace
Spring entirely and it has no opinion about your URL mapping.

That single sentence is the reason you need four kinds of test instead of one.

---

# Part 1 — The four kinds of test

## 1.1 The ladder

```mermaid
flowchart TD
    U["1. UNIT<br/>plain Java, no Spring<br/>~1 ms<br/>proves: arithmetic, if/else, mapping"]
    M["2. UNIT + MOCKS<br/>Mockito fakes collaborators<br/>~5 ms<br/>proves: my class calls the right thing"]
    S["3. SLICE<br/>@WebMvcTest, real HTTP layer<br/>~1 s<br/>proves: URL, JSON, status codes, validation"]
    I["4. INTEGRATION<br/>@SpringBootTest, whole app<br/>2-20 s<br/>proves: real SQL, transactions, row locks, security"]
    U --> M --> S --> I
```

Going **down** the ladder you prove more reality, but tests get slower and failures get harder
to diagnose. Going **up** you get speed and clarity, but prove less.

> **Professional rule:** write most tests low on the ladder, and keep **exactly one** test
> high for each thing only the high level can prove — SQL, locks, HTTP status.

## 1.2 Your suite on this ladder

| Level | Tests | Files |
|---|---|---|
| Unit, no mocks | 8 | `GlobalExceptionHandlerOrderingTest` (7), `PasswordEncoderTest` (1) |
| Unit + Mockito | 23 | `EscrowConfirmationFlowTest` (11), `ResourceOwnershipServiceTest` (3), `EscrowSchedulerTest` (3), `EscrowTransitionServiceTest` (2), `EscrowEventConsumerTest` (2), `RedisLockServiceTest` (2) |
| Web slice | 4 | `EscrowInitiateIdempotencyTest` |
| Integration | 23 | `EscrowAuthorizationIntegrationTest` (8), `LedgerDoubleEntryTest` (7), `EscrowAutoReleaseTest` (4), `EscrowConcurrentReleaseTest` (1), `EscrowAutoReleaseConcurrencyTest` (1), `LedgerIntegrityTest` (1), `LedgerServiceRollbackTest` (1) |

**Total: 58 active `@Test` methods.** Two files contain only commented-out tests and prove
nothing: `EscrowRepositoryTest` and `UserRepositoryTest`.

## 1.3 The comparison that teaches the whole subject

Your repo tests the same claim at two different levels.

### Claim: "a reused idempotency key with a different body returns HTTP 409"

**Low level — `GlobalExceptionHandlerOrderingTest` (no Spring):**

```java
ResponseEntity<Map<String, Object>> response =
        handler.handleInvalidTransition(new InvalidTransitionException("bad"), request);

assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
```

Proves the **mapping** is right. Does not prove Spring ever calls this method.

**High level — `EscrowInitiateIdempotencyTest` (real DispatcherServlet):**

```java
mockMvc.perform(post("/api/escrow/initiate")
                .header("Idempotency-Key", IDEMPOTENCY_KEY)
                .header("Authorization", "Bearer test-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
        .andExpect(status().isConflict());
```

Proves the **routing** is right and the client really receives 409.

Your original bug was that a handler existed, but none matched `ResponseStatusException`, so
`@ExceptionHandler(Exception.class)` won and returned 500. The unit test could never catch
that — the handler was correct, the *wiring* was not.

> **Remember:** the catch-all exception handler is a proof-destroyer. It silently turns
> every deliberate 4xx into a 500.

---

# Part 2 — JUnit 5 from zero

JUnit finds `@Test` methods, runs them, and reports pass/fail. Your imports start with
`org.junit.jupiter`, which means JUnit 5.

## 2.1 Annotations you will actually see

| Annotation | Goes on | Meaning |
|---|---|---|
| `@Test` | method | this is a test |
| `@BeforeEach` | method | run before **every** test |
| `@AfterEach` | method | run after every test |
| `@BeforeAll` | **static** method | once per class |
| `@DisplayName("...")` | method / class | readable name in reports |
| `@Nested` | inner class | group related tests |
| `@Disabled` | method / class | skip |
| `@ExtendWith(...)` | class | plug in an extension (Mockito) |

## 2.2 Two assertion libraries

Both are used in your repo. Both are fine.

**JUnit built-ins:**

```java
assertEquals(2, entries.size());
assertTrue(successes == 1);
assertNotNull(data);
assertThrows(RuntimeException.class, () -> escrowService.confirmTransaction(escrowId, token));
```

**AssertJ** — more readable, better failure messages:

```java
assertThat(entries).as("one movement must write exactly two rows").hasSize(2);
assertThat(token).isNotNull();
assertThat(secondAttempt).isNull();
assertThatThrownBy(() -> transitionService.transition(tx, to, 1L, "bad"))
        .isInstanceOf(InvalidTransitionException.class);
```

`.as("...")` matters. At 2 a.m. that string is the only clue you get.

## 2.3 Naming style used here

```
confirmWithinFortySecondsMovesToCreatedWithoutMovingMoney
confirmAfterDeadlineIsRejected
wrongBuyerCannotConfirm
```

Pattern: **condition + result**. When the test fails, the method name is already the sentence
you need. Copy this.

---

# Part 3 — Mockito from zero

## 3.1 The problem it solves

To test `EscrowService.fundTransaction()` you need an `EscrowRepository`, an
`AccountRepository`, a `LedgerService` and a `JwtService`. Give it the real ones and you need
a running application. Mockito lets you hand it fake stand-ins whose answers you script.

```mermaid
flowchart LR
    S["EscrowService<br/>the real class under test"]
    R["EscrowRepository<br/>MOCK - I decide the answers"]
    L["LedgerService<br/>MOCK - I record the calls"]
    S -->|calls| R
    S -->|calls| L
```

**Analogy:** you are testing a chef. You do not build a farm — you hand him a fake fridge that
contains exactly the ingredients you chose, plus a fake bin you can inspect afterwards to see
whether he threw anything away.

## 3.2 Vocabulary

| Item | Plain English |
|---|---|
| `@Mock` | make me a fake of this type |
| `@InjectMocks` | create the real class, inject the fakes |
| `when(x).thenReturn(y)` | when someone calls `x`, answer with `y` |
| `thenThrow(ex)` | when someone calls `x`, explode |
| `verify(mock).method(args)` | check it was called exactly once |
| `verify(mock, times(2))` | check it was called twice |
| `verify(mock, never())` | check it was never called |
| `verifyNoInteractions(mock)` | check this fake was never touched at all |
| `lenient()` | do not fail if this stub goes unused |
| `doAnswer(...)` | run custom logic when called |
| `ArgumentCaptor` | capture the argument so I can inspect it |

## 3.3 How the fakes get wired in

```java
@ExtendWith(MockitoExtension.class)      // turns the annotations on
class EscrowConfirmationFlowTest {

    @Mock private EscrowTransitionService transitionService;
    @Mock private EscrowRepository escrowRepository;
    @Mock private LedgerService ledgerService;

    @InjectMocks private EscrowService escrowService;   // REAL, receives the fakes
}
```

Without `@ExtendWith`, `@Mock` fields stay `null` and you get a `NullPointerException`. That
is the number one beginner Mockito error.

Your repo uses three styles, all correct:

```java
// 1. annotations + extension (most files)
@ExtendWith(MockitoExtension.class) ... @Mock private LedgerService ledgerService;

// 2. static mock() calls, no extension (EscrowSchedulerTest)
EscrowRepository repository = mock(EscrowRepository.class);
EscrowService service = mock(EscrowService.class);

// 3. real object, fakes passed by hand (ResourceOwnershipServiceTest)
ownershipService = new ResourceOwnershipService(escrowRepository, disputeRepository);
```

Style 3 is clearest for a beginner because you can see the injection happen.

## 3.4 Stubbing

```java
when(accountRepository.findByAccountNumber("ACC" + buyerId))
        .thenReturn(Optional.of(buyerAccount));
```

**Returning a sequence** — the same call answers differently on successive calls:

```java
when(processedEventRepository.existsById(eventId))
        .thenReturn(false)   // 1st call: not processed yet
        .thenReturn(true);   // 2nd call: already processed
```

That one line tests "first event stored, duplicate skipped".

**Throwing** — used in the 409 test:

```java
when(escrowService.transactionRequest(any(), any(), eq(IDEMPOTENCY_KEY)))
        .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT,
                "Idempotency key reused with different request data"));
```

**Matchers:**

```java
any()                        // any value, including null
any(EscrowInitiateRequest.class)
anyString()
eq(IDEMPOTENCY_KEY)          // exact value, when mixed with matchers
```

> **Strict rule:** if you use a matcher for one argument, use a matcher for all of them in
> that call. Mixing `"ACC11"` with `any()` throws `InvalidUseOfMatchersException`. Write
> `eq("ACC11")` instead.

## 3.5 Verification — the half people forget

Stubbing controls input. Verification checks behaviour.

```java
// exactly once, with exactly these values
verify(ledgerService, times(1)).transfer(buyerAccount, holdingAccount, amount, escrowId);

// called with this audit message
verify(transitionService).transition(transaction, EscrowStatus.CREATED, buyerId,
        "Buyer confirmed transaction");

// must never be called
verify(transitionService, never()).transition(any(), any(), any(), anyString());

// this fake must not be touched at all — money must not move
verifyNoInteractions(ledgerService);

// this repository must not be queried at all
verify(accountRepository, never()).findByAccountNumber(anyString());
```

`verifyNoInteractions(ledgerService)` is the most valuable line in that file. It is how you
prove *"confirming an escrow does not move money"* — a claim with no return value to assert.

> **Interview-grade insight:** the strongest assertions are the negative ones.
> `assertEquals(CREATED, status)` shows the happy path.
> `verifyNoInteractions(ledgerService)` shows you thought about the failure mode.

## 3.6 `lenient()`

```java
lenient().when(jwtService.isTokenValid(token)).thenReturn(true);
lenient().when(escrowRepository.findById(escrowId)).thenReturn(Optional.of(transaction));
```

Strict stubs are the default: an unused stub fails the test with
`UnnecessaryStubbingException`. That default is good, because it catches dead setup. But
`setUp()` sometimes configures things only *some* tests reach. `lenient()` marks one stub as
allowed to go unused. The comment in `EscrowConfirmationFlowTest` says exactly this:

```java
// Lenient stubs avoid Mockito errors in tests that return before loading a transaction.
```

## 3.7 `doAnswer` — a fake that does real work

This is the cleverest thing in `EscrowConfirmationFlowTest`. `transitionService` is mocked,
yet the tests still assert that the status actually changes. So the mock is programmed to
perform the real state-machine logic:

```java
lenient().doAnswer(invocation -> {
    EscrowTransaction tx = invocation.getArgument(0);
    EscrowStatus next  = invocation.getArgument(1);
    EscrowStatus current = tx.getStatus();

    boolean valid = switch (current) {
        case PAYMENT_INITIATED -> next == EscrowStatus.CREATED
                || next == EscrowStatus.CANCELLED
                || next == EscrowStatus.EXPIRED;
        case CREATED -> next == EscrowStatus.FUNDED;
        case FUNDED  -> next == EscrowStatus.SHIPPED;
        case SHIPPED -> next == EscrowStatus.RELEASED
                || next == EscrowStatus.UNDER_REVIEW;
        case UNDER_REVIEW -> next == EscrowStatus.RELEASED
                || next == EscrowStatus.REFUNDED;
        default -> false;
    };
    if (!valid) throw new InvalidTransitionException("Invalid transition: " + current + " -> " + next);

    tx.setStatus(next);
    return null;
}).when(transitionService).transition(
        any(EscrowTransaction.class), any(EscrowStatus.class), any(), anyString());
```

Now `confirmAfterDeadlineIsRejected` can assert `transaction.getStatus()` stayed
`PAYMENT_INITIATED` and mean something.

> **Honest warning.** Those rules are a **copy** of `EscrowTransitionService`'s real rules. If
> the real class changes and this copy does not, the tests keep passing while the app breaks.
> `EscrowTransitionServiceTest` is the file that guards the real state machine. This copy only
> exists so the escrow flow tests can run fast. Know the difference — it is exactly what a
> good interviewer probes.

## 3.8 Four ways a mock makes a test pass for the wrong reason

```mermaid
flowchart TD
    L1["1. You stubbed the wrong call<br/>code calls findByIdForUpdate, you stubbed findById<br/>fake returns null, test takes the not-found path"]
    L2["2. You over-stubbed<br/>the fake answers everything<br/>so the interesting branch never runs"]
    L3["3. You assert on the mock, not the result<br/>verify(save) passes even if the saved object was wrong"]
    L4["4. The mock hides real failure<br/>a mock never throws a constraint violation,<br/>never deadlocks, never rolls back"]
    L1 --> D["green test, broken app"]
    L2 --> D
    L3 --> D
    L4 --> D
```

**Exposure to #1** is visible in your own file:

```java
// Support either lookup method while service locking changes are being applied.
lenient().when(escrowRepository.findById(escrowId)).thenReturn(Optional.of(transaction));
lenient().when(escrowRepository.findByIdForUpdate(escrowId)).thenReturn(Optional.of(transaction));
```

Both are stubbed because the code moved from `findById` to `findByIdForUpdate` for the
pessimistic lock. Had only one been stubbed, the test would have quietly taken the "escrow not
found" branch.

**Exposure to #4** is the whole reason `EscrowConcurrentReleaseTest` exists. A mock repository
lets two threads both "succeed". **No mock-based test can prove row-lock correctness.**

---

# Part 4 — MockMvc from zero

## 4.1 What it is

A fake HTTP client that talks to the **real** `DispatcherServlet` without opening a port. You
get routing, filters, JSON parsing, `@Valid` and `@ExceptionHandler` — minus the socket.

```mermaid
sequenceDiagram
    participant T as Test (MockMvc)
    participant F as Security filters
    participant D as DispatcherServlet
    participant C as Controller
    participant A as RestControllerAdvice
    T->>F: POST + headers + JSON
    F->>D: forward (JWT validated for real)
    D->>C: route to initiateEscrow()
    C-->>A: throws ResponseStatusException(409)
    A-->>T: 409 + JSON error body
```

## 4.2 The three verbs

```java
mockMvc.perform(                                 // 1. send the request
        post("/api/escrow/initiate")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", IDEMPOTENCY_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY)
)
.andExpect(status().isConflict())                // 2. assert
.andExpect(jsonPath("$.status").value(409))
.andExpect(jsonPath("$.message").value(
        "Idempotency key reused with different request data"));
```

`jsonPath("$.status")` means "open the JSON body, read key `status`". `$.` is the root;
`$.items[0].id` would be an array element.

## 4.3 `@WebMvcTest` — the slice

```java
@WebMvcTest(EscrowController.class)
class EscrowInitiateIdempotencyTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean private EscrowService escrowService;
```

- Loads **only** the web layer and **only** controller `X`. No JPA, no repositories. Fast.
- **Automatically** loads `@RestControllerAdvice` classes — which is exactly why it can assert
  HTTP status codes.
- `@MockitoBean` replaces one bean in that small context. Older code used `@MockBean`; Spring
  Boot 3.4+ renamed it.

## 4.4 The filter problem you will hit

`@WebMvcTest` still loads Spring Security. Your config declares a `JwtAuthenticationFilter`,
and in a slice there is no real one, so the context fails to start. The test mocks the filter
and makes it a pass-through:

```java
@MockitoBean private JwtAuthenticationFilter jwtAuthenticationFilter;

@BeforeEach
void allowTheRequestThroughTheFilter() throws Exception {
    doAnswer(invocation -> {
        HttpServletResponse response = invocation.getArgument(1);
        FilterChain chain = invocation.getArgument(2);
        chain.doFilter(invocation.getArgument(0), response);   // just continue
        return null;
    }).when(jwtAuthenticationFilter).doFilter(any(), any(), any());
}
```

> **This is the honest weak point of that file.** Because the filter is mocked to pass
> everything through, `EscrowInitiateIdempotencyTest` proves nothing about authentication.
> "anonymous gets 401" is proven elsewhere, in `EscrowAuthorizationIntegrationTest`. Do not
> claim otherwise.

## 4.5 `@SpringBootTest` + `@AutoConfigureMockMvc` — the whole app

```java
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EscrowAuthorizationIntegrationTest {
```

Boots every bean, the real filter chain and a real database. Real signed JWTs are generated
by the real `JwtService`. This is the **only** kind of test in your repo that can prove 403
and 401.

---

# Part 5 — All 19 test files, one by one

## 5.0 The map

```mermaid
flowchart LR
    subgraph A["A - Pure unit (8)"]
        A1["GlobalExceptionHandlerOrderingTest (7)"]
        A2["PasswordEncoderTest (1)"]
    end
    subgraph B["B - Unit + Mockito (23)"]
        B1["EscrowConfirmationFlowTest (11)"]
        B2["ResourceOwnershipServiceTest (3)"]
        B3["EscrowSchedulerTest (3)"]
        B4["EscrowTransitionServiceTest (2)"]
        B5["EscrowEventConsumerTest (2)"]
        B6["RedisLockServiceTest (2)"]
    end
    subgraph C["C - Web slice (4)"]
        C1["EscrowInitiateIdempotencyTest (4)"]
    end
    subgraph D["D - Integration (23)"]
        D1["EscrowAuthorizationIntegrationTest (8)"]
        D2["LedgerDoubleEntryTest (7)"]
        D3["EscrowAutoReleaseTest (4)"]
        D4["EscrowConcurrentReleaseTest (1)"]
        D5["EscrowAutoReleaseConcurrencyTest (1)"]
        D6["LedgerIntegrityTest (1)"]
        D7["LedgerServiceRollbackTest (1)"]
    end
    subgraph E["E - Support / empty"]
        E1["AbstractIntegrationTest (base class)"]
        E2["EscrowRepositoryTest (0)"]
        E3["UserRepositoryTest (0)"]
    end
```

---

## A1. `exception/GlobalExceptionHandlerOrderingTest` — 7 tests

Calls the handler directly with `new`. Proves every exception type maps to the right status.

| Test | Input | Expected |
|---|---|---|
| `responseStatusConflictIsHonoured` | `ResponseStatusException(CONFLICT)` | 409 |
| `responseStatusNotFoundIsHonoured` | `ResponseStatusException(NOT_FOUND)` | 404 |
| `responseStatusWithNullReasonIsSafe` | conflict with null reason | 409, no NPE |
| `invalidTransitionIsConflict` | `InvalidTransitionException` | 409 |
| `optimisticLockIsConflict` | `ObjectOptimisticLockingFailureException` | 409 |
| `dataIntegrityViolationIsConflict` | `DataIntegrityViolationException` | 409 |
| `unexpectedExceptionIsStillInternalServerError` | `RuntimeException` with a secret in the message | 500, secret **not** leaked |

Before this file, the only matching handler was `@ExceptionHandler(Exception.class)`, so all
four of the first cases shipped as 500.

**What it does NOT prove:** that Spring routes to these methods. That is C1's job.

**Interview line:** *"I pin the exception-to-status map in a fast unit test, and the routing
in a `@WebMvcTest`. The unit test could not have caught the original 500, because the handler
was correct — the wiring was missing."*

## A2. `security/PasswordEncoderTest` — 1 test

```java
assertThat(hash1).isNotEqualTo(hash2);                            // salt works
assertThat(encoder.matches(raw, hash1)).isTrue();
assertThat(encoder.matches(raw, hash2)).isTrue();
assertThat(encoder.matches("wrong-password", hash1)).isFalse();
```

Same password hashed twice gives **different** hashes, both still verify, and a wrong password
fails. If anyone ever "optimises" the encoder to skip salting, this turns red instantly. Cheap
test, catastrophic regression prevented.

---

## B1. `escrow/EscrowConfirmationFlowTest` — 11 tests (most important file)

`@ExtendWith(MockitoExtension.class)`, 7 mocks, real `EscrowService` via `@InjectMocks`. Proves
the whole buyer-side escrow lifecycle with no database.

| # | Test | Proves |
|---|---|---|
| 1 | `confirmWithinFortySecondsMovesToCreatedWithoutMovingMoney` | confirm to CREATED, ledger untouched |
| 2 | `confirmAfterDeadlineIsRejected` | late confirm throws, status unchanged |
| 3 | `confirmCancelledTransactionIsRejected` | cannot confirm a cancelled escrow |
| 4 | `wrongBuyerCannotConfirm` | `extractUserId` returns 999, rejected |
| 5 | `cancelWithinWindowMovesToCancelledWithoutMovingMoney` | cancel to CANCELLED |
| 6 | `cancelAfterDeadlineIsRejected` | late cancel rejected |
| 7 | `fundingBeforeConfirmationIsRejectedAndDoesNotTransfer` | must confirm first |
| 8 | `fundingAfterConfirmationTransfersOnceAndMovesToFunded` | exactly one transfer |
| 9 | `fundingExpiredTransactionIsRejectedWithoutTransfer` | expired means no money |
| 10 | `expiryTransitionsOnlyPendingTransactionsWhoseDeadlineHasPassed` | batch expiry filter |
| 11 | `expiryDoesNotChangeAlreadyConfirmedTransaction` | batch expiry is safe |

**Three patterns to steal:**

```java
verifyNoInteractions(ledgerService);                                  // (1) no money moved
verify(accountRepository, never()).findByAccountNumber(anyString());  // (2) no query at all
verify(ledgerService, times(1)).transfer(buyerAccount, holdingAccount, amount, escrowId); // (3)
```

Pattern 3 is the one that matters most. `times(1)` is the difference between "it happened" and
"it happened once" — which is the entire double-payment bug class.

## B2. `security/ResourceOwnershipServiceTest` — 3 tests (read the warning)

```java
private Authentication authFor(User user) {
    return new UsernamePasswordAuthenticationToken(user, null, List.of());
}
```

Proves the ownership **helper** works: given a user and an escrow, is this user the buyer?

**What it does NOT prove** — the chain your old resume skipped:

```mermaid
flowchart TD
    A["helper returns false"] --> B["did the controller call the helper?"]
    B --> C["did it throw ResponseStatusException or AccessDeniedException?"]
    C --> D["did the advice map it to 403?"]
    D --> E["did the filter chain allow the request that far?"]
    E --> F["does the client see 403?"]
```

Green on the first box, five unproven links after it. Only
`EscrowAuthorizationIntegrationTest` closes them.

The hand-built `Authentication` hides a second risk: the real principal is whatever
`JwtAuthenticationFilter` put there. If it puts a `String` and the helper casts to `User`,
this test still passes and production throws `ClassCastException`. Mocks cannot see types
arriving from the wire.

## B3. `escrow/EscrowSchedulerTest` — 3 tests

```java
class EscrowSchedulerTest {              // no @ExtendWith
    @Test void schedulerShouldTriggerAutoReleaseForOverdueEscrows() {
        EscrowRepository repository = mock(EscrowRepository.class);
        EscrowService service = mock(EscrowService.class);
        EscrowScheduler scheduler = new EscrowScheduler(repository, service);
```

Proves three things:

1. Overdue escrows reach `autoRelease`.
2. No escrows overdue means the service is never called.
3. **One escrow throwing does not stop the batch.**

Number 3 is the senior-level one. A scheduled job that dies on the first bad row stops
releasing every other escrow.

## B4. `escrow/EscrowTransitionServiceTest` — 2 tests, 15 transitions (best design here)

A table-driven test:

```java
private static final Map<EscrowStatus, Set<EscrowStatus>> VALID_TRANSITIONS = Map.of(
        EscrowStatus.PAYMENT_INITIATED, EnumSet.of(CREATED, CANCELLED, EXPIRED),
        EscrowStatus.CREATED,  EnumSet.of(FUNDED),
        EscrowStatus.FUNDED,   EnumSet.of(SHIPPED),
        EscrowStatus.SHIPPED,  EnumSet.of(RELEASED, UNDER_REVIEW),
        EscrowStatus.UNDER_REVIEW, EnumSet.of(RELEASED, REFUNDED),
        EscrowStatus.CANCELLED, EnumSet.noneOf(EscrowStatus.class),
        EscrowStatus.EXPIRED,   EnumSet.noneOf(EscrowStatus.class),
        EscrowStatus.RELEASED,  EnumSet.noneOf(EscrowStatus.class),
        EscrowStatus.REFUNDED,  EnumSet.noneOf(EscrowStatus.class)
);

@Test void allValidTransitionsSucceedAndLog()            // the whole map
@Test void allInvalidTransitionsThrowInvalidTransitionException()   // the complement
```

15 valid transitions plus around 60 invalid combinations, in two methods. Add a new status and
the map forces you to update it, and the invalid loop immediately checks the new combinations.
The **complement** is the part beginners skip: testing valid paths is half the job; testing
that invalid paths are rejected is the security half.

```mermaid
flowchart LR
    P["PAYMENT_INITIATED"] -->|confirm| C["CREATED"]
    P -->|cancel| X["CANCELLED"]
    P -->|timeout| E["EXPIRED"]
    C -->|fund| F["FUNDED"]
    F -->|ship| S["SHIPPED"]
    S -->|auto-release| R["RELEASED"]
    S -->|dispute| U["UNDER_REVIEW"]
    U -->|admin rules for seller| R
    U -->|admin rules for buyer| RF["REFUNDED"]
```

**Interview line:** *"The state machine is tested as a table, not 15 hand-written tests, so it
cannot drift — and I test the complement: every illegal pair must throw."*

## B5. `kafka/EscrowEventConsumerTest` — 2 tests

```java
when(processedEventRepository.existsById(eventId)).thenReturn(false).thenReturn(true);
consumer.consume(event);
consumer.consume(event);
verify(auditLogRepository).save(any(AuditLog.class));   // exactly ONCE
```

`verify(...)` with no `times()` defaults to `times(1)`. So this asserts exactly-once, which is
the entire point of Kafka's at-least-once delivery: Kafka **will** redeliver, your consumer
must not double-audit.

**What it does NOT prove:** that Kafka really redelivers, or that the audit write and the
processed-event write share one transaction. A crash between them loses or duplicates an audit
row. That needs `@EmbeddedKafka` or Testcontainers, which you do not have.

## B6. `common/RedisLockServiceTest` — 2 tests

```java
when(valueOperations.setIfAbsent(eq("escrow:1"), any(), eq(Duration.ofSeconds(10))))
        .thenReturn(true)      // first caller acquires
        .thenReturn(false);    // second caller is blocked
```

Test 2 is the important one: release is a **compare-and-delete** Lua script, not a blind `DEL`.
So a thread whose lock expired cannot delete a lock that a different thread now owns. That is
the classic Redis lock bug, and your code avoids it.

**What it does NOT prove:** that the Lua script really runs atomically — the mock returns `1L`
because you told it to. Real proof needs Testcontainers plus Redis. Note too that
`execute(...)` returns `Object`; if real Redis returns `Integer` where you expect `Long`, an
unboxing `ClassCastException` would only appear in production.

---

## C1. `escrow/EscrowInitiateIdempotencyTest` — 4 tests (your only HTTP-status proof)

`@WebMvcTest(EscrowController.class)` plus `@MockitoBean`.

| Test | Expects | Meaning |
|---|---|---|
| `mismatchedPayloadReturnsConflict` | **409** + `$.status` + message + path | the resume claim |
| `firstRequestSucceeds` | 200 + `$.escrowid` = 21 | happy path intact |
| `missingKeyIsRejected` | **5xx** | documents a **bug** |
| `invalidAmountIsRejectedByBeanValidation` | **400** + message | `@Valid` really runs |

**Test 3 contradicts itself.** The javadoc says:

```java
/**
 * A request that omits the key must be rejected as a bad request, not as a 500.
 * (The current controller throws a bare RuntimeException here, which is itself a
 * defect; this test documents the intended contract.)
 */
.andExpect(status().is5xxServerError());   // documents today's (wrong) 500
```

The prose says *should be 400*, the assertion says *is 5xx*. **The test locks in the bug.**
Pick one:

- Fix the controller to throw something that produces 400 and flip the assertion to
  `isBadRequest()`, or
- Rename it `missingKeyCurrentlyReturnsServerError_documentedDefect` so nobody mistakes it for
  a contract.

**Test 4 is the one that proves validation is real:**

```java
.andExpect(status().isBadRequest())
.andExpect(jsonPath("$.message").value(containsString("Amount must be greater than zero")));
verifyNoInteractions(escrowService);
```

`verifyNoInteractions` proves the request was rejected **before** the service was touched.
Without it you only know a 400 came back, not that the bad payload never reached the money
code.

---

## D1. `security/EscrowAuthorizationIntegrationTest` — 8 tests (your 403/401 proof)

`@SpringBootTest` + `@AutoConfigureMockMvc` + `@ActiveProfiles("test")`. `setUp()` creates a
real buyer, seller and stranger in the database and mints **real JWTs**.

| Test | Request | Expected |
|---|---|---|
| `buyerCanFundOwnEscrow` | buyer funds own escrow | 200 |
| `strangerCannotFund` | stranger funds it | **403** |
| `sellerCannotFund` | seller funds it | **403** |
| `anonymousCannotFund` | no Authorization header | **401** |
| `strangerCannotConfirmDelivery` | stranger confirms | **403** |
| `sellerCannotConfirmDelivery` | seller confirms | **403** |
| `buyerCannotShip` | buyer ships (seller-only) | **403** |
| `strangerCannotRaiseDisputeButGetsWrongStatus` | stranger disputes | **500** |

**The eighth test is honest and valuable** — it documents a real latent bug:

```mermaid
flowchart TD
    R["POST /api/dispute/raise"] --> C["DisputeController.raiseDispute<br/>no @PreAuthorize"]
    C --> S["service checks ownership<br/>throws ResponseStatusException(FORBIDDEN)"]
    S --> A["RestControllerAdvice catches it first"]
    A --> X["wrong status"]
    R2["POST /api/escrow/id/fund"] --> P["@PreAuthorize denial<br/>inside method-security interceptor"]
    P --> E["ExceptionTranslationFilter"]
    E --> Y["clean 403"]
```

**Why the paths differ:** a denial from `@PreAuthorize` happens *downstream of*
`ExceptionTranslationFilter`, which converts it to 403. A denial thrown by *service code inside
the controller* is handled by your `@RestControllerAdvice` **first**, so the advice's mapping
wins.

**The fix** is one annotation on `DisputeController.raiseDispute`:
`@PreAuthorize("@ownership.canAccessDispute(#id, authentication)")`. The test's expectation then
flips from 500 to 403. That is a strong story to tell an interviewer.

**Why this file answers "do you have integration tests?"** — it exercises MockMvc, the real
filter chain, `@PreAuthorize` SpEL, the controller, the service and real repositories. Every
link is real. Compare with B2, which proves one boolean.

## D2. `ledger/LedgerDoubleEntryTest` — 7 tests (your accounting proof)

`@SpringBootTest` + `@ActiveProfiles("test")` + `@Nested`:

```
@Nested FUND        fundIsBalanced
@Nested RELEASE     releaseIsBalanced
@Nested REFUND      refundIsBalanced
@Nested Invariants  insufficientFundsWritesNothing,
                    selfTransferRejected,
                    nonPositiveAmountRejected,
                    scaleDoesNotAffectBalanceMath
```

All of it funnels through one helper, which is the good design:

```java
private void assertBalancedMovement(long referenceId, Account expectedDebit, Account expectedCredit) {
    List<LedgerEntry> entries = ledgerEntryRepository.findAll().stream()
            .filter(e -> e.getReference_id() == referenceId).toList();

    assertThat(entries).as("one movement must write exactly two rows").hasSize(2);

    List<LedgerEntry> debits  = entries.stream().filter(e -> e.getType() == Type.DEBIT).toList();
    List<LedgerEntry> credits = entries.stream().filter(e -> e.getType() == Type.CREDIT).toList();

    assertThat(debits).as("exactly one debit").hasSize(1);
    assertThat(credits).as("exactly one credit").hasSize(1);
}
```

Five invariants for every movement:

```mermaid
flowchart TD
    I1["exactly 2 rows"]
    I2["exactly 1 DEBIT and 1 CREDIT"]
    I3["amounts are equal"]
    I4["correct accounts, direction not reversed"]
    I5["global sum across ALL entries = 0"]
    I1 --> OK["money is conserved"]
    I2 --> OK
    I3 --> OK
    I4 --> OK
    I5 --> OK
```

**Why `TransactionTemplate`:** test accounts are created in a committed transaction **before**
the movement under test, so setup writes cannot pollute the assertion — and so other threads
can see them.

**What it does NOT prove:** that the escrow *workflow* calls these ledger methods. It calls
`ledgerService` directly. B1 covers the "called exactly once" half. Together they support the
claim; separately, neither does.

**On "immutable":** the javadoc says *append-only*, correctly. `LedgerEntry` has setters. Say
**"append-only ledger with a double-entry invariant"**, never "immutable". An interviewer will
ask what prevents an `UPDATE`, and the honest answer is "nothing at the database level — only
code review and the absence of an update path".

## D3. `escrow/EscrowAutoReleaseTest` — 4 tests

No `@ActiveProfiles("test")` — see Part 9.

| Test | Proves |
|---|---|
| `overdueShippedEscrowShouldAutoRelease` | past `autoReleaseAt` means RELEASED, money to seller |
| `escrowBeforeDeadlineShouldNotBeReleased` | not yet due, untouched |
| `repeatedAutoReleaseShouldNotCreateDuplicateLedgerEntries` | run twice, still 2 entries |
| `shippedEscrowWithoutDeadlineShouldNotBeReleased` | null deadline skipped, no NPE |

Test 3 is the scheduler's idempotency guard. A job running every minute without it would pay
the seller repeatedly. Asserting the **row count** is the right choice — asserting the status
would pass after the first run anyway.

Test 4 is null-safety: `autoReleaseAt` is nullable, so the query must not match null rows.

## D4. `ledger/EscrowConcurrentReleaseTest` — 1 test (your 50-thread claim)

See Part 6 for the full walkthrough.

## D5. `escrow/EscrowAutoReleaseConcurrencyTest` — 1 test

`buyerConfirmationAndAutoReleaseShouldNotDuplicatePayment` — the buyer clicks confirm at the
same moment the scheduler auto-releases. Two **different features** racing on one escrow, which
is conceptually a better test than 50 copies of the same call.

## D6. `ledger/LedgerIntegrityTest` — 1 test

`transferShouldCreateBalancedDebitAndCreditEntries` — calls `transfer()` directly. This is the
test your old resume relied on. It proves `transfer()` is balanced; it says nothing about the
fund/release/refund **workflows**. D2 is the upgrade.

## D7. `ledger/LedgerServiceRollbackTest` — 1 test (subtle and important)

`transferEntriesShouldRollbackWhenOuterTransactionFails`. Runs a transaction, calls `transfer`,
then throws to force a rollback, and asserts **zero** entries survive.

A ledger that can half-write — one debit, no credit — is worse than a ledger that is down,
because it silently creates money. This is the ACID guarantee made executable.

Note the setup detail: accounts are created in a **separate committed** transaction first.
Create them inside the transaction that rolls back and they vanish too, and the test fails
confusingly.

## E1. `support/AbstractIntegrationTest` — 0 tests

A base class with a `static` PostgreSQL Testcontainer shared per JVM, wired through
`@DynamicPropertySource`. **It currently has zero subclasses.** `EscrowConcurrentReleaseTest`
should extend it and does not — see Part 9.

## E2, E3. `EscrowRepositoryTest`, `UserRepositoryTest` — 0 tests each

Both contain only commented-out bodies. They prove nothing and inflate the file count. Delete
them or replace with a proper slice:

```java
@DataJpaTest
class EscrowRepositoryTest {
    @Autowired private EscrowRepository escrowRepository;

    @Test
    void findByStatusAndAutoReleaseAtLessThanEqualReturnsOnlyDueEscrows() { }
}
```

`@DataJpaTest` loads only the DB layer: real entities, real SQL, no web, no services. You have
no tests at this level at all, and it is where custom queries and lock hints belong.

---

# Part 6 — The concurrency tests, slow motion

## 6.1 The latch pattern

The goal is 50 threads hitting the same method **at the same instant**. Submit 50 tasks to an
executor and thread 1 may finish before thread 50 starts — no race.

```mermaid
sequenceDiagram
    participant M as Main test thread
    participant W as 50 workers
    M->>W: submit 50 tasks
    W->>W: ready.countDown() each says ready
    Note over W: all 50 blocked on start.await()
    M->>M: ready.await(10s)
    M->>W: start.countDown() all released at once
    W->>W: all call confirmEscrow together
    M->>W: future.get(60s) x 50
```

```java
int requestCount = 50;
ExecutorService executor = Executors.newFixedThreadPool(requestCount);

CountDownLatch ready = new CountDownLatch(requestCount);   // heads up
CountDownLatch start = new CountDownLatch(1);              // go, one shot

Callable<Boolean> release = () -> {
    ready.countDown();                                      // 1. announce
    if (!start.await(10, TimeUnit.SECONDS))                 // 2. wait for the gun
        throw new TimeoutException("Concurrent start timed out");
    try {
        escrowService.confirmEscrow(data.escrowId(), buyerToken);
        return true;                                        // 3. success
    } catch (RuntimeException ex) {
        return false;                                       // 3. expected for 49
    }
};

List<Future<Boolean>> futures = new ArrayList<>();
for (int i = 0; i < requestCount; i++) futures.add(executor.submit(release));

assertTrue(ready.await(10, TimeUnit.SECONDS), "All release attempts should be ready");
start.countDown();                                          // 4. fire

int successes = 0;
for (Future<Boolean> f : futures) if (f.get(60, TimeUnit.SECONDS)) successes++;

assertEquals(1, successes, "Exactly one release attempt should succeed");
```

**Why two latches:** one latch cannot guarantee that every thread is *already parked* when the
gun fires. `ready` waits until all have arrived; then `start.countDown()` releases all of them
from the same instruction.

**Why count winners instead of `assertThrows`:** you *expect* 49 failures. Counting successes
is the only way to assert "exactly one".

**Why `finally { start.countDown(); executor.shutdown(); }`:** if an assertion fails mid-way,
a blocked thread would otherwise hang the JVM and CI would time out instead of failing cleanly.

**A real bug worth knowing:** the catch clause is too narrow.

```java
} catch (RuntimeException ex) {      // too narrow
    return false;
}
```

`start.await(...)` throws the **checked** `TimeoutException`, which is not a `RuntimeException`,
so it escapes. It then surfaces from `future.get()` in the counting loop as an
`ExecutionException`, which the loop does not handle either — so a startup timeout blows up the
test instead of counting a failure. The fix is one word:

```java
} catch (Exception ex) {             // catches TimeoutException too
    return false;
}
```

A healthy machine never times out, so this has never bitten you. But "the test is green" and
"the catch clause is correct" are different statements.

## 6.2 What the test asserts at the end

```java
assertEquals(EscrowStatus.RELEASED, finalEscrow.getStatus());

List<LedgerEntry> entries = ledgerEntryRepository.findAll().stream()
        .filter(e -> e.getReference_id() == data.escrowId()).toList();

assertEquals(2, entries.size(), "Exactly one debit and one credit should be recorded");
assertEquals(1, entries.stream().filter(e -> e.getType() == Type.DEBIT).count());
assertEquals(1, entries.stream().filter(e -> e.getType() == Type.CREDIT).count());
```

Three guarantees: the winner won, money moved **once**, and money moved in the right shape
(one debit plus one credit, not two coincidental credits).

## 6.3 Why this test needs real PostgreSQL

```mermaid
flowchart TD
    Q["50 threads call confirmEscrow"] --> R{"What prevents a double release?"}
    R -->|"PESSIMISTIC_WRITE, SELECT FOR UPDATE"| PG["PostgreSQL: thread 2 BLOCKS until<br/>thread 1 commits, then re-reads,<br/>sees RELEASED, throws"]
    R -->|"same code on H2"| H2["H2 in PostgreSQL mode does not<br/>reproduce row-level FOR UPDATE<br/>blocking the same way"]
    PG --> OK["assertion is real evidence"]
    H2 --> BAD["assertion is a coin flip"]
```

The correctness comes from the **database** serialising the writers — thread 2 physically
cannot read the row until thread 1's transaction ends. A database that does not implement that
makes the test pass or fail for reasons unrelated to your code.

**Current state:** `EscrowConcurrentReleaseTest` is plain `@SpringBootTest` with **no**
`@ActiveProfiles`, so it runs on the default profile — not `test`, not `test-postgres`. Whatever
it runs against, it is not guaranteed to be PostgreSQL. Fix:

```java
class EscrowConcurrentReleaseTest extends AbstractIntegrationTest
```

## 6.4 The concurrency test you are missing

Your idempotency claim is half-proven. What exists is "mismatched payload returns 409",
single-threaded, with a mocked service. What does not exist is **the race**:

> 20 threads, the **same** `Idempotency-Key`, the **same** body, real PostgreSQL.
> Assert exactly one escrow row exists and all 20 responses carry the same `escrowid`.

That is a different claim. C1 proves the *controller* maps an error. The new test proves the
*idempotency storage* is atomic. Without it, an interviewer can say: "you tested that an
exception becomes 409; you did not test that two concurrent requests cannot both create an
escrow."

This is your highest-value remaining piece of work.

---

# Part 7 — Glossary

| Term | Meaning |
|---|---|
| **SUT** | System Under Test — the one real class being tested |
| **Fixture** | The prepared state (buyer, seller, escrow) from `setUp()` |
| **Stub** | A canned answer: `when(x).thenReturn(y)` |
| **Mock** | A fake that records calls so you can `verify` them |
| **Spy** | Wraps a real object, records calls, keeps real logic |
| **Fake** | A hand-written working stand-in. Mockito mocks are not fakes |
| **Slice test** | Boots one layer only (`@WebMvcTest`, `@DataJpaTest`) |
| **Integration test** | Boots the whole app (`@SpringBootTest`) |
| **Hermetic** | Passes on a clean machine with no external services |
| **Flaky** | Passes or fails at random; concurrency tests are the classic source |
| **Test double** | Umbrella term for stubs, mocks, spies, fakes |
| **Coverage** | Percentage of lines executed. High coverage does not mean good tests |
| **AAA** | Arrange, Act, Assert |
| **Strict stubs** | Mockito default: an unused stub fails the test |
| **`@ActiveProfiles`** | Chooses which `application-*.properties` a test uses |
| **Testcontainers** | Starts real Docker containers (PostgreSQL) for tests |
| **`@DynamicPropertySource`** | Registers config known only at runtime, such as the JDBC URL |

---

# Part 8 — Self-test

Answer out loud. If you cannot, you do not yet own the file.

**Level 1 — recall**

1. What are the three steps of AAA, and where is arrange in `EscrowConfirmationFlowTest`?
2. Difference between `verify(mock)` and `when(mock).thenReturn(...)`?
3. What does `verifyNoInteractions(ledgerService)` prove that a normal assertion cannot?

**Level 2 — understanding**

4. Why does `@WebMvcTest` catch the 500-vs-409 bug when a unit test cannot?
5. `EscrowSchedulerTest` has no `@ExtendWith(MockitoExtension.class)`. Why does it still work?
6. Why does `LedgerDoubleEntryTest` create accounts inside `TransactionTemplate`?
7. Why is testing *invalid* transitions more important than valid ones?

**Level 3 — judgement**

8. `ResourceOwnershipServiceTest` is green. Name three bugs that could still ship.
9. `EscrowEventConsumerTest` asserts `save` once. What production failure still slips past it?
10. Why is `EscrowConcurrentReleaseTest` not valid evidence on H2?
11. `LedgerDoubleEntryTest` calls `ledgerService` directly. What is left unproven, and which
    test covers it?
12. A colleague says "we have 93% coverage, we are safe." Refute it in one sentence, using this
    repo.

**Level 4 — build it**

13. Write the missing concurrent-idempotency test from section 6.4.
14. Convert `EscrowConcurrentReleaseTest` to `extends AbstractIntegrationTest`.
15. Write one `@DataJpaTest` to replace the empty `EscrowRepositoryTest`.

---

# Part 9 — Honest scoreboard

| Resume claim | Test file | Level | Provable today? |
|---|---|---|---|
| 50 concurrent releases yield 1 success, 2 rows | `EscrowConcurrentReleaseTest` | Integration | Only on real PostgreSQL, currently unconfigured |
| "optimistic `@Version`" | *none* | — | No — zero `OptimisticLock` references in tests |
| double entry across fund, release, refund | `LedgerDoubleEntryTest` | Integration | Yes |
| ledger rows are "immutable" | — | — | No — setters exist; say **append-only** |
| mismatched payload returns 409 | `EscrowInitiateIdempotencyTest` | Slice | Yes |
| concurrent same key creates one escrow | *none* | — | No — biggest gap |
| non-owner receives 403 | `EscrowAuthorizationIntegrationTest` | Integration | Yes |
| "22 tests" | counted | — | It is **58** |
| suite is hermetic | `application-test.properties` | — | 5 classes lack `@ActiveProfiles("test")` |

**Mechanical fixes that turn the warnings into ticks:**

```java
// add to each of these four classes:
@ActiveProfiles("test")

//   escrow/EscrowAutoReleaseTest
//   escrow/EscrowAutoReleaseConcurrencyTest
//   ledger/LedgerIntegrityTest
//   ledger/LedgerServiceRollbackTest

// and for the 50-thread test, use real PostgreSQL instead:
class EscrowConcurrentReleaseTest extends AbstractIntegrationTest
```

Wait — that is four classes, not five. `LedgerDoubleEntryTest` and
`EscrowAuthorizationIntegrationTest` already have the annotation. The fifth is
`EscrowRepositoryTest`, which has no tests at all.

**Safe resume wording:**

> "Verified with 58 JUnit 5 / Mockito / Spring slice tests, including a 50-thread concurrent
> release test on PostgreSQL asserting exactly one winner and exactly two ledger postings."

---

# Part 10 — Study plan and timings

Assuming **90 focused minutes a day**. Focused means no phone and one browser tab.

```mermaid
flowchart LR
    D1["Day 1<br/>2 hr<br/>foundations"] --> D2["Day 2<br/>2.5 hr<br/>Mockito"]
    D2 --> D3["Day 3<br/>3 hr<br/>MockMvc + files"]
    D3 --> D4["Day 4<br/>3 hr<br/>concurrency"]
    D4 --> D5["Day 5<br/>2 hr<br/>mock interview"]
```

**Total: about 12 hours of real work.** Not 12 hours of reading — 12 hours of reading some,
typing some, breaking some.

## Block by block

| Block | What to read or do | Reading | Practice | Total |
|---|---|---|---|---|
| 1 | Part 0 and Part 1 | 25 min | 10 min | 35 min |
| 2 | Part 2, JUnit 5 | 20 min | 15 min | 35 min |
| 3 | Part 3, sections 3.1 to 3.5 | 35 min | 20 min | 55 min |
| 4 | Part 3, sections 3.6 to 3.8 | 30 min | 15 min | 45 min |
| 5 | Part 4, MockMvc | 30 min | 20 min | 50 min |
| 6 | 5.0 map plus A1, A2, B1 | 40 min | 25 min | 65 min |
| 7 | B2 to B6 | 45 min | 20 min | 65 min |
| 8 | C1, read slowly | 25 min | 20 min | 45 min |
| 9 | D1 and D2 | 45 min | 25 min | 70 min |
| 10 | D3 to D7 plus section E | 30 min | 10 min | 40 min |
| 11 | Part 6, concurrency | 40 min | 30 min | 70 min |
| 12 | Part 7 and Part 8 | 20 min | 40 min | 60 min |
| 13 | Part 9 plus write the missing test | 15 min | 60 min | 75 min |

**Reading about 6.5 hours. Practice about 5 hours. Overall about 11.5 to 12 hours.**

## If you only have one evening

Three hours, in this order, then stop:

1. **Part 1** — the ladder. 30 min. Nothing else makes sense without it.
2. **5.0** — the map of your 19 files. 10 min.
3. **B1** — `EscrowConfirmationFlowTest` line by line. 45 min.
4. **C1** — `EscrowInitiateIdempotencyTest`, especially why it catches what A1 cannot. 40 min.
5. **Part 9** — the scoreboard. 15 min.
6. Self-test questions 1 to 4, out loud. 30 min.

That is the 80/20. You will be able to defend *"I have tests and I know what each one proves"*,
which is most of what an interviewer actually probes.

## Three rules that make it stick

**1. Never read a test without asking "what would still ship broken?"**
Reading a green test teaches nothing. Every file in Part 5 has a *what it does NOT prove*
line — that is the valuable half.

**2. Break one test per session, on purpose.**
Change `assertEquals(1, successes)` to `assertEquals(2, successes)` and read the failure. You
will remember the failure message for years and forget the green bar in a day.

**3. Say the sentence before moving on.**
*"This test proves X, and it does not prove Y."* If you cannot finish that sentence, reread the
file.

## What "mastered" looks like

You are done with a file when you can do all three without looking:

- **Name the level** — unit, mock, slice or integration.
- **Name one bug it catches** and **one it cannot**.
- **Say what breaks in production** if you delete it.

That is the bar. Not "I read the note". Not "I remember the annotations".
**"I know what this test is worth."**

---

## Where to go next

1. **Run the suite once.** `mvn -f backend/pom.xml test`. You cannot master tests you have never
   watched pass or fail. Read one failure's stack trace all the way down.
2. **Break a test on purpose.** Three times.
3. **Write the missing concurrent-idempotency test** (section 6.4). That is what turns a claim
   from half to whole.

> **The sentence to remember: a test only vouches for the layer of reality it actually ran.**
