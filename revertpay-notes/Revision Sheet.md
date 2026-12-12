# Revision Sheet — Night Before the Interview

← [[00 Home]]

---

## 1. Numbers to have instant recall of

| Thing | Value |
|---|---|
| Escrow states | 9 |
| Legal transitions | 10 |
| Legal-transition test combinations | 81 (9×9) |
| API tables | 10 (`users`, `accounts`, `escrow_transaction`, `ledger_entry`, `escrow_status_log`, `dispute`, `password_reset_tokens`, `outbox_event`, `processed_event`, `audit_log`) |
| `@Transactional` methods in `EscrowService` | 6 of 8 |
| JWT expiry | 1 hour |
| Confirmation window | 40 seconds |
| Auto-release delay after ship | 5 minutes |
| Reset token lifetime | 15 minutes |
| Reset token entropy | 32 bytes / 256 bits |
| Hibernate pool default | 10 connections |
| Kafka partitions / replicas | 3 / 1 |
| JaCoCo gate | 70% line, at `verify` |
| Tests | 34 `@Test`, 7 `@SpringBootTest` |
| Backend replicas in K8s | 2 (HPA 2–6 at 70% CPU) |

## 2. Class → responsibility (one line each)

| Class | Responsibility |
|---|---|
| `EscrowController` | 10 escrow endpoints; extracts bearer tokens manually; `@PreAuthorize` per action |
| `EscrowService` | The escrow transaction scripts: initiate/cancel/confirm/fund/ship/release/expire/auto-release |
| `EscrowTransitionService` | **The state machine.** Whitelist `switch`, throws `InvalidTransitionException`, writes the log |
| `EscrowStatusLogService` | Appends `escrow_status_log` |
| `EscrowRepository` | Derived queries + `findByIdForUpdate` (`PESSIMISTIC_WRITE`) |
| `EscrowScheduler` | Two `@Scheduled(5000)` jobs: auto-release, expire |
| `EscrowLedgerDetailsService` | Read model: transaction + movements + timeline + dispute |
| `LedgerService` | `doDebit`/`doCredit`/`transfer`; ascending-id account locks; balance guard |
| `LedgerEntryRepository` | `calculateBalance` aggregate; reference lookup |
| `AccountService` | Account provisioning; bootstrap of `ESCROW_HOLDING` |
| `AuthService` | Register + verify (Argon2/BCrypt with upgrade) |
| `JwtService` | Sign/verify HS256; `extractUserId`, `isTokenValid` |
| `JwtAuthenticationFilter` | Header → validate → load `User` → `SecurityContext` |
| `SecurityConfig` | Filter chain, `@EnableMethodSecurity`, `PasswordEncoder`, CORS |
| `ResourceOwnershipService` | SpEL-invoked `isBuyer`/`isSeller`/`canAccessDispute` |
| `DisputeService` | Under review, respond, resolve (RELEASE/REFUND + money) |
| `PasswordResetService` | Random token → SHA-256 → email → single-use consume |
| `RedisLockService` | `SET NX PX` + Lua compare-and-delete. **Unused.** |
| `RateLimitService` | `INCR`+`EXPIRE` fixed window. **Unused.** |
| `OutboxPublisher` | `SKIP LOCKED` poll → Kafka. **No producers.** |
| `EscrowEventConsumer` | Dedupe via `processed_event` → `audit_log`. Inert. |
| `GlobalExceptionHandler` | 5 handlers + catch-all that swallows everything to 500 |

## 3. Endpoint table

| Method | Path | Guard | Money | Returns |
|---|---|---|---|---|
| POST | `/api/auth/register` | public | ⚠️ ₹5000 from holding | String |
| POST | `/api/auth/login` | public | — | raw JWT string |
| POST | `/api/auth/forgot-password` | public | — | String |
| POST | `/api/auth/reset-password` | public | — | ResponseEntity |
| GET | `/api/me` | authenticated | — | `Map` |
| POST | `/api/escrow/initiate` | BUYER + `Idempotency-Key` | — | DTO |
| POST | `/api/escrow/{id}/confirm` | isBuyer | — | DTO |
| POST | `/api/escrow/{id}/cancel` | isBuyer | — | DTO |
| POST | `/api/escrow/{id}/fund` | isBuyer | ✅ | DTO |
| POST | `/api/escrow/{id}/ship` | isSeller | — | void |
| POST | `/api/escrow/{id}/confirm-delivery` | isBuyer | ✅ | void |
| GET | `/api/escrow/buyer` | BUYER | — | `List<entity>` |
| GET | `/api/escrow/seller` | SELLER | — | `List<entity>` |
| GET | `/api/escrow/admin` | ADMIN | — | `List<entity>` |
| GET | `/api/escrow/{id}/ledger-details` | inline (admin/buyer/seller) | — | record |
| POST | `/api/escrow/{id}/dispute` | ⚠️ none + inline buyer | — | void |
| GET | `/api/escrow/{id}/dispute` | ADMIN or buyer or seller | — | `Optional<Dispute>` |
| POST | `/api/escrow/{disputeId}/respond` | canAccessDispute | — | void |
| POST | `/api/escrow/{disputeId}/resolve` | ADMIN | ✅ | void |
| GET | `/api/admin/ledger/holding` | ADMIN (class) | — | record |
| POST | `/api/auth/transfer` | ⚠️ **authenticated only** | ✅ | String |
| GET | `/api/accounts/{acc}[/balance|/ledger]` | ⚠️ authenticated only | — | entity/`BigDecimal`/list |
| POST | `/api/accounts/new` | authenticated | — | entity |

## 4. Status-code cheat sheet (actual vs correct)

| Situation | Actual | Correct |
|---|---|---|
| wrong password | 500 | 401 |
| escrow not found | 500 | 404 |
| illegal transition | 500 | 409 |
| double fund | 500 | 409 |
| idempotency key reused, different body | 500 | 409 |
| duplicate email | 500 | 409 |
| insufficient balance | 400 | 409/422 |
| `raiseDispute` by non-buyer | 500 | 403 |
| missing `Idempotency-Key` | 500 | 400 |
| malformed JSON | 500 | 400 |
| validation failure | 400 ✅ | 400 |
| no/expired token | 401 ✅ | 401 |
| wrong role/owner (annotated) | 403 ✅ | 403 |
| `/actuator/health` | 401 ❌ | 200 |

## 5. SQL you should be able to write from memory

```sql
-- balance of one account
SELECT COALESCE(SUM(CASE WHEN type = 'CREDIT' THEN amount ELSE -amount END), 0)
FROM ledger_entry WHERE account_id = ?;

-- global ledger invariant (must be 0)
SELECT COALESCE(SUM(CASE WHEN type = 'CREDIT' THEN amount ELSE -amount END), 0) FROM ledger_entry;

-- the audit trail of one escrow
SELECT id, from_status, to_status, actor_id, reason, timestamp
FROM escrow_status_log WHERE escrow_id = ? ORDER BY timestamp;

-- the money trail of one escrow (needs exactly one pair per movement)
SELECT entry_id, account_id, type, amount, created_at
FROM ledger_entry WHERE reference_id = ? ORDER BY entry_id;

-- candidate escrows for auto-release
SELECT * FROM escrow_transaction WHERE status = 'SHIPPED' AND auto_release_at <= now();

-- the locking read
SELECT * FROM accounts WHERE id = ? FOR UPDATE;

-- the queue claim
SELECT * FROM outbox_event WHERE status = 'PENDING' ORDER BY created_at LIMIT 50 FOR UPDATE SKIP LOCKED;

-- users by role (spot the privilege-escalation evidence)
SELECT role, count(*) FROM users GROUP BY role;
```

## 6. The 30-second architecture pitch

> "React SPA holds the JWT in `localStorage` and calls relative `/api` paths through one `fetch` wrapper. Spring Security is stateless: a `OncePerRequestFilter` validates the HS256 token, reloads the user, and puts a real `User` principal with `ROLE_*` into the `SecurityContext`. Authorization is `@PreAuthorize` — role checks and SpEL ownership checks against `ResourceOwnershipService`. Controllers delegate to services; every money path goes through `LedgerService.transfer`, which locks both account rows `FOR UPDATE` in ascending id order, recomputes the balance from the append-only `ledger_entry` table, and writes one DEBIT and one CREDIT. State changes go through `EscrowTransitionService`, a whitelist `switch` that also appends `escrow_status_log`. Two schedulers drive expiry and auto-release, each re-checking state under a pessimistically locked read. Idempotency is a unique key plus a SHA-256 request fingerprint on escrow creation. Redis and Kafka are implemented as patterns — a Lua distributed lock and a transactional outbox — but neither is wired into the request path."

## 7. Five sentences that must be true when you say them

1. "The balance is **derived**, not stored — `SUM(credits) − SUM(debits)`, so the invariant `SUM(all) = 0` is checkable."
2. "Account locks are taken in **ascending id order** to make ABBA deadlocks impossible."
3. "`@Version` is **redundant** on the four paths that take `FOR UPDATE`, and the **only** guard on fund/ship/cancel."
4. "The schedulers are safe at **two replicas** because the candidate query is only a filter and the decision is re-made under a row lock."
5. "Redis and Kafka are **implemented but not wired**, and I can list exactly why the Kafka path can't work today."

## 8. File path index (fast lookup under pressure)

```
backend/src/main/java/com/revertpay/
  RevertPayApplication.java                 @SpringBootApplication @EnableScheduling + CommandLineRunner
  config/SecurityConfig.java                chain, @EnableMethodSecurity, PasswordEncoder, CORS
  config/CorsConfig.java                    duplicate/dead CORS
  security/JwtAuthenticationFilter.java     header → SecurityContext
  security/JwtService.java                  sign/verify, 1h expiry
  security/ResourceOwnershipService.java    isBuyer / isSeller / canAccessDispute
  security/RestAuthenticationEntryPoint.java 401 JSON
  security/RestAccessDeniedHandler.java    403 JSON
  escrow/EscrowStatus.java                  9 states
  escrow/EscrowTransaction.java             entity: @Version, idempotencyKey, deadlines
  escrow/EscrowTransitionService.java       THE state machine
  escrow/EscrowService.java                 430 lines of transaction scripts
  escrow/EscrowController.java              10 endpoints
  escrow/EscrowScheduler.java               2 × @Scheduled(5000)
  escrow/EscrowRepository.java              findByIdForUpdate
  escrow/EscrowLedgerDetailsService.java    read model
  ledger/LedgerService.java                 transfer + ascending locks
  ledger/LedgerEntryRepository.java         calculateBalance
  account/AccountService.java               ESCROW_HOLDING bootstrap + ₹5000 funding
  account/AccountRepository.java            findByIdForUpdate
  dispute/DisputeService.java               under review / respond / resolve
  user/AuthService.java                     register + verify (hash upgrade)
  user/PasswordResetService.java            256-bit token, SHA-256 stored
  common/RedisLockService.java              SET NX PX + Lua  (UNUSED)
  common/RateLimitService.java              INCR + EXPIRE  (UNUSED)
  kafka/OutboxPublisher.java                SKIP LOCKED poll (NO PRODUCERS)
  kafka/EscrowEventConsumer.java            dedupe → audit_log
  exception/GlobalExceptionHandler.java     catch-all swallows everything
frontend/src/
  App.jsx                                   token state + page state (no router)
  services/request.js                       apiRequest + ApiError
  services/api.js                           URL map
  hooks/useResource.js                      abort + requestId guard
  hooks/useAsyncAction.js                   ref single-flight, pending key
  components/EscrowInitiate.jsx             idempotency ref + status-driven actions
  components/BuyerEscrows.jsx               confirm-delivery / raise dispute
  components/EscrowLifecycle.jsx            renders nothing for terminal states
  utils/formatters.js                       readResponse + getErrorMessage (hides 5xx)
```

## 9. One-page mental model

```
                    ┌─────────── REACT ───────────┐
                    │ App.jsx: token + page state │
                    │ apiRequest → /api/...       │
                    └──────────────┬──────────────┘
                                   │ Bearer JWT
                    ┌──────────────▼──────────────┐
                    │ JwtAuthenticationFilter     │  verify → load User → SecurityContext
                    │ AuthorizationFilter         │  401 if anonymous
                    │ @PreAuthorize               │  role + ownership → 403
                    └──────────────┬──────────────┘
                    ┌──────────────▼──────────────┐
                    │ Controller (@Valid)         │
                    │ Service (@Transactional)    │
                    │   ├ EscrowTransitionService │  whitelist switch + log
                    │   └ LedgerService.transfer  │  FOR UPDATE asc-id + balance guard
                    └──────────────┬──────────────┘
                    ┌──────────────▼──────────────┐
                    │ Hibernate → PostgreSQL      │
                    │ ledger_entry (append-only)  │
                    │ escrow_transaction (@Version)│
                    │ escrow_status_log (audit)   │
                    └─────────────────────────────┘
   sidecars that exist but are not connected:
     RedisLockService (Lua)   OutboxPublisher → Kafka → Consumer → audit_log
```
