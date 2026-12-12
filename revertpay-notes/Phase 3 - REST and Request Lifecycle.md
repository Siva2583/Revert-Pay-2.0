# Phase 3 — REST APIs and the Request Lifecycle

← [[Phase 2 - Spring Boot Internals]] | Next: [[Phase 4 - Auth and Security]]

---

## 3.1 The full request lifecycle (one request, every component)

### A. Basic idea
A request passes through: Tomcat → `FilterChain` → `DispatcherServlet` → `HandlerMapping` → argument resolution → your method → return-value handling → response.

### B. Why it exists
HTTP is text on a socket. Someone must parse it, decide which method to call, convert the body to objects, and convert the result back to JSON.

### C. Analogy
An airport: passport control (filters) → check-in desk lookup (handler mapping) → gate (your controller) → baggage handling (serialization) → departure.

### D. Java foundation
A servlet is a Java class with `doGet`/`doPost`. Spring wraps that with a front controller (`DispatcherServlet`).

### E. RevertPay implementation — the exact chain

Request: `POST /api/escrow/5/fund` with `Authorization: Bearer eyJ…`.

```
1. Tomcat (port 8080) accepts TCP, parses HTTP, creates HttpServletRequest/Response,
   dispatches on a worker thread from the pool.

2. Servlet filters, in registration order (Spring Security's chain is itself a single
   DelegatingFilterProxy entry at position 0):
   a) SecurityFilterChain:
      - DisableEncodeUrlFilter, WebAsyncManagerIntegrationFilter, HeaderWriterFilter,
        CorsFilter            ← from .cors(cors -> {}) + corsConfigurationSource bean
      - LogoutFilter, RequestCacheAwareFilter, AnonymousAuthenticationFilter
      - JwtAuthenticationFilter   ← added via .addFilterBefore(..., UsernamePasswordAuthenticationFilter.class)
      - ExceptionTranslationFilter  ← routes AuthenticationException → RestAuthenticationEntryPoint (401)
                                       and AccessDeniedException → RestAccessDeniedHandler (403)
      - AuthorizationFilter         ← enforces .authorizeHttpRequests(...) → anyRequest().authenticated()

3. DispatcherServlet:
   - HandlerMapping (RequestMappingHandlerMapping) matches POST /api/escrow/{id}/fund
     → HandlerMethod(EscrowController#fundTransaction)

4. Method-level security (because @EnableMethodSecurity):
   - The bean EscrowController is actually a CGLIB proxy
   - @PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)") is evaluated
     BEFORE the method body: SpEL parses the string, resolves the bean
     resourceOwnershipService, binds #id from the argument and `authentication` from
     the SecurityContext, calls isBuyer(5, authentication)
     → false ⇒ AccessDeniedException ⇒ 403 via RestAccessDeniedHandler

5. Argument resolution:
   - @PathVariable Long id           → "5" → Long 5 (conversion can fail → 400)
   - HttpServletRequest req          → the raw request (so the app can re-read the header)

6. Method body → EscrowService.fundTransaction(5, token)

7. Return value:
   - EscrowInitiateResponse
   - No @ResponseStatus, no ResponseEntity ⇒ 200 OK
   - Jackson (HttpMessageConverter) serializes fields via getters → application/json

8. Response travels back through the filters (no response filters here except headers).
```

### F. Execution trace with real line numbers (mental model)
```
EscrowController.fundTransaction(5, request)
  └─ extractToken(request) → "eyJ…"
  └─ escrowService.fundTransaction(5, token)
       ├─ jwtService.isTokenValid(token)          ← re-validates what the filter already validated
       ├─ escrowRepository.findById(5)            ← NO LOCK (bug - see Phase 7)
       ├─ jwtService.extractUserId(token)
       ├─ buyer check
       ├─ status != CREATED → throw
       ├─ accountRepository.findByAccountNumber("ACC" + buyerId)
       ├─ accountRepository.findByAccountNumber("ESCROW_HOLDING")
       ├─ ledgerService.transfer(buyer, escrowAccount, amount, 5)
       │    ├─ accountRepository.findByIdForUpdate(min)  ← SELECT … FOR UPDATE
       │    ├─ accountRepository.findByIdForUpdate(max)  ← SELECT … FOR UPDATE
       │    ├─ ledgerEntryRepository.calculateBalance(sourceId)   ← SUM aggregate
       │    ├─ doDebit  → INSERT ledger_entry(type=DEBIT)
       │    └─ doCredit → INSERT ledger_entry(type=CREDIT)
       ├─ transitionService.transition(tx, FUNDED, buyerId, "…")
       │    ├─ isValid(CREATED, FUNDED) → true
       │    ├─ tx.setStatus(FUNDED)
       │    └─ logService.logTransition(...) → INSERT escrow_status_log
       └─ escrowRepository.save(tx) → UPDATE escrow_transaction SET status='FUNDED', version=version+1
  └─ response DTO
```

### G. Alternatives
`@Controller` + view templates (server-side rendering); WebFlux (reactive, non-blocking); gRPC; GraphQL; Spring Data REST (auto-exposed repositories).

### H. Trade-offs
MVC + blocking threads is simple to reason about and matches JDBC/Hibernate. WebFlux scales connections better but breaks the "thread-per-transaction" model that `@Transactional` relies on — which is exactly why this stack is the right choice for a money app.

### I. Failure scenario
Remove `@EnableMethodSecurity` (or use `@Secured` without the right config) and the ownership check silently stops running: any authenticated buyer could fund anyone's escrow. Authorization that fails *open* is worse than no authorization, because tests only prove the happy path.

### J/K. Interview
> **Q:** Where exactly does `@PreAuthorize` run, and what happens if the SpEL references a bean that doesn't exist?
> **A:** It runs in the method-security interceptor around the proxied bean, *before* the method body and *after* filter-based authentication. If the SpEL `@beanName` cannot be resolved, the expression throws `TemplateEvaluationContext`/`BeanCreationException` at evaluation time → wrapped as `AuthorizationServiceException` → 500 (not 403). That is why `@Service("resourceOwnershipService")` explicitly names the bean: without the name, `@resourceOwnershipService` would not resolve.

> **Follow-up:** *`@PreAuthorize` vs the `authorizeHttpRequests` rule — do you need both?*
> **A:** The URL rule is coarse (all authenticated), the method rule is per-operation and can inspect arguments. You need both because the filter chain is the only thing that produces 401 for a missing token; `@PreAuthorize` alone would also yield 403 for anonymous users, which is semantically wrong.

### L. Practice
Trace `POST /api/escrow/5/ship` where user 9 is *not* the seller. Identify the exact object that throws, which handler writes the response, and the JSON body the client receives (see `RestAccessDeniedHandler`).

---

## 3.2 HTTP methods, status codes, and what this API actually returns

### A. Basic idea
The method declares intent (GET reads, POST acts); the status code declares outcome.

### B. Why it exists
Clients, caches, proxies, and monitoring all key off the status code. A 200 with `{"error": "..."}` breaks every one of them.

### C. Analogy
A delivery receipt: "delivered" vs "nobody home" vs "address invalid" are different stamps, not a note on the same stamp.

### E. RevertPay implementation — verified status codes

| Endpoint | Method | Returns | Correct? |
|---|---|---|---|
| `POST /api/auth/register` | POST | `String` → 200 | ⚠️ should be **201** |
| `POST /api/auth/login` | POST | raw JWT **string** → 200 | ⚠️ should be a JSON body `{token}` |
| `POST /api/auth/forgot-password` | POST | `String` → 200 | ✅ (deliberately vague — anti-enumeration) |
| `POST /api/auth/reset-password` | POST | `ResponseEntity` 200/400 | ✅ |
| `POST /api/escrow/initiate` | POST | `EscrowInitiateResponse` 200 | ⚠️ should be **201** |
| `POST /api/escrow/{id}/fund` | POST | DTO 200 | ✅ |
| `POST /api/escrow/{id}/confirm-delivery` | POST | **`void`** → 200, empty body | ⚠️ should return the new state or 204 |
| `POST /api/escrow/{id}/ship` | POST | `void` → 200 | ⚠️ same |
| `POST /api/disputes/.../resolve` | POST | `void` → 200 | ⚠️ same |
| `GET /api/escrow/buyer` | GET | entity `List` 200 | ⚠️ returns entities, not DTOs |
| `GET /api/escrow/{id}/ledger-details` | GET | record 200 | ✅ |
| `GET /api/accounts/{acc}` | GET | `Optional<Account>` 200 | ❌ `Optional` as body |
| missing escrow / user | any | **500** ("An unexpected error occurred") | ❌ should be 404 |
| illegal transition | any | **500** | ❌ should be 409 |
| idempotency mismatch | POST initiate | intended 409, actual **500** | ❌ |
| duplicate email | register | **500** | ❌ should be 409 |
| validation failure | any | 400 with field message | ✅ |
| no token | any protected | 401 JSON via `RestAuthenticationEntryPoint` | ✅ |
| wrong role/owner | any protected | 403 JSON via `RestAccessDeniedHandler` | ✅ |

**The root cause of every ❌ above**: `GlobalExceptionHandler.handleUnexpectedException` catches `Exception`, and Spring resolves the *most specific* handler — but `ResponseStatusException` is an `Exception`, and there is no handler for it, so it lands in the catch-all and gets rewritten to 500. Adding one handler fixes a whole class of bugs:
```java
@ExceptionHandler(ResponseStatusException.class)
public ResponseEntity<Map<String,Object>> handleResponseStatus(
        ResponseStatusException ex, HttpServletRequest request) {
    return buildErrorResponse(HttpStatus.valueOf(ex.getStatusCode().value()),
            ex.getReason(), request);
}
```

### F. Execution trace of a validation failure
`POST /api/escrow/initiate` with `{"amount": -5, …}`:
`EscrowController.initiate(@RequestBody @Valid EscrowInitiateRequest req, …)` → Jackson deserializes → `@Valid` triggers `Validator` → `@Positive` fails → `MethodArgumentNotValidException` → `GlobalExceptionHandler.handleValidationException` → 400:
```json
{"timestamp":"…","status":400,"error":"Bad Request","message":"amount: Amount must be greater than zero","path":"/api/escrow/initiate"}
```
Note: **this happens before your method body runs**, which is why the `Idempotency-Key` check inside the body is never reached for an invalid payload.

### G. Alternatives
`ResponseEntity` everywhere (explicit status); `@ResponseStatus` on the method; `ProblemDetail` (RFC 7807) via `ResponseEntityExceptionHandler`; a `@ControllerAdvice extends ResponseEntityExceptionHandler` for defaults.

### H. Trade-offs
Returning `void` is honest when nothing useful can be returned, but the React code then has to refetch to learn the new status (`BuyerEscrows.confirmDelivery` does exactly that: `await refresh()`). Returning the updated DTO saves a round trip. RFC 7807 `ProblemDetail` is the modern default and this repo's hand-rolled error shape is close to it — it's missing `type`/`instance`.

### I. Failure scenario
The frontend's `getErrorMessage(data, fallback, status)` returns the **fallback** for any `status >= 500` (deliberately hiding internals). So the 500 that should have been "Escrow already released" reaches the user as "The request could not be completed." — the *correct* security decision (don't leak stack traces) sitting on top of an *incorrect* status mapping. Two bugs partially cancelling, producing an undebuggable user experience.

### J/K. Interview
> **Q:** A client retries `POST /api/escrow/5/fund` after a timeout. What should the second call return?
> **A:** Not 500. The operation is idempotent in *effect* (funding is guarded by `status != CREATED`), so the correct answer is **409 Conflict** with a machine-readable code like `ESCROW_ALREADY_FUNDED`, or a 200 replaying the current state if you adopt the idempotent-by-state semantics. What it must never be is a generic 500, because the client cannot distinguish "retry later" from "stop".

> **Follow-up:** *Which of your endpoints are safely retryable?*
> **A:** `GET`s and `POST /initiate` (with `Idempotency-Key`). `fund`, `ship`, `confirm-delivery`, `cancel`, `resolve` are *state-guarded* — a retry after success fails the status check, so no double charge, but the client sees an error. The clean fix is to return the current state with 200 when the requested state is already reached.

### L. Practice
List every endpoint in the repo that returns `void` and write what it *should* return so the React component doesn't need a refetch.

---

## 3.3 DTOs, Jackson, and serialization boundaries

### A. Basic idea
A DTO is a purpose-built object for one direction of one API call. Jackson maps JSON↔Java by matching property names to getters/setters (or record components).

### B. Why it exists
Entities carry persistence concerns (lazy proxies, `@Version`, password hashes, internal flags) that must not leak or must not be trusted from the client.

### C. Analogy
A passport application form: the office has a big internal file on you, but the form only asks what it needs — and you can't write in the "approval" box.

### D. Java foundation
POJOs + reflection. Jackson uses `getX()`/`setX()` (JavaBean) or record components.

### E. RevertPay implementation

**Good DTOs (request side):**
`dto/EscrowInitiateRequest` — three fields, validated:
```java
@NotBlank(message = "Seller account number is required") private String sellerAccountNumber;
@NotBlank(message = "Item name is required")             private String itemName;
@NotNull @Positive @Digits(integer=12, fraction=2)       private BigDecimal amount;
```
`dto/LoginRequest` — `@NotBlank @Email`. `dto/RegisterRequest` — `@NotBlank @Email @NotNull role`. `dto/DisputeRequest` — `@NotNull reason`, `@NotBlank description`.

**Good DTO (response side):** `dto/EscrowLedgerDetailsResponse` — record tree.

**Bad / leaking:**
1. **Entities as request bodies.** `AccountController.saveAccount(@RequestBody Account account)` — the client sets `id`, `ownerType`, `ownerId`, `createdAt`. Classic **mass assignment**. Nothing stops `POST /api/accounts/new {"accountNumber":"ESCROW_HOLDING","ownerType":"SYSTEM","ownerId":0}` (blocked only by the unique constraint).
2. **Entities as response bodies.** `GET /api/escrow/buyer` returns `List<EscrowTransaction>`, which contains `buyer` and `seller` `User` objects. `User.password` is protected **only** by `@JsonIgnore` on the field. Remove that annotation and every escrow list leaks Argon2 hashes.
3. **`Optional` as a body.** `AccountController.findAcc` returns `Optional<Account>`. Jackson has no `Optional` serializer by default in this configuration; the client receives something unhelpful (`{}`), and the frontend `AccountLookup` has to guess.
4. **`Map<String,Object>` as a body.** `UserController.getMyAccount`. Type-unsafe, undocumented.
5. **Validation annotations on a response.** `EscrowInitiateResponse` has `@NotBlank` on `BigDecimal amount` and `EscrowStatus status` — `@NotBlank` on a non-CharSequence is a validation error waiting to happen if anyone ever runs a validator on it.
6. **`public` fields with `@Getter @Setter`** on `EscrowInitiateResponse` — two access paths for the same data.

**JSON naming mismatch you must know about:** the API emits `escrowid` (lowercase, from the field name `public Long escrowid`) and `sellername`, and React defends with:
```js
const escrowId = result?.escrowId ?? result?.escrowid;
const sellerName = result?.sellerName || result?.sellername || "—";
```
This dual-name defensive coding in `EscrowInitiate.jsx` and `utils/escrow.js` (`escrow?.id ?? escrow?.escrowid ?? escrow?.escrowId`) is a code smell that *proves* the contract was never fixed at the source. The right fix: rename the DTO fields to `escrowId`/`sellerName`, or add `@JsonProperty`.

### F. Execution trace
`POST /api/escrow/initiate` body `{"sellerAccountNumber":"ACC21","itemName":"Laptop","amount":100.00}`
→ Jackson constructs `EscrowInitiateRequest` (no-arg ctor from `@NoArgsConstructor`, then setters)
→ `@Valid` → `Validator` → constraints
→ controller passes the DTO to the service (the service **never** sees HTTP)
→ service returns `EscrowInitiateResponse` → Jackson serializes getters → JSON.

### G. Alternatives
MapStruct (compile-time mappers); record DTOs everywhere; `@JsonView` projections; Spring Data **projections** (`interface EscrowSummary { Long getId(); String getStatus(); }`) for read endpoints — that is the cheapest fix for #2 above.

### H. Trade-offs
DTOs double the class count but are the only place you can safely evolve the API. Entity-as-DTO is faster to write and faster to regret. Record DTOs + `@JsonView` or projection interfaces cover 90% of cases with minimal code.

### I. Failure scenario
Someone adds `private String internalRiskScore;` to `EscrowTransaction` for a fraud feature. Because the entity *is* the API response, the field is instantly public on `GET /api/escrow/buyer` and `GET /api/escrow/seller`. No review flag, no test failure. That is the real cost of skipping DTOs.

### J/K. Interview
> **Q:** Why not return the entity?
> **A:** Three reasons: (1) **security** — you expose every column, including ones added later (password hash, internal flags); (2) **coupling** — the DB schema becomes the public API, so a column rename is a breaking change; (3) **lazy loading** — serializing `EscrowTransaction.buyer` triggers a query per row (N+1), and serializing a lazy proxy outside a session throws `LazyInitializationException`.

> **Follow-up:** *Does this repo have the N+1 problem?*
> **A:** Yes, latently. `@ManyToOne` defaults to `FetchType.EAGER` in JPA, so `buyer`/`seller` are *not* proxies — every `findByBuyerId` executes a join or per-row select for both users. For 100 escrows, Hibernate issues the list query plus joins/fetches for 100 buyers and 100 sellers. `PasswordResetToken.user` is `LAZY` (the one place it's explicit). The fix for the list endpoint is a projection or `@EntityGraph`.

### L. Practice
Write the projection interface that would make `GET /api/escrow/buyer` safe and N+1-free, including what the React `EscrowCard` actually reads (`utils/escrow.js` `getParty(escrow.seller, escrow.sellerName)` → needs `seller.name`, `seller.email`).

---

## 3.4 Bean validation — where it runs, what it does not cover

### A. Basic idea
Annotations on fields + `@Valid` on a `@RequestBody` parameter = a validator runs before your method.

### B. Why it exists
You should not hand-write `if (itemName == null || itemName.isBlank())` in every service method.

### C. Analogy
A form at the counter that is checked before it reaches the clerk.

### E. RevertPay implementation

Applied in **three** controllers only:
```java
// AuthController
public String register(@RequestBody @Valid RegisterRequest request)
public String login(@RequestBody @Valid LoginRequest loginRequest)
// EscrowController
public EscrowInitiateResponse initiate(@RequestBody @Valid EscrowInitiateRequest req, …)
```
**Not** applied to: `DisputeController.raiseDispute(@RequestBody DisputeRequest request)` — despite `DisputeRequest` having `@NotNull`/`@NotBlank`. Without `@Valid`, **the annotations do nothing**; the service does a manual null check instead (`if (req == null || req.getReason() == null)`). Same for `respondToDispute` and `resolveDispute`.

Also not validated at all: `Idempotency-Key` (manually checked for null/blank), the JWT, `@PathVariable` (a non-numeric id → `MethodArgumentTypeMismatchException` → 400, which *is* handled).

What validation **cannot** do: cross-field rules (should `amount` ≤ buyer balance? is the seller actually a seller?), business-state rules (status must be CREATED), ownership. Those live in the service — correctly.

### F. Execution trace
`@Valid` → `LocalValidatorFactoryBean` → Hibernate Validator → field constraints → on failure, `MethodArgumentNotValidException` with a `BindingResult` → `GlobalExceptionHandler` picks the **first** field error and returns `"field: message"`.

Note: only the **first** error is returned (`findFirst()`), so the client can't show all problems at once. `BindingResult` has them all.

### G/H. Alternatives & trade-offs
Validate in the service instead (works for non-HTTP callers, e.g. the scheduler; but then HTTP gets 500s instead of 400s). Validate in the DB (constraints catch everything but produce vendor errors). Best practice: **both** — bean validation for a friendly 400, DB constraints as the last line of defence. This repo does the first (partially) and skips the second for `ledger_entry.amount > 0`.

### I. Failure scenario
`DisputeController.raiseDispute` without `@Valid`: a client posts `{"reason": null, "description": null}`. `DisputeService.Underreview` checks `req.getReason() == null` → throws `IllegalArgumentException` → `GlobalExceptionHandler.handleIllegalArgument` → 400. So it *happens* to work for `reason`, but `description` is never checked — a dispute can be created with `description = null`, and `dispute.description` is `@Column(nullable=false)` → `DataIntegrityViolationException` → 500. A validation annotation that is present but not activated is worse than absent, because it looks like a guarantee.

### J/K. Interview
> **Q:** Difference between `@NotNull`, `@NotEmpty`, `@NotBlank`?
> **A:** `@NotNull` rejects only null. `@NotEmpty` rejects null and empty (for String, `""`; for collections, size 0). `@NotBlank` rejects null, empty, and whitespace-only — it is the right one for user-facing text and it only applies to `CharSequence`. Using `@NotBlank` on a `BigDecimal` (as `EscrowInitiateResponse` does) is meaningless and silently ignored.

> **Follow-up:** *Where should "amount must not exceed buyer balance" live?*
> **A:** In the service, inside the transaction, after taking the account lock — because it depends on mutable state that can change between validation and execution. Bean validation sees only the request.

### L. Practice
Add `@Valid` mentally to `DisputeController.raiseDispute` and predict which HTTP status a null `description` now produces versus before.

---

## 3.5 CORS — two configurations, one of them wrong

### A. Basic idea
CORS is a browser rule: a page on origin A may only call origin B if B sends `Access-Control-Allow-Origin` allowing A. Non-browser clients (curl, Postman) ignore it.

### B. Why it exists
Without it, any website could make authenticated requests to your bank using the user's cookies.

### C. Analogy
A guest list at a club. The bouncer (browser) checks whether your name is on the venue's list.

### E. RevertPay implementation — and the conflict

`config/CorsConfig` (MVC-level):
```java
registry.addMapping("/**")
        .allowedOrigins("http://localhost:5173")
        .allowedMethods("GET","POST","PUT","DELETE","OPTIONS")
        .allowedHeaders("*");
```
`config/SecurityConfig` (security-level, the one that matters):
```java
configuration.setAllowedOrigins(List.of("http://localhost:5173"));
configuration.setAllowedMethods(List.of("GET","POST","PUT","DELETE","OPTIONS"));
configuration.setAllowedHeaders(List.of("*"));
configuration.setAllowCredentials(true);
```
plus `.cors(cors -> {})` which tells Spring Security to use a `CorsConfigurationSource` bean — and `SecurityConfig` defines exactly that bean, so **the security-level config wins** and `CorsConfig` is effectively dead for requests that pass through the security chain.

**Problems:**
- Hardcoded `localhost:5173`. In docker-compose the frontend is on `:3000` and is served by Nginx — but if Nginx proxies `/api` to the backend, the browser sees same-origin and CORS never applies. In dev, Vite proxies `/api` too (`vite.config.js`), so **CORS also rarely applies**. That is why nobody noticed.
- `setAllowCredentials(true)` with a fixed origin list is fine; with `"*"` it would be illegal. Currently fine.
- `app.frontend-url` exists in properties and is unused — the "configurable origin" was planned and abandoned.

### F. Execution trace (the one case where CORS matters)
Browser at `http://localhost:5173` calls `http://localhost:8080/api/...` **directly** (no proxy). Preflight `OPTIONS /api/escrow/initiate` with `Access-Control-Request-Headers: authorization, idempotency-key`:
→ `CorsFilter` (inside the security chain) matches origin → responds 200 with `Access-Control-Allow-Origin: http://localhost:5173`, `Allow-Headers: *`, `Allow-Methods: …`
→ browser sends the real POST.
The custom header `Idempotency-Key` is why `allowedHeaders("*")` matters — omit it and the preflight fails with "Request header field idempotency-key is not allowed".

### G. Alternatives
Same-origin deployment behind a reverse proxy (best); `@CrossOrigin` per controller (used on the debug `Bruno`/`TestyController`); Vite dev proxy (already configured).

### H. Trade-offs
`allowedHeaders("*")` + `allowCredentials(true)` is convenient in dev and wider than necessary in prod. Wildcarding headers is generally acceptable; wildcarding *origins* with credentials is not.

### I. Failure scenario
Deploy the frontend at `https://revertpay.example.com` and call the API at `https://api.revertpay.example.com`. Every request fails preflight → the app appears completely broken with `CORS policy` errors in the console, and the backend logs **nothing** (the request was answered, just not by your controller). This is the #1 "it works locally" failure.

### J/K. Interview
> **Q:** Why is CORS not a security mechanism for your API?
> **A:** It protects *browser users* from cross-origin scripted access; it does not stop `curl` or a server-side attacker. Your API's real security is the JWT and the ownership checks. CORS is a browser courtesy — which is why you never "fix" an auth problem by widening CORS.

> **Follow-up:** *Where must CORS be handled in a Spring Security app?*
> **A:** Before the authorization filter — otherwise a preflight `OPTIONS` (which carries no `Authorization` header) is rejected with 401 and the browser never sends the real request. Spring Security's `.cors()` places `CorsFilter` early; `WebMvcConfigurer.addCorsMappings` runs *after* the security chain and therefore cannot rescue preflights.

### L. Practice
Explain why the Vite proxy makes CORS irrelevant in development, and write the one-line Nginx location block that would do the same in the Docker frontend (which does not exist yet — see Phase 13).

---

## 3.6 Error handling — the `@RestControllerAdvice` audit

### A. Basic idea
One class converts exceptions into JSON responses, so controllers stay free of try/catch.

### B. Why it exists
Consistent error shape; no stack traces leaked; one place to change the contract.

### E. RevertPay implementation

`exception/GlobalExceptionHandler` — 5 handlers + 1 catch-all:

| Handler | Status | Used by |
|---|---|---|
| `MethodArgumentNotValidException` | 400 | `@Valid` on register/login/initiate |
| `IllegalArgumentException` | 400 | `LedgerService.transfer` (insufficient balance!), `DisputeService` bad input, `EscrowLedgerDetailsService` not found |
| `NoResourceFoundException` | 404 | static resource miss |
| `MethodArgumentTypeMismatchException` | 400 | `/{id}` non-numeric |
| `Exception` (catch-all) | **500** | everything else |

**The three structural defects:**

1. **The catch-all shadows `ResponseStatusException`.** No handler exists for it, so `EscrowLedgerDetailsController`'s deliberate 401/403/404/500 mapping all collapse into a generic 500. Same for the idempotency `409` in `EscrowService.transactionRequest`.
2. **`IllegalArgumentException` → 400 is semantically wrong for "Insufficient available balance".** A buyer with too little money is not sending a malformed request; that is a **409/422** with a business code. Today the UI shows "Insufficient available balance" as a 400 — accidentally readable, structurally wrong.
3. **No handler for the domain exceptions that exist.** `escrow/InvalidTransitionException`, `org.springframework.dao.DataIntegrityViolationException` (unique email, unique idempotency key, unique account number), `OptimisticLockingFailureException`, `AccessDeniedException`. All become 500. There are also three **empty** exception classes (`IdempotencyConflictException`, `ConcurrentModificationException`, `InsufficientFundsException`) — the intended hierarchy, never finished. Note `exception/ConcurrentModificationException` even shadows `java.util.ConcurrentModificationException` by name, which is a genuine trap.

**Also:** the catch-all **logs nothing**. `handleUnexpectedException` neither logs nor rethrows, so a 500 leaves no trace in the application log. In production you'd be blind. (The frontend deliberately hides 5xx messages, so end to end a failure is completely silent.)

### F. Execution trace
`EscrowTransitionService.transition` throws `InvalidTransitionException` (RuntimeException)
→ propagates through `EscrowService.fundTransaction` (no catch)
→ `@Transactional` proxy: RuntimeException ⇒ **mark rollback-only**, rethrow
→ `DispatcherServlet` → `ExceptionHandlerExceptionResolver` → `GlobalExceptionHandler` → best match is `Exception` → 500, no log.
The transaction *is* correctly rolled back. Only the response and the observability are wrong.

### G. Alternatives
`@ControllerAdvice extends ResponseEntityExceptionHandler` (keeps Spring's own defaults intact — this is the idiomatic base class and would have avoided defect #1); `ProblemDetail`; per-exception handlers; returning `Result` types.

### H. Trade-offs
A single catch-all guarantees no stack trace escapes — good for security, terrible for debuggability. The right balance: catch-all logs at ERROR with the trace, returns a correlation id to the client, and every *expected* failure gets its own handler with a precise status.

### I. Failure scenario
Production: buyers occasionally see "The request could not be completed." Support has no log line, no error id, and the only way to investigate is to reproduce. This is the single highest-value fix in the repo, and it is ~30 lines.

### J/K. Interview
> **Q:** Why order matters in `@ExceptionHandler` resolution?
> **A:** Spring picks the handler with the most specific matching exception type, not the first declared. So the catch-all only wins when nothing closer matches — meaning *adding* a handler for `ResponseStatusException` immediately fixes all those 500s without touching anything else. That's also why an `Exception` catch-all is dangerous: it silently absorbs every new exception type anyone adds later.

> **Follow-up:** *Should a rolled-back transaction be visible to the client?*
> **A:** The client should see a business-level reason ("escrow already funded") when the cause is deterministic, and a generic 500 + correlation id when it's not. Never the stack trace, never the SQL.

### L. Practice
Write the handler set you'd add, with status codes, for: `InvalidTransitionException`, `DataIntegrityViolationException`, `ResponseStatusException`, `OptimisticLockingFailureException`, `AccessDeniedException` (thrown from a service, not the filter).

---

## Phase 3 completion checklist

- [ ] I can recite the 8 steps of the request lifecycle in RevertPay's own class names.
- [ ] I can explain why `@PreAuthorize` runs before the method body and after the filter.
- [ ] I can name 6 endpoints that return the wrong status code and why.
- [ ] I can explain the `Optional`-as-body bug and the entity-as-DTO mass-assignment bug.
- [ ] I know that `DisputeController` has validation annotations that never run.
- [ ] I can explain why CORS is handled in `SecurityConfig` and not `CorsConfig`.
- [ ] I can explain the catch-all-shadowing-`ResponseStatusException` defect and its one-line fix.

**Next:** [[Phase 4 - Auth and Security]]
