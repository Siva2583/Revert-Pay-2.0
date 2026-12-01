# 01 — Testing money-moving backend behavior

A payment test that checks only HTTP 200 is a very expensive way to learn that an escrow was credited twice. Testing here means controlling dependencies, exercising real database semantics where they matter, and asserting durable business outcomes—not asserting that an implementation happened to call a method.

> [!WARNING]
> WHAT BREAKS WITHOUT THIS: duplicate release, unauthorized ownership access, invalid state transitions, partial ledger writes, race conditions, and incorrect refunds can all compile cleanly and return plausible responses.

## What to test, and where

A **unit test** runs one class with collaborators replaced by doubles. It is fast and isolates a rule, such as `FUNDED → SHIPPED`. An **integration test** connects real components—often Spring, Hibernate, and PostgreSQL—to prove mappings, SQL, transaction boundaries, constraints, and locking agree. An **API test** sends HTTP through the Spring MVC stack and checks routing, validation, security, serialization, and status codes; it may use a test database. An **end-to-end test** crosses the deployed user-facing system and its real dependencies, and is slower/brittle, so reserve it for high-value paths. A **concurrency test** deliberately overlaps operations and checks a durable invariant afterward. These categories overlap: an integration test can be a concurrency test.

The test pyramid is a cost heuristic, not a quota: many fast rule tests, a smaller layer of database/service integration tests, fewer API/system tests. RevertPay's transition allow-list is a unit-level rule; escrow release and ledger atomicity require PostgreSQL integration; ownership and HTTP authorization deserve MVC/API tests; concurrent release needs real independent transactions and a real database engine. Production deployment smoke tests add confidence but do not replace those layers.

### Reality check: what is here

`backend/src/test/java/com/revertpay/ledger/EscrowConcurrentReleaseTest.java` and `backend/src/test/java/com/revertpay/escrow/EscrowAutoReleaseConcurrencyTest.java` are `@SpringBootTest` tests using `ExecutorService`, latches, real autowired services/repositories, and durable escrow/ledger assertions. `LedgerServiceRollbackTest`, `LedgerIntegrityTest`, `EscrowRepositoryTest`, and others are present. This is meaningful integration testing—not Mockito unit testing. There is no `EscrowTransitionServiceTest` in the inspected tree, no Testcontainers dependency, and no visible test profile or test datasource configuration. The production properties require `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, and `JWT_SECRET`; tests need an explicitly configured database or a future test setup. No claim is made that all current tests pass.

## JUnit + Mockito: isolate domain decisions

Use Arrange–Act–Assert: construct controlled inputs and collaborators; invoke one behavior; assert the returned result/exception and only the interactions that form part of the contract. JUnit Jupiter provides `@Test`, lifecycle hooks such as `@BeforeEach`, assertions such as `assertEquals`, and `assertThrows`. A Mockito `@Mock` is a test double; `@InjectMocks` asks Mockito to construct the subject with those doubles. It does not start Spring, run transactions, or validate JPA mappings.

A **stub** supplies a canned response (`when(repo.findById(id)).thenReturn(...)`). A **mock** also supports interaction verification (`verify(repo).save(...)`). A **spy** wraps a real object and selectively stubs/observes it; spies are easy to misuse because real methods may execute. Prefer fakes or real value objects when they are simpler. Mock external boundaries and collaborators whose behavior is not under test; keep the subject and domain values real. Do not mock a repository in a test whose purpose is SQL, uniqueness, or locking.

Mockito patterns include `when(...).thenReturn(...)`, `verify(...)`, `ArgumentCaptor<T>` to inspect the saved command/entity, and `doThrow(...).when(mock).method(...)` for void methods. `assertThrows` should assert the meaningful exception type and, when useful, its message. An interaction assertion should answer a design question (e.g. rejected transition must not log), not merely mirror every line.

Spring test bean replacement changed across releases. `@MockBean` was the traditional Spring Boot annotation; newer Spring Framework test support provides `@MockitoBean`. This project declares Spring Boot **4.1.1** in `backend/pom.xml`, so consult the dependency-resolved API and prefer the supported `@MockitoBean` where available. A plain Mockito unit test needs neither annotation; they are for replacing beans in a Spring test context.

A proposed unit test for the actual transition service (new code; no existing test class is claimed) can use real `EscrowTransaction`, `EscrowStatus`, and a mocked log collaborator. Constructor and method signatures are from `backend/src/main/java/com/revertpay/escrow/EscrowTransitionService.java`:

```java
@ExtendWith(MockitoExtension.class)
class EscrowTransitionServiceTest {
    @Mock
    private EscrowStatusLogService logService;
    @InjectMocks
    private EscrowTransitionService service;

    @Test
    void shippedToReleasedChangesStatusAndLogsTransition() throws Exception {
        EscrowTransaction escrow = new EscrowTransaction();
        escrow.setStatus(EscrowStatus.SHIPPED);
        service.transition(escrow, EscrowStatus.RELEASED, 7L, "buyer confirmed");
        assertEquals(EscrowStatus.RELEASED, escrow.getStatus());
        verify(logService).logTransition(escrow, EscrowStatus.SHIPPED, EscrowStatus.RELEASED, 7L, "buyer confirmed");
    }

    @Test
    void releasedEscrowCannotTransitionAgain() {
        EscrowTransaction escrow = new EscrowTransaction();
        escrow.setStatus(EscrowStatus.RELEASED);
        assertThrows(InvalidTransitionException.class,
                () -> service.transition(escrow, EscrowStatus.RELEASED, 7L, "retry"));
        verifyNoInteractions(logService);
    }
}
```

This tests successful and illegal transitions plus the expected log interaction. It does not test missing escrow or ownership: `transition` receives an already-loaded transaction and has no repository or actor authorization dependency. Those belong in `EscrowService` tests/API tests, where absence and principal identity are actually resolved. The service has no `@Transactional`; transaction behavior must be tested at its caller/database boundary, not inferred from this test.

## Test slices and Spring costs

| Annotation | What loads | Speed | Best RevertPay use case |
|---|---|---|---|
| `@DataJpaTest` | JPA entities/repositories and test database slice | Fast-medium | mappings, repository query, constraints; use PostgreSQL container for PostgreSQL behavior |
| `@WebMvcTest` | MVC controllers/converters/advice, selected web configuration | Fast | request validation, status mapping, authorization wiring with mocked services |
| `@SpringBootTest` | Full application context | Slowest | end-to-end service integration, transactions, security plus real persistence |
| `@AutoConfigureMockMvc` | Adds MockMvc to a context, commonly full boot context | Depends on context | HTTP-level test without binding a real port |

A JPA slice is usually transactional and rolls each test back. That is convenient but can hide commit-time behavior, deferred constraints, and cross-transaction visibility. Use `TestTransaction` or `TransactionTemplate` to commit deliberately when the behavior depends on commit. Avoid wrapping a concurrency test in one test-managed transaction: worker threads do not magically share the test thread's transaction, and uncommitted fixture rows may be invisible. Seed committed fixtures first, then have each worker call a proxied transactional service independently.

`@ActiveProfiles("test")` selects `application-test.properties`; it does not create safe secrets or a database automatically. Keep test configuration deterministic, isolate data per test (unique keys/fixtures), and do not point tests at production. A full Spring context is expensive because component scanning, auto-configuration, bean creation, and proxy setup repeat; reuse contexts where configuration is identical and choose a slice for narrower concerns.

## PostgreSQL Testcontainers instead of assuming H2 is equivalent

H2 is useful for fast basic repository tests, but it is not PostgreSQL. SQL dialect, `FOR UPDATE`, lock waiting, transaction isolation, partial indexes, JSONB operators, collation, constraints, and query plans can differ. A test passing on H2 does not establish production PostgreSQL behavior. RevertPay's critical property is precisely serialized updates and ledger integrity, so a real PostgreSQL test is the right confidence boundary.

**Repository state:** `backend/pom.xml` has no Testcontainers dependencies or PostgreSQL container setup. The production dependency is PostgreSQL JDBC at runtime. A suitable proposed addition is Spring Boot Testcontainers support plus `org.testcontainers:postgresql` and the JUnit Jupiter module, with versions managed by the Spring Boot dependency management/BOM after verifying compatibility. Use `@Testcontainers` and a static `@Container PostgreSQLContainer<?>`, or Spring Boot's supported `@ServiceConnection` integration where dependency versions support it. Supply datasource properties from the container; never duplicate hard-coded local credentials.

Containers can be per class (faster, shared DB requiring cleanup) or per test (strong isolation, slower). A static container is started once for a class; transactions and rows still need isolation. Use unique business keys and explicit cleanup/rollback, but for concurrency tests commit setup and clean afterward. Wait for database readiness via the container health strategy, not a fixed sleep. Testcontainers requires a working Docker-compatible runtime; a CI runner must provide one.

## The 50-request experiment

The repository's `EscrowConcurrentReleaseTest` is a strong starting point. It creates a fixed pool of 50 workers, counts each worker down on a `ready` latch, then holds all workers on a `start` latch. Once all are ready, the test releases the latch, making requests begin close together. Each task returns success/failure; `Future.get` both waits and propagates worker exceptions. `AtomicInteger` would be needed if workers incremented a shared counter directly; this test instead collects `Boolean` results on the test thread, avoiding a shared mutable counter. `CountDownLatch` is one-shot; `CyclicBarrier` is useful when a reusable rendezvous among a fixed group is required.

The test asserts exactly one successful buyer release, final status `RELEASED`, and exactly two ledger entries for the escrow—one debit and one credit. This is stronger than checking a response because it checks the persistent financial outcome. A concurrent test should also verify amount sums, no duplicate idempotency row, correct account balances, and that unexpected exceptions are not silently counted as ordinary business rejection. Inspect the current task's `catch (RuntimeException)` carefully: it collapses all runtime failures into `false`, potentially hiding infrastructure defects. Improve diagnostics by capturing causes and allowing only expected rejection exceptions.

The barriers create pressure but do not guarantee the database executes all statements simultaneously. Repeated runs, controlled delay hooks in test-only code, and a real PostgreSQL container improve race detection. To demonstrate the value, temporarily remove/avoid the row lock and re-read guard in a local experiment, run the test repeatedly, inspect ledger rows, then restore. Do not perform this mutation against shared or production data.

**What it proves:** under this one test process, this database, this service path, and this workload, the observed persisted invariant held. **What it does not prove:** Redis distributed lock correctness, behavior across independent JVMs, all possible schedules, production traffic safety, or absence of every race. To test multi-instance behavior, run two separately started application processes against one PostgreSQL instance and send concurrent requests through both; still, tests are evidence rather than mathematical proof.

## Idempotency, ownership, and rollback

Test same key + same payload (same logical result), same key + changed payload (conflict), repeated HTTP request after lost response, absent key policy, and concurrent duplicate key insertion. Hash canonicalized meaningful request fields; a request hash must not depend on JSON property ordering. Persist key + hash under a unique constraint and return the original result for an identical retry. A process-local map is not durable or shared between replicas.

Ownership tests cover buyer allowed, unrelated buyer denied, seller allowed only for seller actions, admin behavior explicitly defined, and missing resource behavior that does not leak sensitive existence if policy requires concealment. Test both direct service authorization and HTTP security path as appropriate. Event idempotency should use a stable event ID and a unique processed-event record committed in the same transaction as effects.

Rollback test: arrange a valid release, force a failure after one write (for example a collaborator/database constraint failure), execute through the transactional Spring proxy, then in a fresh transaction assert escrow status, account balances, and ledger are unchanged. Calling a `@Transactional` method from another method on the same object may bypass Spring's proxy; tests must invoke the bean through its proxy. A test-managed transaction that rolls everything back can obscure whether the production service committed, so inspect from another transaction after the operation.

## JaCoCo, meaningful coverage, mutation

JaCoCo reports instruction, line, branch, and method coverage. Line coverage asks whether executable source lines ran; branch coverage asks whether conditional alternatives ran; instruction coverage is bytecode-oriented; method coverage counts methods entered. Coverage is diagnostic: 90% can miss the one branch where a refunded amount is calculated incorrectly. It cannot establish assertion quality, correctness of expected values, schedules exercised, production configuration, or absence of defects. Mutation testing deliberately changes behavior (e.g. make `isValid` always true or remove a ledger debit); tests should fail. A surviving mutation indicates a useful test gap. Add JaCoCo/Maven plugin only after verifying current build setup; it is not configured in the inspected `pom.xml`.

## Failure debugging checklist

When a concurrency test flakes, capture SQL and SQLSTATE, thread/task identity, transaction boundaries, lock wait/deadlock logs, final state and ledger rows. Distinguish expected conflict from timeout/connection loss. Check pool size: 50 workers with a database pool of 10 queue rather than execute 50 database transactions at once. Use bounded waits and always shut down executors. Ensure fixture transaction commits before workers start. A test that hangs needs thread dumps and lock inspection, not a larger timeout by reflex.

## Interview preparation: ten questions

1. **Unit vs integration?** A unit test isolates a rule with doubles; integration tests verify real wiring and boundaries. For RevertPay, transition allow-list is unit-worthy, but PostgreSQL locking and atomic ledger posting require integration evidence.
2. **Why Mockito?** To make a small unit test deterministic and isolate collaborator behavior. It cannot validate SQL or transactions; mock only outside the subject's boundary.
3. **Why Testcontainers?** It runs a real disposable PostgreSQL engine so dialect, locking and constraints match production more closely. It costs startup time and requires Docker.
4. **Why not H2?** H2 differs in SQL and locking semantics; it is not a substitute for PostgreSQL when testing `PESSIMISTIC_WRITE` and financial invariants.
5. **How test concurrent requests?** Coordinate worker readiness and start with latches, execute separate transactions, await futures with timeouts, then assert durable state and ledger counts. State what one process does not prove.
6. **How test idempotency?** Repeat identical key/payload, then same key with changed payload; test concurrent inserts against a unique constraint and assert one business effect.
7. **What is rollback testing?** Force failure inside a proxied transaction and query in a fresh transaction to prove all related writes rolled back.
8. **What is a test slice?** A focused Spring context such as `@DataJpaTest` or `@WebMvcTest`; faster and narrower than full boot, but not evidence for omitted components.
9. **What does JaCoCo measure?** Executed bytecode-derived instruction/line/branch/method coverage; not semantic correctness.
10. **Does 100% coverage guarantee correctness?** No. Assertions can be wrong or weak, and unseen schedules/configurations remain. Mutation tests and invariant-focused assertions add value.

## Chapter assessment

1. Why does a mocked repository test not prove row locking works?
2. Why is the request-start latch useful, and what does it not guarantee?
3. Explain the test transaction visibility trap in a concurrency test.
4. Why should an idempotency key be paired with a request hash?
5. Contrast line coverage and branch coverage.
6. Code reading: identify the test's worker count and synchronization objects in `EscrowConcurrentReleaseTest`.
7. Code reading: what final ledger invariant does that test assert?
8. Code reading: what can broad `catch (RuntimeException)` hide?
9. Practical: design same-key/same-payload and same-key/different-payload cases.
10. Practical: propose a safe failure injection proving ledger rollback.

<details><summary>Assessment answers</summary>

1. A mock executes no PostgreSQL SQL and has no database lock semantics.
2. It releases workers after they are all queued at the gate; scheduler/database timing can still serialize them.
3. Worker threads use independent transactions and cannot see uncommitted fixture data from the test thread.
4. Same key with different intent must be rejected rather than replaying an unrelated result.
5. Lines executed versus alternate control-flow outcomes executed.
6. Find `requestCount`, `ExecutorService`, `ready`, and `start` in the named test.
7. Exactly two entries for the escrow, one debit and one credit, plus one successful release/final status.
8. Programming, DB, timeout, and infrastructure failures become indistinguishable from expected business rejection.
9. First request stores result; identical retry returns equivalent result; changed payload conflicts and leaves one effect.
10. Cause a controlled exception after a write inside the service transaction; assert all rows/balances from a fresh transaction.

</details>
