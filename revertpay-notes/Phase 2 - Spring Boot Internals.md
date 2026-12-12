# Phase 2 — Spring Boot Architecture and Internals

← [[Phase 1 - Java Foundations]] | Next: [[Phase 3 - REST and Request Lifecycle]]

> Answer to the Phase 0 practice, before we start:
> 1. `EscrowService` has `@Transactional` on `autoReleaseEscrow`, `cancelTransaction`, `confirmTransaction`, `checkExpiry`, `fundTransaction`, `confirmEscrow` (6). **`shipTransaction`** (a state-changing method) and **`transactionRequest`** (the create path) have **none**.
> 2. Pessimistic: `autoReleaseEscrow`, `confirmTransaction`, `checkExpiry`, `confirmEscrow` use `findByIdForUpdate`. Plain `findById`: `cancelTransaction`, `fundTransaction`, `shipTransaction`, `DisputeService.Underreview`.
> 3. `RuntimeException` abuse: `escrowService.fundTransaction` ("Transaction not found"), `shipTransaction` ("Invalid Mathc!!"), `transactionRequest` ("Invalid Buyer Creds!!") — plus `IllegalStateException`/`AccessDeniedException` mixed in. No domain exception hierarchy.

---

## 2.1 The IoC container — who creates your objects?

### A. Basic idea
You don't write `new EscrowService(...)`. You annotate the class, Spring scans it, constructs it once, and hands it to anyone who asks.

### B. Why it exists
Without a container, `EscrowController` would have to construct `EscrowService`, which constructs three repositories, which each need an `EntityManager`… and every class would be untestable because you can't substitute a fake.

### C. Analogy
A restaurant kitchen: the chef (your class) declares "I need a stove and a fridge" in the constructor. The kitchen manager (container) supplies them. The chef never builds a stove, so the chef can work in any kitchen — including a test kitchen with a fake stove.

### D. Java foundation
It's just `new` — but centralised. `new EscrowService(transitionService, escrowRepository, userRepository, jwtService, accountService, accountRepository, ledgerService)` written once, at startup, by the container.

### E. RevertPay implementation

The root: `RevertPayApplication`
```java
@SpringBootApplication          // = @Configuration + @EnableAutoConfiguration + @ComponentScan
@EnableScheduling               // activates @Scheduled
public class RevertPayApplication {
    public static void main(String[] args) { SpringApplication.run(RevertPayApplication.class, args); }

    @Bean
    CommandLineRunner createSystemAccount(AccountService accountService) {
        return args -> accountService.createEscrowHoldingAccount();
    }
}
```
`@SpringBootApplication` on `com.revertpay` means component scanning starts at `com.revertpay` and covers **every** subpackage — that is why `@RestController` in `com.revertpay.common.Bruno` (a debug endpoint) is live in production.

Stereotypes actually used:
- `@RestController` — 12 classes (`EscrowController`, `AuthController`, `AccountController`, `UserController`, `LedgerController`, `AdminLedgerController`, `DisputeController`, `EscrowLedgerDetailsController`, `TestController`, `TestyController`, `Bruno`, `EscrowLedgerDetailsController`).
- `@Service` — `EscrowService`, `LedgerService`, `AccountService`, `AuthService`, `PasswordResetService`, `DisputeService`, `EscrowTransitionService`, `EscrowStatusLogService`, `EscrowLedgerDetailsService`, `JwtService`, `ResourceOwnershipService`, `RedisLockService`, `RateLimitService`, `EscrowEventProducer`, `EscrowEventConsumer`, `OutboxPublisher`, `BrunoService`.
- `@Component` — `JwtAuthenticationFilter`, `EscrowScheduler`, `RestAuthenticationEntryPoint`, `RestAccessDeniedHandler`.
- `@Configuration` — `SecurityConfig`, `CorsConfig`, `KafkaConfig`.
- Repositories — discovered by Spring Data, not scanned as beans in the usual sense.

Note `EscrowService` is annotated `@Service` but has **no interface**. That is a legitimate choice (YAGNI), but it means Spring creates a **CGLIB subclass proxy** to apply `@Transactional`, not a JDK interface proxy.

### F. Execution trace (startup, in order)
1. `SpringApplication.run` → create `AnnotationConfigApplicationContext`.
2. Read `application.properties`, resolve `${DB_URL}` etc. from environment. **Missing property → startup failure.**
3. Component scan `com.revertpay`, register bean definitions.
4. Read `pom.xml` auto-configurations: DataSource → `HikariDataSource`; JPA → `EntityManagerFactory` + `HibernateJpaVendorAdapter`; Web MVC → `DispatcherServlet`; Security → filter chain; Redis → `StringRedisTemplate`; Kafka → `KafkaTemplate`, listener container factory; Mail → `JavaMailSender`.
5. Instantiate singletons **constructor injection, dependency order first**.
6. `SchemaManagementTool` runs `ddl-auto=update` → `ALTER/CREATE TABLE`.
7. `@PostConstruct` on `AccountController.init()` prints `ACCOUNT CONTROLLER CREATED`.
8. Start `Tomcat` on 8080, start `@Scheduled` executor, start Kafka listener containers.
9. Run `CommandLineRunner` → `AccountService.createEscrowHoldingAccount()`.

### G. Alternatives
Manual `new` wiring; Guice; Dagger; `@Autowired` field injection; Spring's XML config (legacy).

### H. Trade-offs
Container = testability + lifecycle + AOP hooks (transactions, security). Cost: startup-time magic, circular-dependency risk, and a lazy failure model where mistakes surface at startup (good) or at first request (bad).

### I. Failure scenario
Remove `db.password` from env → `Failed to configure a DataSource: 'url' attribute is not specified` → the app refuses to boot. In K8s that becomes `CrashLoopBackOff`, which is *visible*, which is the redeeming quality of fail-fast.

### J/K. Interview
> **Q:** `@Service` vs `@Component` vs `@Repository`?
> **A:** All three register a bean; they differ in intent and in one behaviour: `@Repository` adds `PersistenceExceptionTranslation`, converting vendor exceptions into Spring's `DataAccessException` hierarchy. `@Service`/`@Component` are semantically identical to the container. So the choice signals layering, not mechanics — and Spring Data's dynamic proxies make the `@Repository` distinction less relevant on JPA repositories.

> **Follow-up:** *Why is `@SpringBootApplication` scanning a debug `Bruno` controller a risk?*
> **A:** Anything in the scanned package is a live endpoint with whatever authorization the security chain gives it — here `anyRequest().authenticated()`, so it leaks an authenticated toy endpoint into production. Production code should not contain debug controllers; if it does, they belong behind a profile.

### L. Practice
List every bean in `com.revertpay` that is `@Service` **and** directly injected into a controller, and mark which ones you could delete without breaking a request path (`RedisLockService`, `RateLimitService`, `EscrowEventProducer`, `OutboxPublisher` are candidates).

---

## 2.2 Bean lifecycle + `@PostConstruct` + `CommandLineRunner`

### A. Basic idea
A bean is: constructed → dependencies injected → `@PostConstruct` → ready → `@PreDestroy` at shutdown.

### B. Why it exists
You often need to run setup exactly once, after dependencies exist, before traffic arrives.

### C. Analogy
A restaurant: hire staff (construct), hand out keys (inject), open the doors (post-construct), then let customers in (requests).

### D. Java foundation
`static { }` blocks run at class load; `@PostConstruct` runs at *bean creation*, which is later and dependency-aware.

### E. RevertPay implementation

`AccountController` abuses `@PostConstruct` for **logging**:
```java
@PostConstruct
public void init() { System.out.println(" ACCOUNT CONTROLLER CREATED"); }
```
Harmless but wrong: startup logging has no place in a controller, and `System.out` bypasses the logging framework.

The **system account bootstrap** is done the right way — `CommandLineRunner`:
```java
@Bean
CommandLineRunner createSystemAccount(AccountService accountService) {
    return args -> accountService.createEscrowHoldingAccount();
}
```
`CommandLineRunner` runs **after** the context is fully started (so the schema exists) and **before** the app reports ready. `ApplicationRunner` is the sibling interface (takes `ApplicationArguments`).

`AccountService.createEscrowHoldingAccount` is a **check-then-act**:
```java
boolean exists = acc_repo.existsByAccountNumber("ESCROW_HOLDING");
if (!exists) { ... acc_repo.save(account); }
```
Two replicas starting simultaneously (K8s `replicas: 2`) can both see `false` and both insert → `unique` constraint violation → one pod fails startup → restart loop. **This is the classic bootstrap race.** The fix is `INSERT … ON CONFLICT DO NOTHING` (or catch `DataIntegrityViolationException`).

### F. Execution trace
`main` → context refresh → singletons created → schema updated → Tomcat starts → `createSystemAccount` runner executes → `existsByAccountNumber("ESCROW_HOLDING")` → `SELECT 1 FROM accounts WHERE account_number=?` → if absent, `INSERT` with `ownerType=SYSTEM, ownerId=0`.

### G. Alternatives
`CommandLineRunner`; `ApplicationRunner`; `@EventListener(ApplicationReadyEvent.class)`; Flyway/Liquibase migration (the correct home for reference data); `@PostConstruct` (too early — schema may not exist).

### H. Trade-offs
Runners are simple but **not idempotent-safe** across replicas and re-run on every start. Migrations are the production-grade answer because they're versioned and run once.

### I. Failure scenario
Two pods, fresh DB. Pod A inserts `ESCROW_HOLDING` (id=1). Pod B's insert violates `accounts.account_number` unique → exception in the runner → Spring fails startup → pod B infinite `CrashLoopBackOff` until Pod A is ready and re-checked. Under a rolling deploy this can take down the service.

### J/K. Interview
> **Q:** Why not create the holding account in `@PostConstruct` of `AccountService`?
> **A:** `@PostConstruct` runs during bean creation, before Hibernate's schema export in some orderings and before the `EntityManagerFactory` is safe to use; also `@PostConstruct` on a repository-dependent service invites `BeanCurrentlyInCreationException` cycles. A `CommandLineRunner` or an `ApplicationReadyEvent` listener runs after the context is complete and the schema is in place.

> **Follow-up:** *How do you make that bootstrap safe with 2 replicas?*
> **A:** Either (a) do it in a migration (`INSERT … ON CONFLICT (account_number) DO NOTHING`), (b) catch `DataIntegrityViolationException` and treat it as success, or (c) gate it behind a leader-election lock (ShedLock). Option (a) is the only one that runs exactly once by construction.

### L. Practice
Rewrite `createEscrowHoldingAccount` mentally to be race-proof without a migration. What exception type must you catch, and why must the catch be *outside* any `@Transactional` method that has already been marked rollback-only?

---

## 2.3 Constructor injection and why the repo is actually good at it

### A. Basic idea
Dependencies arrive through the constructor and are stored in `final` fields.

### B. Why it exists
A constructor-injected object **cannot exist in an invalid state**: no half-wired object, no `NullPointerException` at 3 a.m.

### C. Analogy
A car built with its engine bolted in at the factory vs a car with an empty engine bay and a note saying "install engine later".

### D. Java foundation
`final` = assigned exactly once, in the constructor.

### E. RevertPay implementation

`EscrowController`:
```java
private final EscrowService escrowService;
public EscrowController(EscrowService escrowService) { this.escrowService = escrowService; }
```
`LedgerService` uses Lombok's `@RequiredArgsConstructor` for the same effect.

Every service and controller in the repo uses constructor injection. **Zero** `@Autowired` field injection. That is better than most student projects and you should claim it as a deliberate decision.

One inconsistency: `AccountService` and `EscrowService` write the constructor by hand while `AuthService`/`DisputeService`/`LedgerService` use Lombok. Pick one; hand-written is fine because it is explicit.

### F. Execution trace
Context refresh → for `EscrowController`, resolve `EscrowService` bean (creating it first if needed) → invoke the single constructor → assign `final` field → done. If there were **two** constructors and neither was `@Autowired`, Spring would fail: `No default constructor found`.

### G. Alternatives
`@Autowired` field injection (what most tutorials teach); setter injection; `ObjectProvider` for lazy/optional deps; `@Lazy`.

### H. Trade-offs
Constructor injection exposes circular dependencies at startup (a feature, not a bug). Field injection hides them and makes unit tests need reflection. The only reason to use setter injection is a genuinely optional dependency.

### I. Failure scenario
`EscrowService` ↔ `AccountService` already form a cycle in intent (`AccountService` needs `LedgerService`; `EscrowService` needs `AccountService` and `LedgerService`). It resolves because the graph is acyclic at runtime — but add `LedgerService → EscrowService` and you get `BeanCurrentlyInCreationException`.

### J/K. Interview
> **Q:** How do you unit test `EscrowService` without Spring?
> **A:** `new EscrowService(mock(EscrowTransitionService.class), mock(EscrowRepository.class), …, mock(LedgerService.class))` — exactly what `EscrowConfirmationFlowTest` does with `@InjectMocks`. Constructor injection is what makes that possible; with field injection you'd need `ReflectionTestUtils`.

> **Follow-up:** *When is field injection defensible?*
> **A:** Almost never in application code. It's defensible in tests (`@Autowired` fields in `@SpringBootTest`) where the test instance is managed by Spring anyway.

### L. Practice
Draw the bean dependency graph of `EscrowService` as a DAG and find the node with the most inbound edges (`LedgerService`). Then count: how many beans must be created before `EscrowService` can exist?

---

## 2.4 Layered architecture — Controller / Service / Repository

### A. Basic idea
Controllers translate HTTP↔Java. Services hold business rules and transaction boundaries. Repositories talk to the database.

### B. Why it exists
Each layer changes for a different reason: API shape changes, business rules change, schema changes. One class changing for three reasons becomes unmaintainable.

### C. Analogy
A restaurant: waiter (controller) takes the order, kitchen (service) cooks by recipe, pantry (repository) fetches ingredients. The waiter never cooks; the pantry never decides the recipe.

### D. Java foundation
Separation of concerns, single-responsibility — the SOLID "S".

### E. RevertPay implementation — and its violations

Textbook-compliant: `EscrowController` → `EscrowService` → `EscrowRepository`. Controller holds no business rule; service holds no HTTP types.

**Violations you must be able to name:**

1. **`EscrowController.getBuyerTransactions` does auth work**: it manually parses `Authorization`, checks the `Bearer ` prefix, strips 7 characters, and passes a raw token string into the service. Auth is the filter's job.
2. **Services parse JWTs**: `EscrowService` injects `JwtService` and calls `jwtService.extractUserId(token)` in six methods. The controller layer already has an authenticated `Authentication` (populated by `JwtAuthenticationFilter`) — the user id is available without re-parsing.
3. **A controller contains business logic**: `LedgerController.transfer` validates amount, compares accounts, and calls the ledger. That belongs in a service.
4. **`AccountController.findBalance` computes a balance** by looping over entries — business logic in a controller, duplicating `LedgerEntryRepository.calculateBalance`.
5. **`UserController.getMyAccount`** builds a response `Map` from three repositories — a read-model service in a controller.
6. **`AccountController` exposes the JPA entity `Account` as the request and response body** (`saveAccount(@RequestBody Account account)`). That lets a client choose `ownerType`, `ownerId`, and `createdAt` — entity-as-DTO is a mass-assignment vulnerability.
7. **`EscrowController` returns `List<EscrowTransaction>`** — the entity, with lazy `buyer`/`seller` `User` objects serialized. `User.password` is guarded by `@JsonIgnore`, which is the only thing preventing a credential-hash leak in the escrow list.

### F. Execution trace
`POST /api/escrow/5/fund`
`JwtAuthenticationFilter` (context) → `SecurityConfig` chain → `EscrowController.fundTransaction(5, request)` → `extractToken` → `EscrowService.fundTransaction(5, token)` → `jwtService.extractUserId` → `escrowRepository.findById` → `accountRepository.findByAccountNumber` ×2 → `ledgerService.transfer` → `transitionService.transition` → `escrowRepository.save` → Jackson serializes `EscrowInitiateResponse`.

Note how much of that is the service re-doing the filter's work.

### G. Alternatives
Hexagonal/ports-and-adapters; CQRS with separate read models; vertical slice architecture; rich domain model with anemic-vs-rich debate.

### H. Trade-offs
The 3-layer model is easy to learn but tends toward "anemic service = procedural script with repositories". This repo is squarely in that camp: `EscrowService` is 430 lines and 8 public methods, each a transaction script. That's acceptable for a portfolio project; the defensible improvement is extracting a `TokenContext` (who am I) and a `BalanceService` (one balance implementation).

### I. Failure scenario
Because the entity is the DTO, adding a field to `EscrowTransaction` (say `internalNotes`) instantly exposes it on the buyer/seller escrow list. No code review of the API surface happens because there is no API surface — there's the entity.

### J/K. Interview
> **Q:** Why do controllers not call repositories directly?
> **A:** A repository call returns entities in *persistence* shape; a service call returns a *use case* result with rules applied and a transaction boundary. Bypassing the service means the state machine, ownership check, and ledger movement are all skipped — exactly the shape of the `LedgerController` bug in this repo, where the controller moves money without any of the escrow rules.

> **Follow-up:** *What's the first refactor you'd do here?*
> **A:** Replace `String token` parameters with the authenticated principal (`@AuthenticationPrincipal User user` or a small `CurrentUser` record), so no service re-parses a JWT. It removes 6 duplicated `isTokenValid` + `extractUserId` pairs and one whole class of "valid at the filter, expired by the service" inconsistency.

### L. Practice
For `EscrowController`, list every method and mark: does the filter already guarantee `authentication` is non-null? For each method that still parses the token, say what would break if you deleted that parsing.

---

## 2.5 `@Scheduled` — the two background jobs

### A. Basic idea
`@Scheduled(fixedRate = 5000)` runs a method every 5 s on Spring's scheduler thread pool (default size 1).

### B. Why it exists
Escrows must expire and auto-release without a user clicking anything. That's time-triggered business logic.

### C. Analogy
A night watchman who walks the same round every 5 minutes and ticks off anything overdue.

### D. Java foundation
`ScheduledExecutorService`, `Timer` — Spring wraps it.

### E. RevertPay implementation

`escrow/EscrowScheduler`:
```java
@Scheduled(fixedRate = 5000)
public void autoReleaseEscrows() {
    List<EscrowTransaction> transactions = escrowRepository
            .findByStatusAndAutoReleaseAtLessThanEqual(EscrowStatus.SHIPPED, LocalDateTime.now());
    for (EscrowTransaction transaction : transactions) {
        try { escrowService.autoReleaseEscrow(transaction.getId()); }
        catch (Exception e) { /* swallowed */ }
    }
}

@Scheduled(fixedRate = 5000)
public void expireEscrows() {
    List<EscrowTransaction> transactions = escrowRepository.findByStatus(EscrowStatus.PAYMENT_INITIATED);
    for (EscrowTransaction transaction : transactions) {
        try { escrowService.checkExpiry(transaction.getId()); }
        catch (Exception e) { /* swallowed */ }
    }
}
```
Plus `kafka/OutboxPublisher.publishPendingEvents()` at `fixedDelay = 2000`.

The **critical design detail**: the query is just a *candidate list*. The real decision is re-made inside the service **under a pessimistic lock**:
```java
// EscrowService.autoReleaseEscrow
EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id).orElseThrow(...);
if (transaction.getStatus() != EscrowStatus.SHIPPED) return;                       // re-check state
if (transaction.getAutoReleaseAt() == null ||
    transaction.getAutoReleaseAt().isAfter(LocalDateTime.now())) return;           // re-check time
```
That "double-check under lock" is the correct pattern, and it is tested by `EscrowAutoReleaseConcurrencyTest`. **Claim this in interviews** — most candidates write the scheduler without it.

**Defects to own:**
- `fixedRate` vs `fixedDelay`: `fixedRate` schedules every 5 s regardless of how long the job took; if a run takes 8 s you get overlapping executions on a 1-thread pool (serialised, but the backlog grows). `fixedDelay` (used by `OutboxPublisher`) waits 2 s *after* completion — safer.
- Exceptions are caught and **silently discarded** (the `System.err` print is commented out). A permanently failing escrow is invisible. No metric, no log.
- `expireEscrows` loads **all** `PAYMENT_INITIATED` rows every 5 s. Unbounded query on a scheduled job.
- With K8s `replicas: 2`, both pods run both jobs. Correctness survives (row locks) but you burn 2× the queries and 2× the lock contention. Needs ShedLock or a leader-elected job.
- `scheduler/EscrowAutoReleaseJob.java` is an **empty class** — a planned refactor that never happened.

### F. Execution trace
T+0 s scheduler fires `autoReleaseEscrows` → `SELECT … WHERE status='SHIPPED' AND auto_release_at <= now()` → 3 rows → for each, call `autoReleaseEscrow(id)`, which opens its **own** transaction (proxy call, because it's called on the injected bean from another bean) → lock row → re-verify → transfer money → transition to RELEASED → `save` → commit → lock released.

Note why the proxy works here: `EscrowScheduler` holds an `EscrowService` **bean reference**, so `escrowService.autoReleaseEscrow(...)` goes through the transactional proxy. If it had been a call inside `EscrowService` to `this.autoReleaseEscrow(...)`, `@Transactional` would be **ignored** (no proxy). That distinction is Phase 6's core lesson.

### G. Alternatives
DB-level `pg_cron`; a message queue with delayed delivery (SQS/Kafka delay topics); Quartz; external cron hitting an admin endpoint; event-sourced deadlines.

### H. Trade-offs
Polling is simple and survives restarts (state is in the DB). Its cost is query load and latency granularity (5 s here). A queue gives precise timing but requires the broker to be up and adds a new failure mode. For money with an audit trail, polling + row locks is a defensible, boring, correct choice.

### I. Failure scenario
Buyer confirms delivery at the exact moment the auto-release job fires. Both want `SHIPPED → RELEASED`. The scheduler takes the row lock first, releases, commits. The buyer's request blocks on `findByIdForUpdate`, then sees `RELEASED != SHIPPED` → `IllegalStateException("Escrow cannot be released from status: RELEASED")` → 500 in the UI. Money is correct (one release). UX is wrong (should be 409 "already released"). `EscrowConfirmationFlowTest` covers the reverse ordering.

### J/K. Interview
> **Q:** Your scheduler runs in 2 pods. How do you prevent double release?
> **A:** Three layers in this codebase: (1) the candidate query is only a filter — the authoritative check is redone inside a `@Transactional` method after `SELECT … FOR UPDATE`; (2) `@Version` on the escrow provides an additional optimistic guard; (3) the ledger's account row locks serialise the money movement and the balance check makes a double debit impossible. Belt and braces. What is *missing* is leader election, so you pay 2× the work, and the swallowed exception means a permanently stuck escrow is silent.

> **Follow-up:** *`fixedRate` vs `fixedDelay`?*
> **A:** `fixedRate` keeps a constant start-to-start cadence and will queue or overlap if a run overruns; `fixedDelay` waits for completion plus the delay. For a job that touches money, `fixedDelay` is the safer default because it cannot pile up.

### L. Practice
`expireEscrows` calls `checkExpiry(id)` for **every** `PAYMENT_INITIATED` escrow every 5 s. Write the query that would instead return only candidates that are actually expired, and note which column an index should cover.

---

## 2.6 Configuration, profiles, and the property that does nothing

### A. Basic idea
`application.properties` + environment variables feed `@Value` / `@ConfigurationProperties`.

### B. Why it exists
The same jar must run on your laptop, in Docker, and in K8s with different hosts and secrets.

### C. Analogy
A recipe with "salt to taste" — same recipe, different kitchen.

### D. Java foundation
`System.getenv()`, `.properties` files, `-D` flags.

### E. RevertPay implementation
```properties
spring.datasource.url=${DB_URL}
spring.datasource.username=${DB_USERNAME}
spring.datasource.password=${DB_PASSWORD}
spring.jpa.hibernate.ddl-auto=update
spring.jpa.show-sql=false
jwt.secret=${JWT_SECRET}
app.frontend-url=${APP_FRONTEND_URL:http://localhost:5173}
spring.security.user.name=${APP_USERNAME:revertpay}
spring.security.user.password=${APP_PASSWORD}
logging.level.org.springframework.security=INFO
spring.mail.host=smtp.gmail.com
spring.mail.port=587
spring.data.redis.host=${REDIS_HOST:localhost}
spring.data.redis.port=${REDIS_PORT:6379}
spring.cache.type=redis
spring.kafka.bootstrap-servers=${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
spring.kafka.consumer.group-id=revertpay-group
spring.kafka.producer.acks=all
spring.kafka.producer.properties.enable.idempotence=true
management.endpoints.web.exposure.include=health,info
```
Verified facts:
- `${DB_URL}` has **no default** → the app cannot start without it. Good (fail-fast).
- `app.frontend-url` is **read nowhere** in Java (grep confirms) — dead configuration, while `SecurityConfig` hardcodes `http://localhost:5173` and `PasswordResetService` hardcodes `http://localhost:5173/reset-password?token=`. So the property implies flexibility the code doesn't have.
- `spring.cache.type=redis` enables Redis caching infrastructure, but **no `@EnableCaching` and no `@Cacheable`** exist → the setting does nothing.
- **No profile files** (`application-dev.properties`, `application-test.properties`) and no `@ActiveProfiles` in tests. The 7 `@SpringBootTest` classes therefore require the same real `DB_URL` as production.
- `spring.security.user.*` configures Spring's default in-memory user, which is unused because the security chain has no `formLogin`/`httpBasic` — another dead setting.
- **No Kafka serializer/deserializer properties.** `spring-kafka` must then guess, and with `KafkaTemplate<String,Object>` (JSON) plus a consumer expecting `EscrowEvent`, the default `StringSerializer`/`StringDeserializer` would produce `ClassCastException`/deserialization failure at runtime. This is the concrete reason the Kafka path cannot work end to end today.
- Secrets come from env → correct. `.env` is git-ignored, `.env.example` is committed. Good hygiene.

### F. Execution trace
`port-forward` → `SpringApplication` reads `application.properties` → `${DB_URL}` resolved from container env (`jdbc:postgresql://postgres:5432/revertpay` in compose) → `HikariDataSource` built → `${JWT_SECRET}` → `@Value` into `JwtService.secret` → `Keys.hmacShaKeyFor(secret.getBytes())`, which **throws `WeakKeyException` if < 32 bytes**.

### G. Alternatives
`@ConfigurationProperties` records (typed, validated, refactor-safe); Spring Cloud Config; Vault; K8s Secrets/ConfigMaps only; `application.yml`.

### H. Trade-offs
`@Value` is fine for a handful of scalars; past ~5 related properties, a `@ConfigurationProperties` record gives validation (`@Validated`, `@NotBlank`) and IDE support. Here, `jwt.secret` would *benefit* from an explicit length check rather than discovering it at first login.

### I. Failure scenario
Deploy with `JWT_SECRET=short` → app boots fine → **first login** throws `io.jsonwebtoken.security.WeakKeyException` → `AuthService.verify` → 500. Nothing at startup warned you. A `@ConfigurationProperties` with `@Size(min=32)` would have failed the deploy instead.

### J/K. Interview
> **Q:** How do you manage secrets across environments?
> **A:** Env vars injected from the platform (K8s Secret → container env, or Docker Compose `.env`), never committed; `.env.example` documents the required keys. The improvement here: mount them as files rather than env (env vars leak into `/proc`, `docker inspect`, crash dumps), and add a `@ConfigurationProperties` bean that validates presence/length at startup.

> **Follow-up:** *Why is `ddl-auto=update` unacceptable for production money tables?*
> **A:** It is not reversible, does not drop or rename safely, applies changes transactionally per-statement (so a failed update leaves a half-migrated schema), has no version history, and cannot express data migrations. Flyway/Liquibase give you ordered, checksummed, reviewable, rollback-able migrations; `update` gives you whatever Hibernate guessed.

### L. Practice
Find all three hardcoded `http://localhost:5173` occurrences (`SecurityConfig`, `CorsConfig`, `PasswordResetService`) and say which property should replace each. Note that `CorsConfig` and `SecurityConfig.corsConfigurationSource` are **duplicate CORS configs** — which one wins for a Spring Security request?

---

## Phase 2 completion checklist

- [ ] I can explain IoC in one sentence without saying "inversion of control".
- [ ] I can list the startup order: properties → scan → auto-config → singletons → DDL → Tomcat → runners.
- [ ] I know why the `CommandLineRunner` bootstrap can lose a race with a second replica.
- [ ] I can name 5 layering violations in this repo with file + method.
- [ ] I can explain the double-check-under-lock pattern in `autoReleaseEscrow` and why it exists.
- [ ] I can explain `fixedRate` vs `fixedDelay` and the swallowed-exception risk.
- [ ] I can name 4 dead configuration entries.

**Next:** [[Phase 3 - REST and Request Lifecycle]]
