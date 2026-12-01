# Part 1: Testing

---

## Chapter 1.1: Why Testing, the Test Pyramid, and What Makes a Good Test

### 1. The Story
It is Friday at 4:55 PM. You just refactored `EscrowService` to clean up a few `if` statements before the weekend. You click "Release" in the React UI once, it works, you push to `main`, and you close your laptop. On Saturday morning, a buyer's browser retries a timed-out `POST /api/escrows/42/release` request. Because your refactor accidentally bypassed the status check, the seller gets paid **twice** for a single ₹50,000 order. Your database now has ₹50,000 more in seller credits than buyer debits. You spend your entire weekend writing SQL scripts to figure out which accounts are corrupted.

### 2. The Mental Model
Think of automated tests like **safety nets under a trapeze artist**. You do not put a net up because you plan to fall; you put it up so that when you *do* slip, you don't die. In a CRUD app (like a blog), a bug means a typo on a page. In a money app like RevertPay, a bug means **corrupted balances**.

```mermaid
flowchart TB
    E2E["End-to-End / @SpringBootTest + Testcontainers (Slow, High Confidence, Few)"]
    SLICE["Test Slices: @WebMvcTest, @DataJpaTest (Medium Speed, Medium Scope)"]
    UNIT["Unit Tests: JUnit 5 + Mockito (Milliseconds, Isolated, Many)"]
    E2E --> SLICE --> UNIT
```

The **Test Pyramid** says: write **lots** of fast unit tests at the bottom, a **moderate** number of slice tests in the middle, and a **few** full integration tests at the top.

### 3. How It Works, Step by Step
A good test follows **Arrange-Act-Assert (AAA)** and has **one reason to fail**:
1. **Arrange:** Set up the inputs, objects, and mocks.
2. **Act:** Call the single method you are testing.
3. **Assert:** Verify the return value, state change, or exception.
4. **Naming:** Name tests after behavior, e.g., `allInvalidTransitionsThrowInvalidTransitionException`, not `test1`.

### 4. Hands-On Basics
Run all backend tests with Maven:
```bash
mvn -f backend/pom.xml test
```
Expected output on a healthy suite:
```text
[INFO] Tests run: 18, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

### 5. In RevertPay
In `backend/src/test/java/com/revertpay/escrow/EscrowTransitionServiceTest.java`, every test is isolated, fast, and follows AAA:
- **Arrange:** Create an `EscrowTransaction` with `status = CREATED`.
- **Act:** Call `transitionService.transition(tx, FUNDED, 1L, "valid")`.
- **Assert:** `assertThat(tx.getStatus()).isEqualTo(FUNDED)`.

### 6. Reality Check
Right now, `EscrowTransitionServiceTest`, `ResourceOwnershipServiceTest`, `PasswordEncoderTest`, `RedisLockServiceTest`, and `EscrowEventConsumerTest` exist, along with several escrow/ledger tests. However, `DisputeService`, `AccountService`, and `AuthService` have **no unit tests yet**, and there are **no `@WebMvcTest` controller tests**.

### 7. Lab: Break It on Purpose
1. Open `backend/src/main/java/com/revertpay/escrow/EscrowTransitionService.java`.
2. Temporarily change `case RELEASED -> false;` to `case RELEASED -> newStatus == EscrowStatus.REFUNDED;`.
3. Run `mvn -f backend/pom.xml test -Dtest=EscrowTransitionServiceTest`.
4. **Observe:** `allInvalidTransitionsThrowInvalidTransitionException` immediately fails, telling you `RELEASED -> REFUNDED` did not throw `InvalidTransitionException`. Revert the change.

### 8. Common Mistakes & Debugging
- **Testing implementation instead of behavior:** Asserting that a private helper was called instead of checking the final state.
- **Multiple unrelated assertions:** If one test checks 5 different features, you don't know what broke when it fails.

### 9. Practice Exercises
1. Write a test name for: "Attempting to release an escrow that is still in `CREATED` status should fail."
   - *Solution:* `releaseThrowsInvalidTransitionExceptionWhenStatusIsCreated`.
2. Identify AAA in `PasswordEncoderTest`:
   - *Solution:* Arrange = `String raw = "S3cur3P@ssw0rd!";`; Act = `encoder.encode(raw)`; Assert = `assertThat(encoder.matches(raw, hash1)).isTrue()`.

### 10. Self-Quiz
1. **Q:** What are the 3 phases of a unit test? **A:** Arrange, Act, Assert.
2. **Q:** Why should unit tests be at the base of the pyramid? **A:** They run in milliseconds and isolate bugs to a single class.

### 11. Interview Prep
**Q: Why do financial applications require a different testing strategy than standard CRUD apps?**
In a CRUD app, most bugs are cosmetic or easily reversible. In a financial or escrow system like RevertPay, bugs can cause silent data corruption, such as double-crediting a seller or violating double-entry ledger invariants where debits must equal credits. Therefore, we cannot rely solely on manual testing or happy-path unit tests. We need exhaustive state-machine unit tests, real database integration tests via Testcontainers to verify row-level locking, and multi-threaded concurrency tests to prove race conditions cannot corrupt balances.
*Follow-ups:* (1) How do you test a race condition deterministically? (2) What happens if you only test with H2?

### 12. Recap
- Money apps need automated tests because balance corruption is silent and expensive.
- Follow the Test Pyramid: many unit tests, some slice tests, few full integration tests.
- Every test follows Arrange-Act-Assert and has one reason to fail.

---

## Chapter 1.2: JUnit 5 from Scratch

### 1. The Story
You write 10 tests in one class. Test 1 creates a user in a static field, and Test 2 depends on that user existing. Everything passes when you run the whole class, but when you run Test 2 alone, it crashes. You just discovered **test coupling**—the #1 cause of flaky test suites.

### 2. The Mental Model
JUnit 5 is the **test runner engine**. For every `@Test` method, JUnit creates a **fresh instance** of the test class and runs `@BeforeEach` before it, so tests never share dirty state.

```mermaid
flowchart LR
    BC["@BeforeAll (once)"] --> BE["@BeforeEach"] --> T1["@Test 1"] --> AE["@AfterEach"] --> BE2["@BeforeEach"] --> T2["@Test 2"] --> AA["@AfterAll (once)"]
```

### 3. How It Works, Step by Step
- `@BeforeEach`: Runs before *each* `@Test` to reset objects.
- `@Test`: Marks a test method.
- `assertThat(...)` (AssertJ): Fluent, readable assertions (`isEqualTo`, `isTrue`, `isNotNull`).
- `assertThatThrownBy(() -> ...)`: Verifies an exception is thrown and checks its type/message.
- `@ParameterizedTest` + `@CsvSource` / `@EnumSource`: Runs the same test logic with multiple inputs.

### 4. Hands-On Basics
```java
@ParameterizedTest
@EnumSource(value = EscrowStatus.class, names = {"CANCELLED", "EXPIRED", "RELEASED", "REFUNDED"})
void terminalStatesRejectAllTransitions(EscrowStatus terminal) {
    EscrowTransaction tx = new EscrowTransaction();
    tx.setStatus(terminal);

    assertThatThrownBy(() -> transitionService.transition(tx, EscrowStatus.FUNDED, 1L, "retry"))
            .isInstanceOf(InvalidTransitionException.class);
}
```

### 5. In RevertPay
`backend/src/test/java/com/revertpay/security/PasswordEncoderTest.java` uses JUnit 5 `@Test` and AssertJ `assertThat(...)` to verify Argon2id hashing:
```java
        assertThat(hash1).isNotEqualTo(hash2);
        assertThat(encoder.matches(raw, hash1)).isTrue();
        assertThat(encoder.matches("wrong-password", hash1)).isFalse();
```

### 6. Reality Check
We removed `org.testng:testng` from `backend/pom.xml` in Phase 1 because Spring Boot uses JUnit 5 (`spring-boot-starter-test`), and mixing TestNG with JUnit 5 causes confusion and bloats the build.

### 7. Lab: Break It on Purpose
In `PasswordEncoderTest`, change `assertThat(encoder.matches("wrong-password", hash1)).isFalse();` to `.isTrue();` and run `mvn -f backend/pom.xml test -Dtest=PasswordEncoderTest`. Observe the clear AssertJ failure message: `Expecting value to be true but was false`. Revert it.

### 8. Common Mistakes & Debugging
- Importing `org.junit.Test` (JUnit 4) instead of `org.junit.jupiter.api.Test` (JUnit 5).
- Using `assertEquals(expected, actual)` with swapped arguments—AssertJ's `assertThat(actual).isEqualTo(expected)` eliminates this mistake.

### 9. Practice Exercises
1. Write a `@ParameterizedTest` using `@ValueSource(strings = {"", " ", "short"})` to test password validation.
   - *Solution:* `@ParameterizedTest @ValueSource(strings = {"", " ", "short"}) void rejectsWeakPasswords(String pwd) { assertThatThrownBy(() -> validator.validate(pwd)).isInstanceOf(IllegalArgumentException.class); }`

### 10. Self-Quiz
1. **Q:** When does `@BeforeEach` run? **A:** Before every single `@Test` method.
2. **Q:** Why prefer AssertJ over JUnit's `assertEquals`? **A:** Fluent syntax, better failure messages, and no swapped-argument bugs.

### 11. Interview Prep
**Q: How does JUnit 5 isolate test methods from each other?**
By default, JUnit 5 uses `Lifecycle.PER_METHOD`, meaning it instantiates a brand-new object of the test class for every `@Test` method. Combined with `@BeforeEach` to initialize fresh dependencies and mocks, this guarantees that instance fields mutated in one test cannot leak into another. This is critical in financial test suites like RevertPay so that test execution order never affects pass/fail outcomes.
*Follow-ups:* (1) When would you use `@BeforeAll`? (2) How do `@ParameterizedTest`s reduce boilerplate?

### 12. Recap
- JUnit 5 creates a new test class instance per `@Test`.
- Use `@BeforeEach` for clean setup.
- Use AssertJ (`assertThat`, `assertThatThrownBy`) for readable, bug-free assertions.

---

## Chapter 1.3: Mockito from Scratch

### 1. The Story
You want to unit-test `EscrowEventConsumer`, which depends on `ProcessedEventRepository` and `AuditLogRepository`. If you wire real Postgres repositories, your unit test needs a running database and takes 5 seconds. You just want to test: *"If `existsById` returns `true`, skip saving `AuditLog`."*

### 2. The Mental Model
A **Mock** is a **stunt double** for a dependency. It looks like `AuditLogRepository`, has all its methods, but does nothing unless you tell it what to return (`when(...).thenReturn(...)`), and it records every call so you can check it later (`verify(...)`).

```mermaid
flowchart LR
    TEST[Test] -->|creates| MOCK[Mock Repository]
    TEST -->|injects into| SUT[EscrowEventConsumer]
    SUT -->|calls existsById| MOCK
    TEST -->|verify save never called| MOCK
```

### 3. How It Works, Step by Step
- `@Mock`: Creates a fake object.
- `@InjectMocks`: Creates the real class under test and injects `@Mock` fields into it.
- `when(repo.existsById(id)).thenReturn(true)`: Programs the mock's return value.
- `verify(repo, never()).save(any())`: Asserts a method was *not* called.
- `ArgumentCaptor<AuditLog>`: Captures the exact object passed to `save(...)` so you can inspect its fields.
- **Strict stubbing:** Mockito fails your test if you stub a method that is never called—keeping tests clean.
- **Spy vs Mock:** A `Mock` is 100% fake; a `Spy` wraps a *real* object and only overrides specific methods.

### 4. Hands-On Basics
```java
ArgumentCaptor<AuditLog> captor = ArgumentCaptor.forClass(AuditLog.class);
verify(auditLogRepository).save(captor.capture());
assertThat(captor.getValue().getEventType()).isEqualTo("ESCROW_RELEASED");
```

### 5. In RevertPay
`backend/src/test/java/com/revertpay/kafka/EscrowEventConsumerTest.java` mocks `ProcessedEventRepository` and `AuditLogRepository`:
```java
        when(processedEventRepository.existsById(eventId)).thenReturn(false).thenReturn(true);

        consumer.consume(event);
        consumer.consume(event);

        verify(auditLogRepository).save(any(AuditLog.class));
        verify(processedEventRepository).save(any(ProcessedEvent.class));
```
Notice `.thenReturn(false).thenReturn(true)`—the first call processes the event, and the second call simulates a duplicate delivery and skips `save()`.

### 6. Reality Check
`DisputeService` and `AccountService` do not have Mockito unit tests yet.

### 7. Lab: Break It on Purpose
In `EscrowEventConsumerTest`, remove `.thenReturn(true)` so `existsById` always returns `false`. Run `mvn -f backend/pom.xml test -Dtest=EscrowEventConsumerTest`. **Observe:** `verify(auditLogRepository).save(...)` fails with `TooManyActualInvocations: Wanted 1 time, But was 2 times`.

### 8. Common Mistakes & Debugging
- Mocking the class you are testing (never do this!).
- Mocking `List` or `EscrowTransaction` (just instantiate real POJOs).
- `UnnecessaryStubbingException`: You wrote `when(...)` for a method that was never called.

### 9. Practice Exercises
1. Use `ArgumentCaptor` to assert the `ProcessedEvent` saved by `EscrowEventConsumer` has the exact `eventId` from the input `EscrowEvent`.
   - *Solution:* `ArgumentCaptor<ProcessedEvent> cap = ArgumentCaptor.forClass(ProcessedEvent.class); verify(processedEventRepository).save(cap.capture()); assertThat(cap.getValue().getEventId()).isEqualTo(eventId);`

### 10. Self-Quiz
1. **Q:** What is the difference between `@Mock` and `@Spy`? **A:** `@Mock` is completely fake; `@Spy` wraps a real instance.
2. **Q:** What does `verify(repo, never()).save(any())` check? **A:** That `save` was never called.

### 11. Interview Prep
**Q: What should you mock and what should you never mock in a unit test?**
You should mock external boundaries and slow I/O dependencies—such as JPA repositories, `KafkaTemplate`, `StringRedisTemplate`, and mail senders—so the unit test runs in milliseconds and tests only your business logic. You should never mock data structures, entities (`EscrowTransaction`), DTOs, or value objects, because instantiating them is trivial and mocking them hides real bugs. You also never mock the class under test itself.
*Follow-ups:* (1) What is `ArgumentCaptor` used for? (2) Why does Mockito enable strict stubbing by default?

### 12. Recap
- `@Mock` fakes dependencies; `@InjectMocks` builds the class under test.
- Use `when/thenReturn` for inputs and `verify` / `ArgumentCaptor` for side effects.
- Never mock entities or the class under test.

---

## Chapter 1.4: Testing the Escrow State Machine and Ledger

### 1. The Story
A developer adds a new `DISPUTE_OPENED` flow and accidentally allows `CREATED -> RELEASED` directly, skipping `FUNDED` and `SHIPPED`. A buyer's order is "released" without ever being funded, and the ledger goes negative.

### 2. The Mental Model
A **State Machine** is a turnstile: it only moves from state A to state B if that specific arrow exists. A **Double-Entry Ledger** is a scale: every credit to one account must have an equal debit from another.

### 3. How It Works, Step by Step
In `EscrowTransitionServiceTest`:
1. Define `VALID_TRANSITIONS` as a `Map<EscrowStatus, Set<EscrowStatus>>`.
2. Loop over every valid pair -> assert `transition()` updates `status` and calls `logService.logTransition()`.
3. Loop over **every** `EscrowStatus.values() x EscrowStatus.values()` not in `VALID_TRANSITIONS` -> assert `InvalidTransitionException` is thrown and `status` is unchanged.

### 4. Hands-On Basics & 5. In RevertPay
- `backend/src/test/java/com/revertpay/escrow/EscrowTransitionServiceTest.java` tests all 9x9 = 81 state pairs.
- `backend/src/test/java/com/revertpay/ledger/LedgerIntegrityTest.java` tests ledger balance invariants.

### 6. Reality Check
`DisputeService` and `AccountService` have no unit tests yet.

### 7. Lab: Break It on Purpose
In `EscrowTransitionService.java`, allow `CREATED -> RELEASED`. Run `EscrowTransitionServiceTest` and watch the exhaustive invalid-transition loop catch it immediately.

### 8. Common Mistakes & Debugging
Only testing happy paths (`CREATED -> FUNDED -> SHIPPED -> RELEASED`) and forgetting to test that terminal states (`RELEASED`, `REFUNDED`, `CANCELLED`, `EXPIRED`) reject *all* transitions.

### 9. Practice Exercises
Write a unit test for `AccountService` verifying that transferring more than `balance` throws `InsufficientFundsException` and does not call `accountRepository.save()`.

### 10. Self-Quiz
1. **Q:** How many state pairs does `EscrowTransitionServiceTest` check? **A:** 81 (9 statuses x 9 statuses).

### 11. Interview Prep
**Q: How do you test a state machine so future developers cannot accidentally introduce illegal transitions?**
By writing an exhaustive matrix test that iterates over all possible `(fromStatus, toStatus)` pairs. We explicitly declare the allowed transitions in a map, assert every allowed pair succeeds, and assert every other pair throws `InvalidTransitionException` without mutating state. If someone adds a new enum value later, the test automatically covers it.
*Follow-ups:* (1) How do you verify ledger integrity? (2) What is double-entry bookkeeping?

### 12. Recap
- Test both valid transitions and all invalid transitions exhaustively.
- Assert ledger debits equal credits after every financial operation.

---

## Chapter 1.5: Spring Boot Test Slices

### 1. The Story
You want to test that `POST /api/escrows` returns `401 Unauthorized` when no JWT is sent, and `400 Bad Request` when `amount` is negative. Booting the entire `@SpringBootTest` with Postgres, Redis, and Kafka takes 15 seconds just to test one controller annotation.

### 2. The Mental Model
**Test Slices** boot *only* the slice of Spring you need:
- `@WebMvcTest`: Only Controllers, Jackson, Validation, and Security filters.
- `@DataJpaTest`: Only Entities, Repositories, and Hibernate.
- `@SpringBootTest`: The entire kitchen sink.

### 3. How It Works, Step by Step
With `@WebMvcTest(EscrowController.class)`, you inject `MockMvc` (a fake HTTP client that calls your controller without starting Tomcat) and use `@MockitoBean` for `EscrowService`.

### 4. Hands-On Basics
```java
mockMvc.perform(post("/api/escrows")
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"amount\": -10}"))
        .andExpect(status().isBadRequest());
```

### 5. In RevertPay & 6. Reality Check
`backend/src/test/java/com/revertpay/escrow/EscrowRepositoryTest.java` uses `@DataJpaTest`. However, **there are no `@WebMvcTest` controller tests yet** in `backend/src/test/`.

### 7. Lab: Break It on Purpose
In `@DataJpaTest`, annotate a test with `@Transactional` and spawn a second thread—watch the second thread fail to see the first thread's uncommitted rows! (This is why concurrency tests must *never* be `@Transactional`).

### 8. Common Mistakes & Debugging
- Using `@Transactional` on a `@SpringBootTest` concurrency test (other threads can't see uncommitted data).
- Forgetting `@WithMockUser` or a JWT in `@WebMvcTest` and getting `401` on every request.

### 9. Practice Exercises
Write a `@WebMvcTest` for `EscrowController` testing that an unauthenticated `GET /api/escrows` returns `401`.

### 10. Self-Quiz
1. **Q:** Why use `@WebMvcTest` instead of `@SpringBootTest` for controller validation? **A:** It boots in ~2 seconds without needing DB/Redis/Kafka.

### 11. Interview Prep
**Q: When do you use `@DataJpaTest`, `@WebMvcTest`, and `@SpringBootTest`?**
Use `@DataJpaTest` to verify custom JPQL/native queries, entity constraints, and optimistic locking against a real database. Use `@WebMvcTest` with `MockMvc` to verify HTTP routing, `@Valid` request validation, JSON serialization, and Spring Security 401/403 rules. Reserve `@SpringBootTest` for full end-to-end flows, concurrency tests, and verifying that all layers wire together properly.
*Follow-ups:* (1) Why is `@Transactional` dangerous on concurrency tests? (2) What does `MockMvc` do?

### 12. Recap
- `@WebMvcTest` = controllers + security; `@DataJpaTest` = JPA + repos; `@SpringBootTest` = full app.
- Never put `@Transactional` on multi-threaded concurrency tests.

---

## Chapter 1.6: Testcontainers

### 1. The Story
Your tests pass on H2 in-memory database, so you deploy to production. Immediately, `OutboxEventRepository.findPendingForUpdateSkipLocked()` crashes because H2 doesn't support `FOR UPDATE SKIP LOCKED` the same way Postgres 16 does.

### 2. The Mental Model
**Testcontainers** is a Java library that talks to your local Docker daemon, spins up real `postgres:16-alpine`, `redis:7-alpine`, and `apache/kafka:3.9.0` containers for your tests, and destroys them when tests finish.

### 3. How It Works, Step by Step
1. Annotate test class with `@Testcontainers`.
2. Declare `@Container @ServiceConnection static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");`.
3. `@ServiceConnection` (Spring Boot 3.1+) automatically injects `spring.datasource.url`, `username`, and `password`—no manual `@DynamicPropertySource` needed!

### 4. Hands-On Basics & 5. In RevertPay
`backend/pom.xml` includes `spring-boot-testcontainers`, `org.testcontainers:junit-jupiter`, `postgresql`, and `kafka`.

### 6. Reality Check
Testcontainers dependencies are in `pom.xml`, but existing repository tests still need to be migrated to `@ServiceConnection` with `PostgreSQLContainer` where they aren't already using it.

### 7. Lab: Break It on Purpose
Run `mvn -f backend/pom.xml test` with Docker stopped—observe Testcontainers fail fast with `Could not find a valid Docker environment`.

### 8. Common Mistakes & Debugging
Forgetting `static` on `@Container` (without `static`, Testcontainers restarts a brand new Postgres container for *every* test method, making tests 10x slower).

### 9. Practice Exercises
Write a base integration test class with `static PostgreSQLContainer<?>` and `@ServiceConnection`.

### 10. Self-Quiz
1. **Q:** Why must `@Container` fields usually be `static`? **A:** So the container starts once per test class instead of once per test method.

### 11. Interview Prep
**Q: Why is Testcontainers preferred over H2 for Spring Boot integration tests?**
H2 is an in-memory database that only approximates PostgreSQL. It misses Postgres-specific SQL syntax like `FOR UPDATE SKIP LOCKED`, behaves differently on pessimistic row locks and transaction isolation, and hides constraint-violation bugs. Testcontainers runs the exact `postgres:16-alpine` Docker image used in production, giving high confidence with zero manual setup.
*Follow-ups:* (1) What does `@ServiceConnection` do? (2) How do you speed up Testcontainers?

### 12. Recap
- Testcontainers runs real Postgres, Redis, and Kafka in Docker during tests.
- Always make `@Container` `static` and use `@ServiceConnection`.

---

## Chapter 1.7: Testing Concurrency

### 1. The Story
You test `release()` once in Postman—it works. In production, two users click "Release" at the exact same millisecond, and both succeed. Sequential tests **never** catch race conditions.

### 2. The Mental Model
`ExecutorService` is a pool of 50 runners. `CountDownLatch(1)` is the **starting pistol**. All 50 threads line up at `startLatch.await()`, and when you call `startLatch.countDown()`, all 50 sprint at the exact same microsecond.

### 3. How It Works, Step by Step
```java
ExecutorService pool = Executors.newFixedThreadPool(50);
CountDownLatch ready = new CountDownLatch(50);
CountDownLatch start = new CountDownLatch(1);
AtomicInteger successes = new AtomicInteger();

for (int i = 0; i < 50; i++) {
    pool.submit(() -> {
        ready.countDown();
        start.await();
        try {
            escrowService.releaseEscrow(escrowId);
            successes.incrementAndGet();
        } catch (Exception ignored) {}
        return null;
    });
}
ready.await();
start.countDown();
pool.shutdown();
pool.awaitTermination(10, TimeUnit.SECONDS);
assertThat(successes.get()).isEqualTo(1);
```

### 4. Hands-On Basics & 5. In RevertPay
RevertPay has `EscrowConcurrentReleaseTest` in `backend/src/test/java/com/revertpay/ledger/` and `EscrowAutoReleaseConcurrencyTest` in `backend/src/test/java/com/revertpay/escrow/`.

### 6. Reality Check
Always ensure `pool.awaitTermination(...)` finishes before asserting, or you'll get flaky tests.

### 7. Lab: Break It on Purpose
Remove `@Lock(LockModeType.PESSIMISTIC_WRITE)` from the repository method used by `releaseEscrow`, run `EscrowConcurrentReleaseTest`, and watch `successes.get()` become `> 1`.

### 8. Common Mistakes & Debugging
Putting `@Transactional` on the concurrency test method (child threads run in separate transactions and cannot see uncommitted setup data).

### 9. Practice Exercises
Write a 20-thread concurrent idempotency test sending the same `Idempotency-Key` and asserting only 1 `EscrowTransaction` is created.

### 10. Self-Quiz
1. **Q:** Why use `CountDownLatch(1)`? **A:** To force all threads to start simultaneously and maximize race-condition contention.

### 11. Interview Prep
**Q: How do you prove in an interview that your escrow release endpoint is race-safe?**
I write an integration test using `ExecutorService` with 50 threads and a `CountDownLatch` starting gate so all 50 threads invoke `release()` simultaneously against a real PostgreSQL Testcontainer. I assert that `successes.get() == 1`, the other 49 fail cleanly, the escrow status is `RELEASED`, and the ledger's total debits equal total credits.
*Follow-ups:* (1) Why not `@Transactional` on the test? (2) What causes flaky concurrency tests?

### 12. Recap
- Use `ExecutorService` + `CountDownLatch` to create real thread races.
- Never annotate concurrency tests with `@Transactional`.

---

## Chapter 1.8: Testing Idempotency, Optimistic Locking, Schedulers, and Kafka

### 1. The Story
A client's mobile app retries a `POST /api/escrows` request with the same `Idempotency-Key` but accidentally sends a different `amount`. Without a request-hash check, you'd return the old ₹100 response for a ₹500 request!

### 2. The Mental Model
- **Idempotency:** Same key + same hash = replay cached response. Same key + different hash = `409 Conflict`.
- **Optimistic Locking (`@Version`):** Two transactions read `version = 1`. Transaction A commits `version = 2`. Transaction B tries to update `WHERE version = 1`, updates 0 rows, and Hibernate throws `ObjectOptimisticLockingFailureException`.

### 3. How It Works, Step by Step & 5. In RevertPay
- `EscrowSchedulerTest` tests `EscrowScheduler` directly.
- `EscrowEventConsumerTest` tests `EscrowEventConsumer` idempotency with Mockito.

### 6. Reality Check
We have unit tests for `EscrowEventConsumer`, but a full `@SpringBootTest` + `KafkaContainer` integration test is still needed.

### 7. Lab: Break It on Purpose
In `EscrowEventConsumerTest`, comment out `if (processedEventRepository.existsById(...)) return;` and watch the duplicate-delivery test fail.

### 8. Common Mistakes & Debugging
Testing `@Scheduled` by calling `Thread.sleep(5000)`—instead, call the `@Scheduled` method directly in your test!

### 9. Practice Exercises
Write a `@DataJpaTest` that loads the same `EscrowTransaction` in two `EntityManager`s, saves both, and asserts `ObjectOptimisticLockingFailureException`.

### 10. Self-Quiz
1. **Q:** What happens when two transactions collide on `@Version`? **A:** The second throws `ObjectOptimisticLockingFailureException`.

### 11. Interview Prep
**Q: How do you test a `@Scheduled` job without `Thread.sleep`?**
Inject the scheduler bean (e.g., `EscrowScheduler`) into an integration test, seed the database with an expired or `autoReleaseAt` timestamp in the past, and invoke `scheduler.autoReleaseEscrows()` directly as a normal Java method. Then assert the database state changed only for eligible rows.
*Follow-ups:* (1) How do you test idempotency hash mismatches? (2) How do you test Kafka consumer idempotency?

### 12. Recap
- Call `@Scheduled` methods directly in tests; never `Thread.sleep`.
- Test both idempotency replay (same hash) and conflict (different hash).

---

## Chapter 1.9: Coverage and Test Quality

### 1. The Story
A team celebrates 95% JaCoCo line coverage—until a production bug slips through because their tests executed every line *without asserting anything*.

### 2. The Mental Model
**JaCoCo** measures which lines were *executed* during tests. **Mutation testing** (like PITest) goes further: it mutates your code (e.g., changes `>` to `>=`) and checks if your tests *fail*.

### 3. How It Works, Step by Step
In `backend/pom.xml`, `jacoco-maven-plugin` runs `prepare-agent`, `report` (during `test`), and `check` (during `verify`, enforcing `0.70` line coverage).

### 4. Hands-On Basics & 5. In RevertPay
Run `mvn -f backend/pom.xml verify` to generate `backend/target/site/jacoco/index.html` and enforce the 70% threshold.

### 6. Reality Check
70% line coverage is a floor, not a goal. Critical packages (`escrow`, `ledger`, `dispute`) should aim for 85%+ with strong assertions.

### 7. Lab: Break It on Purpose
Delete an `assertThat(...)` line from `EscrowTransitionServiceTest`—JaCoCo coverage stays 100%, proving coverage alone doesn't guarantee quality!

### 8. Common Mistakes & Debugging
Chasing 100% coverage by writing tests for Lombok getters/setters instead of business logic.

### 9. Practice Exercises
Run `mvn -f backend/pom.xml verify` and inspect the JaCoCo HTML report for `com.revertpay.escrow`.

### 10. Self-Quiz
1. **Q:** What does JaCoCo measure? **A:** Line/branch execution during tests, not assertion quality.

### 11. Interview Prep
**Q: What are the limitations of code coverage metrics like JaCoCo?**
JaCoCo only tells you which lines or branches were executed during tests; it does not tell you whether your assertions actually verified the expected behavior. A test with zero assertions can achieve 100% line coverage while catching zero bugs. That is why we pair JaCoCo thresholds with disciplined Arrange-Act-Assert tests and, for critical logic, mutation testing.
*Follow-ups:* (1) What is mutation testing? (2) Why enforce coverage in CI?

### 12. Recap
- JaCoCo enforces 70% minimum line coverage in `backend/pom.xml`.
- High coverage without strong assertions is a false sense of security.
