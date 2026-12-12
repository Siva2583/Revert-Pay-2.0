# Phase 11 — Complete Frontend → Backend → Database Traces

← [[Phase 10 - React Frontend]] | Next: [[Phase 12 - Failure Scenarios]]

> Five traces. Rehearse them until you can draw each on a whiteboard in under two minutes, with table names and SQL.

---

## Trace A — Login

```
[Browser] AuthScreen.jsx  submit(event)
   │  preventDefault, if (pending) return
   │  payload = { email, password }
   ▼
[Browser] useAsyncAction.run("login", …)        ← pending="login", buttons disabled
   ▼
[Browser] apiRequest("/api/auth/login", { method:"POST", body:payload })
   │  Content-Type: application/json
   │  no Authorization header (public endpoint)
   ▼
[Network] POST /api/auth/login
          {"email":"a@x.com","password":"pw"}
   ▼
[Vite dev server] proxy /api → http://localhost:8080
   ▼
[Tomcat 8080] → Servlet filter chain
   ▼
[Spring Security] SecurityFilterChain
   ├─ CorsFilter (no preflight for same-origin/proxied)
   ├─ JwtAuthenticationFilter → no Authorization header → does nothing
   ├─ AuthorizationFilter → requestMatchers("/api/auth/login").permitAll() → PASS
   ▼
[DispatcherServlet] HandlerMapping → AuthController#login
   ▼
[Validation] @Valid LoginRequest → @NotBlank @Email → pass
   ▼
[Controller] AuthController.login(loginRequest) → AuthService.verify(loginRequest)
   ▼
[Service] AuthService.verify
   ├─ userRepository.findByEmail("a@x.com")
   │     → SELECT * FROM users WHERE email = ?           (unique index)
   │     → Optional.empty? → RuntimeException("Invalid email or password")
   ├─ storedHash = user.getPassword()                    ← "{argon2}$argon2id$…"
   ├─ startsWith("{argon2}") → passwordEncoder.matches(raw, hash)
   │     → DelegatingPasswordEncoder routes to Argon2PasswordEncoder
   │     → verifies salt+params+digest  (~50-100 ms, intentionally slow)
   ├─ mismatch → RuntimeException("Invalid email or password")
   ├─ (legacy path: "$2a$" → BCrypt, then re-hash to argon2 + UPDATE users)
   └─ jwtService.generateToken(user)
         Jwts.builder().subject("7").claim("email").claim("role","BUYER")
             .issuedAt(now).expiration(now+1h).signWith(hmacShaKey(secret)).compact()
   ▼
[Controller returns] String (the raw JWT)   ← text/plain, status 200
   ▼
[BROWSER] readResponse: content-type is not JSON → returns the raw text
   const newToken = typeof data === "string" ? data : data?.token
   onLogin(newToken) → localStorage.setItem("token", …) → setToken → re-render
   ▼
[Browser] getRoleFromToken(token) → jwtDecode → "BUYER" → getAllowedPages → Sidebar + Overview
   ▼
[Browser] Overview mounts → useResource → apiRequest("/api/me", { token })
```

**What every layer can fail with**

| Layer | Failure | What the user sees |
|---|---|---|
| network | offline/DNS | `TypeError: Failed to fetch` → ApiError? No — a raw TypeError; `catch` shows `authError.message` = "Failed to fetch" |
| proxy | backend down | 502 from Vite → `getErrorMessage` with status 502 ≥ 500 → generic fallback |
| security | n/a (permitAll) | — |
| validation | bad email format | 400 `"email: must be a well-formed email address"` |
| service | unknown email / wrong password | `RuntimeException` → catch-all → **500** "An unexpected error occurred" → frontend shows "Sign in could not be completed." |
| service | SMTP down (forgot-password only) | `MailException` → 500 |
| config | `JWT_SECRET` < 32 bytes | `WeakKeyException` swallowed by `isTokenValid`? No — `generateToken` throws → 500 |

**The most important line in this trace:** an invalid password returns **500**, not 401. `AuthService.verify` throws `RuntimeException`, and `GlobalExceptionHandler` only has a catch-all for that. An interviewer will ask "what does a wrong password return?" — the answer is *"it should be 401; in my code it's 500, because I never created a domain exception for authentication failure and my catch-all absorbs everything. That's on my fix list: `InvalidCredentialsException` → 401."*

---

## Trace B — Initiate an escrow (with idempotency)

```
[Browser] EscrowInitiate.jsx  submit(event)
   │  payload = {sellerAccountNumber:"ACC13", itemName:"Laptop", amount:50000}
   │  fingerprint = JSON.stringify(payload)
   │  if (idempotencyRef.current.fingerprint !== fingerprint)
   │        idempotencyRef.current = { fingerprint, key: crypto.randomUUID() }   ← stable on retry
   ▼
[Browser] apiRequest(API.escrowInitiate, {
   │     token, method:"POST",
   │     headers: { "Idempotency-Key": key },
   │     body: payload })
   │  → Authorization: Bearer <jwt>
   │  → Content-Type: application/json
   ▼
[Network] POST /api/escrow/initiate
   ▼
[Security] JwtAuthenticationFilter
   ├─ isTokenValid → verify HMAC signature + exp
   ├─ extractUserId → sub = "7"
   ├─ userRepository.findById(7)          → SELECT * FROM users WHERE id = 7
   ├─ authorities = [ROLE_BUYER]
   └─ SecurityContextHolder.setAuthentication(UsernamePasswordAuthenticationToken(user, null, [ROLE_BUYER]))
   AuthorizationFilter → anyRequest().authenticated() → PASS
   ▼
[Method security] @PreAuthorize("hasRole('BUYER')") on EscrowController.initiate → PASS
   ▼
[Controller] EscrowController.initiate(@RequestBody @Valid EscrowInitiateRequest, HttpServletRequest)
   ├─ @Valid: @NotBlank sellerAccountNumber / itemName, @NotNull @Positive @Digits amount  → pass
   ├─ extractToken(request) → substring(7)
   ├─ idempotencyKey = request.getHeader("Idempotency-Key")   ← null/blank → RuntimeException → 500
   └─ escrowService.transactionRequest(req, token, idempotencyKey)
   ▼
[Service] EscrowService.transactionRequest     ⚠️ NO @Transactional
   ├─ requestHash = SHA-256("ACC13|50000|Laptop")
   ├─ escrowRepository.findByIdempotencyKey(key)
   │     → SELECT * FROM escrow_transaction WHERE idempotency_key = ?
   │     ├─ present + hash matches → buildInitiateResponse(previous)   ← REPLAY
   │     └─ present + hash differs → ResponseStatusException(409)     ← becomes 500 ⚠️
   ├─ accountService.findByAccountNumber("ACC13")
   │     → SELECT * FROM accounts WHERE account_number = 'ACC13'
   │         (unique index; JPA entity state: DETACHED after the call returns)
   ├─ sellerId = sellerAccount.getOwnerId()
   ├─ amount validation (null, signum <= 0) → 400
   ├─ jwtService.isTokenValid(token)   ← re-validates what the filter already did
   ├─ buyerId = extractUserId(token)
   ├─ userRepository.findById(buyerId)  → User buyer
   ├─ userRepository.findById(sellerId) → User seller
   ├─ seller.getRole() == SELLER?  buyerId != sellerId?  buyer.getRole() == BUYER?
   ├─ new EscrowTransaction()
   │     buyer, seller, itemName, amount
   │     status = PAYMENT_INITIATED
   │     createdAt = now (set twice — second wins)
   │     idempotencyKey, requestHash
   │     confirmationDeadline = now + 40s
   └─ escrowRepository.save(tx)   ← its own transaction (no @Transactional on the method)
         → INSERT INTO escrow_transaction
             (buyer_id, seller_id, item_name, amount, status, created_at,
              idempotency_key, request_hash, version, confirmation_deadline)
           VALUES (7, 8, 'Laptop', 50000, 'PAYMENT_INITIATED', now, 'k1', 'h1', 0, now+40s)
         → version starts at 0
   ▼
[Response] EscrowInitiateResponse { escrowid: 21, status: PAYMENT_INITIATED,
                                    sellername: "Seller", itemName: "Laptop", amount: 50000 }
   ▼
[Browser] setResult(data) → renders the review card + EscrowLifecycle
          resets the idempotency ref, clears the form, toast "Payment initiated"
```

**SQL executed (count them):**
1. `SELECT * FROM users WHERE id = 7` (filter)
2. `SELECT * FROM escrow_transaction WHERE idempotency_key = ?` (idempotency)
3. `SELECT * FROM accounts WHERE account_number = 'ACC13'`
4. `SELECT * FROM users WHERE id = 7` (again, in the service)
5. `SELECT * FROM users WHERE id = 8`
6. `INSERT INTO escrow_transaction …`

**Six statements, two of which are the same user lookup.** That's the duplicated-auth-layer cost, and it's a good concrete answer to "what would you refactor?"

**Failure matrix**

| Cause | Status | Body |
|---|---|---|
| no `Idempotency-Key` header | 500 | "An unexpected error occurred" (should be 400) |
| token expired between filter and service | 500 (`AccessDeniedException` in service) | generic (should be 401) |
| seller account missing | 500 | generic (should be 404) |
| account exists but owner isn't a SELLER | 500 | generic (should be 422) |
| buyer == seller | 500 | generic (should be 400) |
| amount ≤ 0 | 400 | "Amount must be greater than zero" ✅ |
| same key, different payload | 500 | generic (should be 409) |
| same key, concurrent duplicate | 500 `DataIntegrityViolation` | generic (should be replay) |

---

## Trace C — Fund the escrow (money moves)

```
[Browser] EscrowInitiate.jsx  Fund escrow button → setConfirmation("fund") → ConfirmDialog
          onConfirm={() => performAction("fund")}
   ▼
[Browser] apiRequest("/api/escrow/21/fund", { token, method:"POST" })   ← no body
   ▼
[Security] filter → ROLE_BUYER in SecurityContext
[Method security] @PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")
   ├─ SpEL: bean resourceOwnershipService, args 21L and the Authentication
   └─ EscrowRepository.findById(21) → SELECT * FROM escrow_transaction WHERE id = 21
        buyer.id == principal.id ?  → true → PASS                                   ← query #1
   ▼
[Controller] EscrowController.fundTransaction(21, request) → extractToken → escrowService.fundTransaction(21, token)
   ▼
[Service] EscrowService.fundTransaction      @Transactional  (TX begins)
   ├─ jwtService.isTokenValid(token)
   ├─ escrowRepository.findById(21)                                            ← query #2, ⚠️ NO LOCK
   │     status = CREATED ?  yes
   ├─ buyerId = extractUserId(token)
   ├─ buyerId.equals(tx.getBuyer().getId()) ? yes
   ├─ status != CREATED ? no → continue
   ├─ accountRepository.findByAccountNumber("ACC7")                            ← query #3
   ├─ accountRepository.findByAccountNumber("ESCROW_HOLDING")                  ← query #4
   ├─ ledgerService.transfer(buyer, escrowAccount, 50000, 21)   ← joins TX
   │    ├─ Objects.requireNonNull ×3
   │    ├─ source.getId() (12) != destination.getId() (1)
   │    ├─ amount.signum() > 0
   │    ├─ firstId = 1, secondId = 12
   │    ├─ accountRepository.findByIdForUpdate(1)
   │    │     → SELECT * FROM accounts WHERE id = 1 FOR UPDATE                 ← query #5 (row lock)
   │    ├─ accountRepository.findByIdForUpdate(12)
   │    │     → SELECT * FROM accounts WHERE id = 12 FOR UPDATE                ← query #6 (row lock)
   │    ├─ ledgerEntryRepository.calculateBalance(12)
   │    │     → SELECT COALESCE(SUM(CASE WHEN type='CREDIT' THEN amount ELSE -amount END),0)
   │    │       FROM ledger_entry WHERE account_id = 12                       ← query #7 (⚠️ no index)
   │    ├─ balance(5000) < 50000 → IllegalArgumentException("Insufficient available balance")  ← if broke
   │    ├─ doDebit(ACC7, 50000, 21)
   │    │     → INSERT INTO ledger_entry (account_id, type, amount, created_at, reference_id)
   │    │       VALUES (12, 'DEBIT', 50000, now, 21)                          ← deferred to flush
   │    └─ doCredit(HOLDING, 50000, 21)
   │          → INSERT … VALUES (1, 'CREDIT', 50000, now, 21)
   ├─ transitionService.transition(tx, FUNDED, buyerId, "Escrow funded successfully")
   │    ├─ isValid(CREATED, FUNDED) → true
   │    ├─ tx.setStatus(FUNDED)                     (dirty, no SQL yet)
   │    └─ logService.logTransition(tx, CREATED, FUNDED, 7, "…")
   │          → INSERT INTO escrow_status_log (escrow_id, from_status, to_status, actor_id, reason, timestamp)
   └─ escrowRepository.save(tx)                     (already managed → no-op)
   ▼
[TX commit] flush → 
   INSERT ledger_entry (DEBIT)     ← if not already flushed
   INSERT ledger_entry (CREDIT)
   INSERT escrow_status_log
   UPDATE escrow_transaction SET status='FUNDED', version=1, … WHERE id=21 AND version=0
   COMMIT   → row locks on accounts 1 and 12 released
   ▼
[Response] EscrowInitiateResponse { escrowid:21, status:"FUNDED", amount:50000, … }
   ▼
[Browser] setResult(data) → renders "Funds are secured" + "View my escrows"
```

**Statements: 4 reads before the lock, 3 reads under lock, 4 writes.** The lock is held from query #5 until COMMIT — including `calculateBalance` (a table scan without the index). That is the single most expensive critical section in the app.

**Failure matrix**

| Cause | Where | Status now | Should be |
|---|---|---|---|
| escrow not found | `findById` orElseThrow | 500 | 404 |
| not the buyer | `@PreAuthorize` | 403 ✅ | 403 |
| status != CREATED (double fund) | service | 500 | 409 |
| buyer balance < amount | `LedgerService.transfer` | **400** "Insufficient available balance" | 409/422 + `INSUFFICIENT_FUNDS` code |
| `ESCROW_HOLDING` missing | account lookup | 500 | 500 (genuine misconfiguration) |
| concurrent fund wins the race | `@Version` at flush | 500 `OptimisticLockingFailureException` | 409 |
| DB dies mid-transaction | commit | 500, nothing persisted | 503 |

---

## Trace D — Release (buyer confirms delivery)

```
[Browser] BuyerEscrows.jsx  Confirm delivery → setConfirmation(escrow) → ConfirmDialog
          onConfirm={confirmDelivery}
   ▼
[Browser] useAsyncAction.run(`confirm-delivery-21`, …)   ← pending key per escrow row
   apiRequest("/api/escrow/21/confirm-delivery", { token, method:"POST" })
   ▼
[Security] filter → ROLE_BUYER
[Method security] @PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")
   → EscrowRepository.findById(21) → buyer match → PASS
   ▼
[Controller] EscrowController.escrowConfirm(21, req) → extractToken → escrowService.confirmEscrow(21, token)
   ▼
[Service] EscrowService.confirmEscrow      @Transactional
   ├─ tokenId = extractUserId(token)
   ├─ escrowRepository.findByIdForUpdate(21)                ← ROW LOCK ✅
   ├─ buyerId, sellerId
   ├─ accountRepository.findByAccountNumber("ACC" + sellerId)
   ├─ buyerId.equals(tokenId)? yes
   ├─ status != SHIPPED? it IS SHIPPED → continue
   ├─ accountRepository.findByAccountNumber("ESCROW_HOLDING")
   └─ ledgerService.transfer(escrow, seller, amount, 21)     → joins TX
        FOR UPDATE id=1 then id=13
        calculateBalance(1) ≥ amount ?
        INSERT DEBIT  on holding
        INSERT CREDIT on ACC13
   ├─ transitionService.transition(tx, RELEASED, tokenId, "Funds Released Successfully!")  + log
   └─ escrowRepository.save(tx)
   ▼
[TX commit] UPDATE escrow_transaction SET status='RELEASED', version=n+1 WHERE id=21 AND version=n
   ▼
[Response] 200, EMPTY BODY (method returns void)
   ▼
[Browser] data === null → setConfirmation(null); toast "Delivery confirmed";
          await refresh() → GET /api/escrow/buyer → list re-renders with RELEASED
```

**Note the double round trip**: because the backend returns `void`, the UI must refetch to learn the new state. Two HTTP requests for one action — a direct, measurable cost of not returning the DTO.

**Failure matrix**

| Cause | Where | Status | Money |
|---|---|---|---|
| not the buyer | `@PreAuthorize` | 403 | unmoved |
| escrow already RELEASED (auto-release won) | service `IllegalStateException` | 500 (should be 409) | moved **once** ✅ |
| not SHIPPED (e.g. FUNDED) | service | 500 (should be 409) | unmoved |
| holding balance < amount | `transfer` | 400 "Insufficient available balance" | unmoved (rolled back) — but this indicates a **ledger inconsistency**: a SHIPPED escrow should have its funds in holding. If it happens, the books are wrong. |
| concurrent resolve from admin | no lock on dispute path | last writer fails on `@Version` (500) | at risk (see Phase 7 R5) |
| DB crash between transfer and status update | same TX | rolled back | unmoved ✅ |

---

## Trace E — Dispute → admin resolution (the full money path with a human decision)

```
1. Buyer raises
   BuyerEscrows.jsx "Raise dispute" → form → raiseDispute(event, 21)
   POST /api/escrow/21/dispute  { reason:"DAMAGED_ITEM", description:"…" }
   ⚠️ NO @PreAuthorize on DisputeController.raiseDispute
   DisputeService.Underreview         @Transactional, ⚠️ findById (no lock)
     isTokenValid → buyerId → tx.getBuyer().getId().equals(buyerId)? yes
     req.getReason() != null? yes        (description never validated)
     tx.getStatus() != UNDER_REVIEW? it's SHIPPED → ok
     new Dispute{ transaction, status=OPENED, createdAt=now, reason, description }
     transitionService.transition(tx, UNDER_REVIEW, buyerId, "Customer review requested")  + log
     UPDATE escrow_transaction SET status='UNDER_REVIEW', version=n+1
     INSERT INTO dispute (escrow_id, reason, description, created_at, status) VALUES (21,'DAMAGED_ITEM','…',now,'OPENED')

2. Seller responds
   SellerEscrows.jsx → POST /api/escrow/{disputeId}/respond  { response:"…" }
   @PreAuthorize("@resourceOwnershipService.canAccessDispute(#disputeId, authentication)")
     → disputeRepository.findById(disputeId) → transaction.buyer or .seller == principal
   DisputeService.respondToDispute     @Transactional
     seller match? status == OPENED? response non-blank?
     setSellerResponse, setRespondedAt, setStatus(RESPONDED)
     UPDATE dispute SET seller_response=…, responded_at=…, status='RESPONDED'

3. Admin resolves
   AdminEscrows.jsx → POST /api/escrow/{disputeId}/resolve  { resolution:"REFUND" }
   @PreAuthorize("hasRole('ADMIN')") ✅
   DisputeService.resolveDispute      @Transactional
     isTokenValid; SecurityContext principal is a User; admin.getId() == token subject
     disputeRepository.findById  → dispute
     transaction = dispute.getTransaction()
     transaction.getStatus() == UNDER_REVIEW? yes
     accounts: ESCROW_HOLDING, ACC<buyer>, ACC<seller>
     resolution == REFUND →
        transitionService.transition(tx, REFUNDED, adminId, "Admin approved refund")  + log
        ledgerService.transfer(escrow, buyer, amount, tx.getId())
           FOR UPDATE id=1 then id=buyerAccount
           INSERT DEBIT on holding, INSERT CREDIT on ACC<buyer>
     escrowRepository.save(tx)
     ⚠️ dispute.status stays 'RESPONDED' — never set to RESOLVED
     ⚠️ tx.resolvedAt / tx.resolution never set
   ▼
   Response: 200 empty body → AdminEscrows refreshes
```

**The two things this trace proves about the design:**
1. **The audit log is the real history.** Because `resolvedAt`/`resolution` are never written and `dispute.status` never reaches `RESOLVED`, the *only* reliable record of how an escrow ended is `escrow_status_log` (`from_status`, `to_status`, `actor_id`, `reason`). `EscrowLedgerDetailsService` uses exactly that for the timeline, which is why the UI can still show a correct history. Say this — it shows you understand why the "dead columns" don't break the audit story.
2. **The state machine constrains the admin too.** The admin cannot release a `CREATED` escrow; they can only resolve from `UNDER_REVIEW`. That is a genuinely good property: even a privileged actor cannot bypass the business flow.

---

## The one-page summary you should be able to reproduce

```
React component (event handler)
  → apiRequest(path, {token, method, body, headers, signal})
      sets Authorization: Bearer <jwt>  and  Idempotency-Key (initiate only)
  → Vite proxy / Nginx ingress  → :8080
  → Servlet filters: CorsFilter → JwtAuthenticationFilter (verify + load user + set SecurityContext)
                     → AuthorizationFilter (authenticated?)
  → DispatcherServlet → HandlerMapping → Controller
  → @PreAuthorize (@EnableMethodSecurity): hasRole(...) and/or @resourceOwnershipService.isBuyer/isSeller
  → @Valid bean validation (only on register/login/initiate)
  → Service (@Transactional)
      → token re-parsed (!) → ownership re-checked (!)
      → EscrowRepository.findByIdForUpdate / findById
      → AccountRepository.findByAccountNumber
      → LedgerService.transfer
           → SELECT … FOR UPDATE on both accounts (ascending id)
           → calculateBalance(SUM credits − debits)
           → INSERT ledger_entry DEBIT + CREDIT
      → EscrowTransitionService.transition (whitelist switch)
           → tx.setStatus
           → INSERT escrow_status_log
      → save
  → commit / rollback
  → DTO (record or entity) → Jackson → JSON
  → readResponse → setState / setToast / refresh()
  → render
```

If you can write that from memory and then defend each arrow, you can pass the interview.

**Next:** [[Phase 12 - Failure Scenarios]]
