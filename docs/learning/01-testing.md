# Part 1: Testing (Highest Interview Value)

## 1. Why Money Apps Need Tests More Than CRUD Apps
In a blog app, a race condition means a duplicate comment. In RevertPay, a race condition means **two threads release the same ₹50,000 escrow twice**, crediting the seller ₹1,00,000 while debiting the buyer once.

```
        /\
       /  \      Integration (@SpringBootTest + Testcontainers)
      /----\     Web/JPA Slices (@WebMvcTest, @DataJpaTest)
     /------\    Unit Tests (JUnit 5 + Mockito, <10ms each)
```

## 2. Unit Tests with Mockito: Mock vs Real
- **Mock:** Repositories, external mailers, Kafka templates, Redis templates.
- **Never mock:** Value objects, entities, or the class under test (`EscrowTransitionService`).

From `backend/src/test/java/com/revertpay/escrow/EscrowTransitionServiceTest.java`:
```java
@ExtendWith(MockitoExtension.class)
class EscrowTransitionServiceTest {

    @Mock
    private EscrowStatusLogService logService;

    private EscrowTransitionService transitionService;
```
It tests **every valid transition** and **every invalid transition** across `EscrowStatus` in milliseconds without booting Spring.

> **What breaks without this:** Someone adds a new status like `PARTIALLY_REFUNDED` and forgets to forbid `RELEASED -> REFUNDED`. Without exhaustive state machine tests, that bug ships to production.

## 3. Why Testcontainers Beats H2
H2 is an in-memory toy. It **does not** behave like PostgreSQL for:
- `SELECT ... FOR UPDATE SKIP LOCKED` (used in `OutboxEventRepository`)
- Pessimistic row locks (`@Lock(LockModeType.PESSIMISTIC_WRITE)`)
- Exact constraint names and transaction isolation

Testcontainers spins up a real `postgres:16-alpine` Docker container per test run, so your SQL and locking behave identically to production.

## 4. Spring Boot Test Slices
| Annotation | What Boots | Speed | Use For |
|---|---|---|---|
| `@ExtendWith(MockitoExtension.class)` | Nothing (plain Java) | ~5ms | State machine, ownership, pure logic |
| `@DataJpaTest` | JPA + Entities + Repos | ~2s | Custom queries, `@Version` optimistic lock conflicts |
| `@WebMvcTest` | Controllers + Security filters | ~2s | Auth 401/403, `@Valid` 400s, JSON shapes |
| `@SpringBootTest` | Full app + Testcontainers | ~10s | End-to-end flows, 50-thread concurrency |

## 5. The 50-Concurrent-Requests Test
To prove two threads cannot double-release an escrow, you cannot just call `release()` twice sequentially. You use `ExecutorService` + `CountDownLatch`:
1. Create a `CountDownLatch(1)` as a starting gun.
2. Spawn 50 threads that all call `readyLatch.countDown()` and `startLatch.await()`.
3. Fire `startLatch.countDown()` so all 50 hit `escrowService.release()` at the exact same millisecond.
4. Assert **exactly 1 succeeds**, 49 fail with `InvalidTransitionException` or locking exception, and ledger debits == credits.

> **Break it on purpose:** Remove `@Lock(LockModeType.PESSIMISTIC_WRITE)` or `@Version` from `EscrowTransaction`, run `EscrowConcurrentReleaseTest`, and watch multiple threads succeed and corrupt the balance.

## 6. Testing Idempotency and Ownership
- **Idempotency:** Same key + same request hash -> returns stored response without side effects. Same key + different hash -> throws `IdempotencyConflictException`.
- **Ownership:** `ResourceOwnershipServiceTest` verifies `isBuyer`, `isSeller`, and `canAccessDispute` return `false` for strangers and `null` auth.

## 7. Coverage Numbers Lie
`backend/pom.xml` enforces 70% line coverage via JaCoCo. **Warning:** 100% line coverage with zero assertions proves nothing! Always assert state changes, exceptions, and ledger invariants.

> **Reality check:** `DisputeService`, `AccountService`, `AuthService`, and `@WebMvcTest` controller tests are not yet written in `backend/src/test/`. Writing them is your #1 high-value next step.

## 8. 10 Interview Questions on Testing
1. **Why not use H2 for Postgres tests?** H2 lacks Postgres-specific locking (`SKIP LOCKED`), MVCC, and constraint behavior.
2. **What is the difference between `@Mock` and `@MockBean`?** `@Mock` is plain Mockito (no Spring); `@MockBean` replaces a bean in the Spring `ApplicationContext`.
3. **How do you test a race condition deterministically?** `ExecutorService` + `CountDownLatch` to synchronize thread start, asserting exactly 1 winner.
4. **Why test `@WebMvcTest` separately from `@SpringBootTest`?** Fast feedback on HTTP status codes, validation, and Spring Security rules without booting DB/Kafka.
5. **What does JaCoCo line coverage miss?** Branch logic, edge cases, and missing assertions.
6. **How do you test optimistic locking?** Load the same entity in two transactions, commit one, and assert the second throws `ObjectOptimisticLockingFailureException`.
7. **What should you never mock?** Entities, DTOs, and the class under test.
8. **How do you test a `@Scheduled` job?** Call the job method directly in an integration test with clock/timestamps set in the past.
9. **How do you test idempotency?** Send the same key twice with identical payload (expect 1 side effect) and once with a mutated payload (expect 409).
10. **Why is `@Transactional` on a test method dangerous for concurrency tests?** Tests roll back by default, and other threads won't see uncommitted data.
