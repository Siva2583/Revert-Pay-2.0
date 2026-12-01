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
import com.revertpay.escrow.EscrowStatus;
import com.revertpay.escrow.EscrowStatusLogService;
import com.revertpay.escrow.EscrowTransaction;
import com.revertpay.escrow.EscrowTransitionService;
import com.revertpay.escrow.InvalidTransitionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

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

## Deeper lab: test contracts, not call choreography

A useful test begins with an observable contract. For a transition, the contract is “a SHIPPED escrow can become RELEASED and a transition record captures the previous and new state.” The test above checks both. It does not assert that `isValid` was invoked: that private implementation detail can be refactored without changing behavior. Conversely, checking only the final status would miss a broken audit call. Choose assertions from the business contract, not from a desire to increase assertion count.

A test name should say the condition and outcome. `shippedToReleasedChangesStatusAndLogsTransition` is more diagnostic than `test1`. Keep fixtures explicit enough to reveal critical state; a large “make everything valid” fixture factory can hide whether buyer, seller, status, deadline, and amount matter. Shared builders are worthwhile when they make setup clearer, but tests should override the important domain fields visibly.

Test one primary reason for failure at a time. If a request is invalid because it is both unauthorized and in an illegal state, the observed exception may depend on check ordering. Construct a separate case for ownership denial and a separate case for illegal state so a change in validation order does not accidentally erase coverage. For security-sensitive APIs, test whether response behavior leaks resource existence according to the application's policy.

### A test-double decision checklist

Before mocking a collaborator, ask: is its behavior outside this test's boundary? Is the interaction itself part of the contract? Could a real lightweight value object be used? Would mocking hide the behavior we need to verify? For a transition unit test, a real `EscrowTransaction` is appropriate because its status mutation is the behavior; mocking it would make the test depend on mocked getters/setters and prove very little. Mocking `EscrowStatusLogService` is reasonable because the unit test is not validating the persistence details of status logs. In a rollback test, however, a mock ledger repository would invalidate the experiment—the question is whether real database writes roll back.

Mocks can create impossible states. A stubbed repository may return an escrow whose ID does not match the request, or return a seller account that could never be loaded from the database. Keep stubs minimal and consistent. Mockito strictness helps flag unused stubs, which often indicate test drift. Avoid lenient stubbing as a routine way to silence warnings.

### Testing the HTTP boundary without booting every bean

A focused MVC test is useful for verifying JSON validation and status mapping, but its exact controller dependencies must be mocked or imported. In Spring Boot 4 / Spring Framework 7 projects, check the actual test annotations resolved by Maven rather than copying a tutorial written for Boot 2. The repository has `spring-boot-starter-webmvc-test` in test scope, but there is no evidence that a particular controller slice test has been authored. Do not assume `@WebMvcTest` automatically includes custom security configuration or every `@ControllerAdvice`; explicitly import/configure what the slice needs and assert authentication/authorization behavior.

For a protected release endpoint, a useful matrix is: unauthenticated request, authenticated non-owner, buyer owning an escrow in a release-eligible state, buyer owning an escrow in a non-eligible state, malformed body, and repeated request. The expected status code is a contract decision; tests should derive it from `GlobalExceptionHandler` and controller behavior rather than inventing a conventional 403/404. Check the actual source before asserting exact response shapes.

### Transaction boundaries are proxy boundaries

Spring's `@Transactional` is typically applied by a proxy around a Spring-managed bean. A call from one method to another method on the same instance (self-invocation) bypasses that proxy in the usual proxy mode. A unit test that constructs an object with `new` cannot establish transaction behavior. Invoke the managed bean from the test context, and make assertions from a separate transaction/connection when commit visibility matters.

The distinction between flush and commit matters. Hibernate can defer SQL until flush; the database can reject a unique constraint at flush or commit depending on constraint type. Calling `save` without `flush` and observing no exception does not prove persistence succeeded. `saveAndFlush` forces pending SQL, but a surrounding transaction can still roll back later. For a true commit failure, arrange transaction completion and inspect the outcome afterward. Avoid assuming a test framework's rollback behavior is identical to production service calls.

A transaction rollback test should be engineered so failure occurs after at least one intended write. If failure happens before the first write, the test proves little about atomicity. A deterministic approach is a test-only database constraint that rejects the second write, or a controlled collaborator failure invoked after an earlier repository operation; the subject still needs a real transaction and real persistence. Afterwards, query the escrow, both account balances, and ledger entries in a fresh transaction. A matching set of unchanged values is stronger evidence than a thrown exception alone.

### Database concurrency: what the test must arrange

A robust release-race test has four phases: (1) commit fixture data; (2) create independent workers that each enter the Spring transactional service; (3) synchronize their start and collect results without losing thrown exceptions; (4) query the final durable invariant in a new transaction. Worker tasks must not share an `EntityManager`, managed entity instance, or test-thread transaction. Each service call should obtain its own persistence context/transaction through Spring.

A fixed pool of 50 can stress the connection pool rather than the lock. If the pool has 10 connections, at most 10 workers can be executing SQL concurrently; others queue. This is not inherently wrong, but record pool size and lock wait behavior. Avoid making executor size larger than host/DB capacity without understanding the effect. Always use timeouts for latch waits and `Future.get`; in `finally`, release the start latch so failed setup does not strand workers, shut down the executor, and await termination. If `awaitTermination` fails, report it and ensure no worker continues mutating test data after the test ends.

The current concurrency test filters `ledgerEntryRepository.findAll()` by `reference_id`; depending on dataset size this loads unrelated entries and can make the test slow or fragile. A repository query scoped by reference is a good future improvement, but it should be introduced with an actual repository method and tested—not asserted to exist today. The test's exact outcome capture also deserves care: count expected business conflicts separately from unexpected database/runtime failures. Preserve causes in test output; do not turn every `RuntimeException` into “request rejected.”

### Concurrent tests are probabilistic experiments

Latches create a coordinated release point but not a deterministic interleaving. The OS scheduler, JVM pauses, connection pool and DB lock acquisition determine the actual sequence. If removing a lock does not make the test fail on one run, that does not prove the lock unnecessary. Use repeatable loops (`@RepeatedTest` or a controlled test runner), add test-only barriers at carefully selected points if necessary, and inspect outcomes. Avoid arbitrary `Thread.sleep` as synchronization; it slows tests and remains scheduler-dependent.

To test two replicas, launch two independently configured Spring application processes (or containers) against one PostgreSQL database. Send requests through a test client that can deliberately distribute them to each process, and assert the same database invariant. Do not put both HTTP calls through one load-balanced endpoint and assume they reached different pods; record instance identity or direct requests to each process. This proves more than a single-JVM test, but still only under the schedules, failure injection, versions, and topology exercised.

### Idempotency test matrix

| Scenario | Request identity | Expected durable effect |
|---|---|---|
| First valid request | New key, valid payload | One transition and one ledger operation |
| Network retry | Same key, same canonical payload | Return/reconstruct prior result; no additional posting |
| Key misuse | Same key, changed amount/escrow | Conflict; no second side effect |
| Concurrent duplicate | Same key submitted in parallel | One winner; other observes/replays established result |
| New key after completion | Different key, same escrow action | Domain state still blocks duplicate release |
| Missing key | No key | Explicit API policy; never accidental undefined behavior |

A request hash binds the idempotency key to the semantic payload. Canonicalization means stable field selection/order/normalization: hash an explicit structured representation, not arbitrary incoming JSON bytes if whitespace or property order should not change meaning. Include an algorithm/version strategy if canonicalization may evolve. Store the result or enough durable state to reconstruct the same response. A unique key alone cannot distinguish an exact retry from key reuse for a different operation.

### Ownership test matrix and privilege boundaries

Resource ownership is a domain rule independent of JWT signature validity. A valid token can still belong to a user who is not the escrow buyer or seller. Test each action against actual roles and ownership relationships. An admin path must be explicit and audited, not inferred from “the admin can probably do it.” Include a user with a different ID but the same role, a seller attempting a buyer-only release, and an owner attempting a release in an illegal state. Tests should verify neither ledger write nor state change occurred after denial.

### Diagnosing failed tests systematically

Classify the failure before changing code:

- **Assertion failure:** compare expected/actual durable state and fixture setup.
- **Context startup failure:** inspect missing datasource values, secret properties, bean creation and resolved dependency versions.
- **Timeout:** inspect thread dumps, connection pool starvation, DB lock waits and leaked executor workers.
- **Constraint violation:** capture SQLSTATE and identify whether the constraint enforces intended uniqueness or exposes a fixture collision.
- **Flaky result:** record run number, thread count, pool size, seed IDs, database engine/version and SQL logs; do not “fix” by adding a long sleep.
- **Passed but suspicious:** verify test actually reached the intended branch and made assertions about state. Mutation testing is especially effective here.

### Coverage and mutation example

Suppose `EscrowTransitionService.isValid` includes every switch arm and JaCoCo reports full branch coverage. A test may still assert that `RELEASED → RELEASED` is allowed because the expected value was copied from the same faulty implementation. Coverage is high; specification is wrong. A mutation tool can flip `newStatus == RELEASED` to `newStatus != RELEASED`; tests should catch it. Mutation score is also not correctness proof: generated mutations can be equivalent or irrelevant. Use it to challenge whether tests detect meaningful behavioral changes.

### Testing readiness checklist for RevertPay

Before considering a release path safe to evolve, verify: the test database engine matches production; fixture setup commits before worker calls; transactional service is invoked via Spring; release state and both ledger sides are asserted; account balances reconcile; duplicate requests are tested both sequentially and concurrently; unauthorized actors produce no writes; expected failures are distinguished from infrastructure failures; executor and container cleanup is reliable; and any missing test coverage is described honestly. The repository already has valuable concurrent and rollback-related tests, but a complete testing strategy still requires checking their actual configuration, execution result, and environment.

## Proposed Testcontainers wiring: lifecycle and isolation

This repository currently relies on external datasource environment variables and has no container test dependencies. A maintainable addition should follow the Spring Boot 4.1.1 dependency model rather than copying old version numbers. First inspect the resolved dependency tree and Spring Boot documentation for the matching Testcontainers integration; pin a consistent Testcontainers BOM/version and add PostgreSQL plus JUnit Jupiter modules in test scope. The container image version should match the production PostgreSQL major version. The test must fail loudly if Docker is unavailable instead of silently skipping the database integration suite in CI.

A typical design uses a static PostgreSQL container per test class, exposes its JDBC URL/username/password to Spring's datasource configuration, and lets Spring build its pool after the container is available. Newer Boot versions can expose a container as a service connection; otherwise a dynamic property registration hook supplies the values. Exact annotation/package names are version-sensitive, so verify against the project's actual dependency API before compiling a proposed snippet. Do not write a tutorial code fragment that appears ready-to-paste while the matching dependencies are absent.

Lifecycle choices are meaningful. One container per class gives a fast startup and can share database state between methods; isolate with transactions, unique records and cleanup. One container per test offers stronger isolation but has cost and can make a large suite slow. A reusable local container can speed development but should not leak state into CI. Database-level truncation is dangerous in parallel suites; use isolated schemas/databases or stable unique keys. For concurrency tests, do not wrap worker operations in the test's transaction, and do not have cleanup execute until every future is complete.

Spring context caching can keep an application context bound to a container that has already stopped if lifecycle ordering is wrong. Container lifetime must outlast the context that uses it. Test failure output should include the container logs, JDBC engine version and relevant SQL exception details. Testcontainers proves behavior against the configured container image, not every production extension, collation, parameter, or managed-service setting; align those deliberately.

## Review rubric for a test change

When reviewing a test PR, ask: what invariant is under test, and where is that invariant enforced? Is the assertion on an externally meaningful result or only a private method? Does the fixture represent a valid domain state? Could the test pass if no operation occurred? Could it pass if two operations occurred? Does rollback happen before assertion? Is a database behavior being “tested” with a mock? Do parallel runs interfere through global IDs or shared accounts? Are retries/timeout outcomes distinguished? Does the test fail when the relevant behavior is mutated? A test that answers these questions is more valuable than a high count of shallow examples.

### Challenge solutions to discuss after attempting the work

For the first practical challenge, a transition unit test should construct the actual entity, set a legal starting state, call the actual service, then assert both status and the log interaction. For the second, run 50 calls against a committed escrow fixture through the managed service and query final rows after futures complete. State expected success count explicitly; inspect every unsuccessful exception and accept only documented domain outcomes. These design notes are guidance, not substitute source code: the exact release API and idempotency behavior must be read from current repository source before adding tests.

## Final testing principle

Tests are executable risk statements. Prefer a small number of tests that would fail under a plausible money bug over many tests that merely execute lines. For every release test, name the state invariant, the failure it would detect, the real boundary included, and what remains untested. That discipline makes a test suite useful in code review and makes interview explanations credible.

Keep the CI test command and prerequisites documented beside the code so a failure is reproducible on another machine, not just on the author's laptop.

That habit makes tests maintainable evidence rather than a ritual around a green build.
