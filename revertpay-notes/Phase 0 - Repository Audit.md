# Phase 0 — Repository Audit and Architecture Map

← [[00 Home]] | Next: [[Phase 1 - Java Foundations]]

---

## 1. Repository structure

```
Revert-Pay-2.0/
├── backend/
│   ├── Dockerfile                 # multi-stage, layered jar, non-root
│   ├── pom.xml                    # Spring Boot 4.1.1 / Java 25
│   └── src/main/java/com/revertpay/
│       ├── RevertPayApplication.java      # @SpringBootApplication @EnableScheduling + CommandLineRunner
│       ├── account/                       # Account, AccountController, AccountRepository, AccountService, OwnerType
│       ├── common/                        # RedisLockService, RateLimitService, Bruno*, TestyController, (ApiResponse, ErrorResponse = empty)
│       ├── config/                        # SecurityConfig, CorsConfig, (JwtConfig = empty)
│       ├── dispute/                       # Dispute, DisputeService, DisputeController, repos, enums
│       ├── dto/                           # EscrowInitiateRequest/Response, LoginRequest, RegisterRequest, TransferRequest, Dispute*, EscrowLedgerDetailsResponse
│       ├── escrow/                         # EscrowTransaction, EscrowStatus, EscrowService, EscrowController,
│       │                                   # EscrowTransitionService, EscrowStatusLog(+Service/Repo),
│       │                                   # EscrowScheduler, EscrowLedgerDetailsController/Service, EscrowRepository
│       ├── exception/                      # GlobalExceptionHandler, ApiErrorResponse, + 4 empty stubs
│       ├── kafka/                          # KafkaConfig, EscrowEvent, EscrowEventProducer, EscrowEventConsumer,
│       │                                   # OutboxEvent(+Repo), OutboxPublisher, ProcessedEvent(+Repo), AuditLog(+Repo)
│       ├── ledger/                         # LedgerService, LedgerEntry, LedgerEntryRepository, Type,
│       │                                   # LedgerController, AdminLedgerController, (LedgerType = empty)
│       ├── scheduler/                      # EscrowAutoReleaseJob  (empty placeholder)
│       ├── security/                       # JwtService, JwtAuthenticationFilter, ResourceOwnershipService,
│       │                                   # RestAuthenticationEntryPoint, RestAccessDeniedHandler,
│       │                                   # (CustomUserDetailsService = empty)
│       └── user/                           # User, Role, AuthService, AuthController, UserController,
│                                           # PasswordResetService, PasswordResetToken(+Repo), TestController, (UserService = empty)
├── backend/src/test/java/com/revertpay/   # 14 test classes, 34 @Test
├── frontend/
│   ├── src/main.jsx / App.jsx             # entry; App owns all routing state
│   ├── src/services/                      # api.js (URL constants), request.js (fetch wrapper)
│   ├── src/hooks/                         # useResource.js, useAsyncAction.js, (useAuth.js = empty)
│   ├── src/components/                    # 34 components (AuthScreen, EscrowInitiate, Buyer/Seller/AdminEscrows, LedgerTable…)
│   ├── src/context/AuthContext.jsx        # EMPTY
│   ├── src/pages/*, src/routes/AppRoutes.jsx  # EMPTY stubs
│   └── vite.config.js                     # /api → http://localhost:8080
├── docker-compose.yml                     # postgres + redis + kafka + backend + frontend
├── k8s/                                   # namespace, configmap, secret, postgres(statefulset), redis, kafka, backend(+HPA), frontend(+ingress)
├── .github/workflows/ci.yml               # backend tests, frontend lint+build, docker builds
└── docs/                                  # pre-existing course material (testing/docker/redis/kafka/k8s)
```

### Things that look like features but are empty files

Treat this list as "namespace pollution to defend". It is honest to say "these are scaffolding left from earlier experiments".

`config/JwtConfig.java`, `security/CustomUserDetailsService.java`, `user/UserService.java`, `ledger/LedgerType.java`, `scheduler/EscrowAutoReleaseJob.java`, `common/ApiResponse.java`, `common/ErrorResponse.java`, `exception/IdempotencyConflictException.java`, `exception/ConcurrentModificationException.java`, `exception/InsufficientFundsException.java`, `dispute/DisputeResolution.java`, `dispute/DisputeResponse.java`, `dispute/DisputeResponseRepository.java`.
Frontend: `context/AuthContext.jsx`, `hooks/useAuth.js`, `pages/*.jsx`, `routes/AppRoutes.jsx`, `services/authService.js`, `utils/constants.js`, `styles/global.css`.

Also: **`frontend/Dockerfile` does not exist**, yet `docker-compose.yml` and `ci.yml` both build it → `docker compose up --build` and the CI `docker` job fail.

---

## 2. Complete architecture (what actually runs)

```mermaid
flowchart TB
    subgraph Browser
        R[React 19 SPA<br/>App.jsx owns page state]
        LS[(localStorage 'token')]
        R <--> LS
    end

    subgraph Spring Boot monolith :8080
        direction TB
        F[JwtAuthenticationFilter]
        SC[SecurityConfig chain<br/>stateless, csrf off]
        C[Controllers<br/>EscrowController / AuthController /<br/>AccountController / DisputeController / LedgerController]
        S[Services<br/>EscrowService / LedgerService / AccountService /<br/>DisputeService / AuthService / PasswordResetService]
        T[EscrowTransitionService<br/>state machine]
        REPO[Spring Data JPA repositories]
        SCH[Schedulers<br/>EscrowScheduler / OutboxPublisher]
    end

    PG[(PostgreSQL 16<br/>10 tables)]
    RD[(Redis 7<br/>NOT used in request path)]
    KF[(Kafka 3.9<br/>topics declared, never published)]

    R -->|fetch /api/*, Bearer JWT| F
    F --> SC --> C --> S
    S --> T
    S --> REPO
    T --> REPO
    REPO -->|Hibernate SQL| PG
    SCH --> REPO
    SCH -.->|declared only| KF
    S -.->|RedisLockService / RateLimitService never invoked| RD
```

Legend: solid = executes today. dotted = code exists, no caller.

### Layer responsibilities

| Layer | Classes | Receives | Returns | Fails how |
|---|---|---|---|---|
| React UI | `App.jsx`, `components/*` | JSON | JSX | renders `ErrorState`, Toast |
| HTTP client | `services/request.js` `apiRequest` | path + options | parsed JSON or throws `ApiError` | network error / non-2xx |
| Auth filter | `JwtAuthenticationFilter` | `Authorization: Bearer …` | populates `SecurityContext` | clears context, request continues unauthenticated |
| Authorization | `SecurityConfig`, `@PreAuthorize`, `ResourceOwnershipService` | `Authentication` | allow / 401 / 403 | EntryPoint / AccessDeniedHandler JSON |
| Controller | `EscrowController` etc. | DTO + token | DTO or entity | `GlobalExceptionHandler` |
| Service | `EscrowService`, `LedgerService` | entities + DTO | entity / DTO | RuntimeException → 500 |
| State machine | `EscrowTransitionService` | (tx, from, to) | mutation + `EscrowStatusLog` | `InvalidTransitionException` |
| Repository | `EscrowRepository`, `LedgerEntryRepository` | JPQL params | `Optional`/`List` | `DataAccessException` |
| Database | PostgreSQL | SQL | rows | constraint violation / deadlock |

**Why this beats one big class:** each layer is independently testable (`EscrowTransitionServiceTest` needs zero DB and zero Spring), the state machine has exactly one place where illegal money movement can be blocked, and the ledger is the only component allowed to write `ledger_entry`. Put it in one class and every new payment step re-implements the rules.

### Dependency map (actual class names)

```
AuthController ──► AuthService ──► UserRepository
        │                    ├──► PasswordEncoder (DelegatingPasswordEncoder: argon2, bcrypt)
        │                    ├──► JwtService
        │                    └──► AccountService ──► AccountRepository
        │                                        └──► LedgerService
        └──► PasswordResetService ──► PasswordResetTokenRepository, JavaMailSender

EscrowController ──► EscrowService ──► EscrowTransitionService ──► EscrowStatusLogService ──► EscrowStatusLogRepository
   │                              ├──► EscrowRepository
   │                              ├──► AccountRepository
   │                              ├──► LedgerService ──► LedgerEntryRepository, AccountRepository
   │                              ├──► UserRepository
   │                              └──► JwtService
   └── @PreAuthorize("@resourceOwnershipService.isBuyer(...)") ──► EscrowRepository

DisputeController ──► DisputeService ──► DisputeRepository, EscrowRepository,
                                        EscrowTransitionService, LedgerService, AccountService

EscrowLedgerDetailsController ──► EscrowLedgerDetailsService ──► EscrowRepository, EscrowStatusLogRepository,
                                        LedgerEntryRepository, AccountRepository, DisputeRepository, UserRepository

EscrowScheduler ──► EscrowRepository + EscrowService.autoReleaseEscrow / checkExpiry
OutboxPublisher ──► OutboxEventRepository + KafkaTemplate      (no producer writes outbox rows)
```

---

## 3. Frontend ↔ Backend ↔ Database connection map

| Frontend call site | `services/api.js` key | HTTP | Backend endpoint | Controller method | Table(s) touched |
|---|---|---|---|---|---|
| `AuthScreen.jsx` submit | `login` | POST | `/api/auth/login` | `AuthController.login` | `users`, `password_reset_tokens`(read) |
| `AuthScreen.jsx` register | `register` | POST | `/api/auth/register` | `AuthController.register` | `users`, `accounts`, `ledger_entry` |
| `AuthScreen.jsx` forgot | `forgotPassword` | POST | `/api/auth/forgot-password` | `AuthController.forgotPassword` | `password_reset_tokens` |
| `ResetPassword.jsx` | `resetPassword` | POST | `/api/auth/reset-password` | `AuthController.resetPassword` | `users`, `password_reset_tokens` |
| `Overview.jsx`, `MyAccount.jsx` | `me` | GET | `/api/me` | `UserController.getMyAccount` | `users`, `accounts`, `ledger_entry` |
| `EscrowInitiate.jsx` | `escrowInitiate` | POST + `Idempotency-Key` | `/api/escrow/initiate` | `EscrowController.initiate` | `escrow_transaction` |
| `EscrowInitiate.jsx` confirm / cancel / fund | `escrowAction(id,'confirm'|'cancel'|'fund')` | POST | `/api/escrow/{id}/{action}` | `EscrowController.confirmTransaction` / `cancelTransaction` / `fundTransaction` | `escrow_transaction`, `escrow_status_log`, `ledger_entry`, `accounts` |
| `SellerEscrows.jsx` | `escrowAction(id,'ship')` | POST | `/api/escrow/{id}/ship` | `EscrowController.escrowInitiateShip` | `escrow_transaction`, `escrow_status_log` |
| `BuyerEscrows.jsx` | `escrowAction(id,'confirm-delivery')` | POST | `/api/escrow/{id}/confirm-delivery` | `EscrowController.escrowConfirm` | `escrow_transaction`, `escrow_status_log`, `ledger_entry` |
| `Overview/BuyerEscrows` | `buyerEscrows` | GET | `/api/escrow/buyer` | `EscrowController.getBuyerTransactions` | `escrow_transaction` |
| `SellerEscrows.jsx` | `sellerEscrows` | GET | `/api/escrow/seller` | `EscrowController.getSellerTransactions` | `escrow_transaction` |
| `AdminEscrows.jsx` | `adminEscrows` | GET | `/api/escrow/admin` | `EscrowController.getAdminDisputes` | `escrow_transaction` |
| `BuyerEscrows.jsx` | `raiseDispute(id)` | POST | `/api/escrow/{id}/dispute` | `DisputeController.raiseDispute` | `dispute`, `escrow_transaction`, `escrow_status_log` |
| `Seller/Admin` | `getDispute(id)` | GET | `/api/escrow/{escrowId}/dispute` | `DisputeController.getDisputes` | `dispute` |
| `SellerEscrows.jsx` | `respondToDispute(disputeId)` | POST | `/api/escrow/{disputeId}/respond` | `DisputeController.respondToDispute` | `dispute` |
| `AdminEscrows.jsx` | `resolveDispute(disputeId)` | POST | `/api/escrow/{disputeId}/resolve` | `DisputeController.resolveDispute` | `dispute`, `escrow_transaction`, `ledger_entry` |
| `LedgerTable.jsx` | `getEscrowLedgerDetails(id)` | GET | `/api/escrow/{id}/ledger-details` | `EscrowLedgerDetailsController.getLedgerDetails` | `escrow_transaction`, `ledger_entry`, `escrow_status_log`, `dispute`, `accounts` |
| `AdminLedger.jsx`, `Overview` | `adminLedger` | GET | `/api/admin/ledger/holding` | `AdminLedgerController.getHoldingAccount` | `accounts`, `ledger_entry` |
| `AccountLookup.jsx` | `getAccount`, `getBalance`, `getLedger` | GET | `/api/accounts/{acc}` , `/balance` , `/ledger` | `AccountController.*` | `accounts`, `ledger_entry` |
| `CreateAccount.jsx` | `createAccount` | POST | `/api/accounts/new` | `AccountController.saveAccount` | `accounts` |

Unused-in-UI (dead client surface): `API.transfer` → `POST /api/auth/transfer` → `LedgerController.transfer`. The `Transfer.jsx` component exists but `App.jsx` never imports it; `Dashboard.jsx` / `Navbar.jsx` are also unused.

---

## 4. Implemented features (real, verified)

1. **Registration + login** with Argon2 hashing and transparent legacy-BCrypt upgrade (`AuthService.verify`).
2. **JWT issuance/validation** (HS256, 1h expiry, claims `sub`/`email`/`role`).
3. **Stateless security chain** + method-level `@PreAuthorize` with **resource ownership** checks (`ResourceOwnershipService`).
4. **Password reset** — SHA-256-hashed single-use tokens, 15-minute expiry, prior-token invalidation, Gmail SMTP send.
5. **Escrow state machine** with 9 states and a whitelist transition table (`EscrowTransitionService.isValid`).
6. **Escrow audit log** — every transition appends `escrow_status_log` (from, to, actor, reason, timestamp).
7. **Double-entry ledger** — `LedgerEntry(Type.DEBIT|CREDIT)`, balance always derived by SQL aggregate, never stored.
8. **Atomic fund/release money movement** — `LedgerService.transfer` inside the caller's transaction with ascending-id account locks.
9. **Idempotency** — `Idempotency-Key` header + SHA-256 request fingerprint + unique column; mismatch → conflict.
10. **Optimistic concurrency** — `@Version` on `EscrowTransaction`.
11. **Pessimistic locking** on escrow rows and account rows (`@Lock(PESSIMISTIC_WRITE)`).
12. **Scheduled auto-release** of SHIPPED escrows past `autoReleaseAt`, and **scheduled expiry** of PAYMENT_INITIATED past `confirmationDeadline`, both re-checked under lock.
13. **Disputes** — raise (buyer, from SHIPPED) → seller respond → admin resolve (RELEASE/REFUND) with ledger movement in one transaction.
14. **Escrow ledger-details read model** — one endpoint aggregating transaction + movements + timeline + dispute for the UI modal.
15. **React SPA** with role-derived navigation, loading skeletons, error/empty states, confirmation dialogs.
16. **A real test suite** — state-machine exhaustiveness test, rollback test, concurrency tests, ownership tests.
17. **Docker Compose stack** (postgres/redis/kafka/backend) + **K8s manifests** with probes and HPA.

## 5. Advanced concepts discovered (with honesty flags)

| Concept | Where | Status |
|---|---|---|
| State machine | `EscrowTransitionService` | ✅ implemented |
| Double-entry ledger | `LedgerService`, `Type` | ✅ implemented |
| Derived balance | `LedgerEntryRepository.calculateBalance` | ✅ |
| Pessimistic locking | `findByIdForUpdate` in 2 repos | ✅ |
| Optimistic locking | `@Version` on `EscrowTransaction` | ✅ (no retry logic) |
| Idempotency key | `EscrowService.transactionRequest` | ⚠️ implemented, not atomic |
| Deadlock avoidance | ascending-id lock order in `LedgerService.transfer` | ✅ |
| Transactional outbox | `OutboxEvent` + `OutboxPublisher` | ❌ nothing writes outbox rows |
| Kafka producer/consumer | `EscrowEventProducer.publish` | ❌ never called (consumer only tested in isolation) |
| DLT + retry | `KafkaConfig.kafkaErrorHandler` | ⚠️ wired in config, unused in practice |
| Redis distributed lock | `RedisLockService` (Lua compare-and-delete) | ❌ not called from main code |
| Redis rate limiting | `RateLimitService` | ❌ not called |
| Redis caching | `spring.cache.type=redis` | ❌ no `@Cacheable` anywhere |
| Saga / messaging choreography | — | ❌ absent |
| DB migrations | — | ❌ `ddl-auto=update` |
| Refresh tokens | — | ❌ absent |

## 6. Missing / partial / broken

**Security-critical**
- `RegisterRequest` accepts `role` → **anyone can self-register as ADMIN**.
- `POST /api/auth/transfer` (`LedgerController`) has **no authorization at all** — any authenticated user can move money between any two accounts.
- `AccountController` endpoints (`/{acc}`, `/{acc}/balance`, `/{acc}/ledger`, `/new`) have **no ownership check** — any logged-in user can read any account and create accounts with arbitrary `ownerId`.
- Token stored in `localStorage` (XSS-exfiltratable), no refresh/rotation, 1h hard expiry with no client refresh → user silently breaks mid-session.
- CORS hardcoded to `http://localhost:5173` in `SecurityConfig.corsConfigurationSource`, while the Docker frontend is served on `:3000`; `app.frontend-url` property is read nowhere.

**Correctness**
- `AuthService.register` → `AccountService.createAccount` transfers ₹5000 **from `ESCROW_HOLDING`**, which starts at balance 0 → `IllegalArgumentException("Insufficient available balance")` on a fresh database. Registration is also **not transactional**, so the `users` row persists even when funding fails.
- `EscrowService.transactionRequest` has **no `@Transactional`**; idempotency is a read-then-write race; the unique constraint surfaces as a 500, not a replay.
- `EscrowService.shipTransaction` has **no `@Transactional`** → `escrow_status_log` row can persist while the status update rolls back.
- `GlobalExceptionHandler` has `@ExceptionHandler(Exception.class)` returning 500, which **shadows `ResponseStatusException`** — so `EscrowLedgerDetailsController`'s deliberate 401/403/404 and the idempotency 409 all surface as 500.
- Two balance implementations: SQL `calculateBalance` vs Java loop in `AccountController.findBalance` / `UserController.getMyAccount`.
- `EscrowInitiateResponse` annotates non-String fields (`BigDecimal amount`, `EscrowStatus status`) with `@NotBlank` — meaningless on response DTOs.
- `@Column(nullable=false) unique` on `idempotency_key` but `transactionRequest` is the only writer.

**Frontend**
- No router; `page` string in `App.jsx` with `getAllowedPages(role)` guard — role read from an **unverified** decoded JWT (display-only protection; server still enforces).
- `frontend/Dockerfile` missing → compose/CI frontend image build fails.
- 8 empty stub files; `Transfer.jsx`, `Dashboard.jsx`, `Navbar.jsx` orphaned.

**Infrastructure**
- `ddl-auto=update` in every profile; no migrations.
- No `test` profile and no Testcontainers usage despite the dependency → the 7 `@SpringBootTest` classes need a live `DB_URL`, so `mvn test` fails on a clean machine (and probably in CI).
- Two replicas in K8s run `@Scheduled` jobs with no ShedLock → duplicated scheduler work (currently harmless only because of DB row locks).
- No pagination on any list endpoint.
- `System.out.println` used for logging in `AccountController`/`AccountService`/`EscrowLedgerDetailsController`.
- Actuator exposes `health,info` only; no metrics/tracing.

---

## 7. Proposed roadmap (adapted to this repo)

| Phase | Focus | Why this order |
|---|---|---|
| 1 | Java foundations actually used | You must read the code fluently before judging it |
| 2 | Spring Boot internals | Explains *why* constructor injection and proxies matter later |
| 3 | REST + request lifecycle | One request, end to end, before security |
| 4 | Auth & security | Everything after this needs a token |
| 5 | JPA & schema | The data model is the product |
| 6 | Transactions & ACID | Prerequisite for every money bug |
| 7 | Concurrency & locking | The interview differentiator |
| 8 | Escrow state machine | Domain core |
| 9 | Ledger + idempotency | Money correctness |
| 10 | React architecture | Then the full picture |
| 11 | Full-stack traces | Integration |
| 12 | Failure drills | Debugging muscle |
| 13 | Production readiness + Redis/Kafka/Docker/K8s | Trade-off talk |
| 14 | Defence interview | Synthesis |

---

## Practice before Phase 1

Open `backend/src/main/java/com/revertpay/escrow/EscrowService.java` and answer, without help:

1. How many `@Transactional` methods are on this class, and which money-moving method is **missing** the annotation?
2. Which method reads the escrow row with a **pessimistic** lock, and which reads it with a plain `findById`?
3. Name three places that throw `RuntimeException` where an interviewer would expect a domain exception.

Write your answers down. We check them at the start of Phase 1.
