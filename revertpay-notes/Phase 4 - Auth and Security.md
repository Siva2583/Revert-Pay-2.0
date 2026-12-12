# Phase 4 — Authentication and Security

← [[Phase 3 - REST and Request Lifecycle]] | Next: [[Phase 5 - JPA and Hibernate]]

> Authentication = *who are you*. Authorization = *what may you do*. RevertPay does authentication in a filter and authorization in two different layers (URL rules + method annotations + inline service checks). That three-way split is the most important thing to understand here.

---

## 4.1 Registration — the full path, and the bug in it

### A. Basic idea
Registration stores a user with a *hashed* password and creates their ledger account.

### B. Why it exists
You must never store a password. You store a one-way hash and verify later by hashing the input again.

### C. Analogy
A bank keeps your signature on file. To verify a cheque, it compares the signature — it does not keep a copy of your pen.

### D. Java foundation
`String` immutability matters here: a `String` password stays in the heap until GC. `char[]` can be zeroed. (This code uses `String` — acceptable for a portfolio, worth mentioning.)

### E. RevertPay implementation

`AuthController.register`:
```java
@PostMapping("/register")
public String register(@RequestBody @Valid RegisterRequest request) {
    authService.register(request);
    return "User registered Successfully!!";
}
```
`AuthService.register`:
```java
public void register(RegisterRequest request) {
    if (userRepository.existsByEmail(request.getEmail()))
        throw new RuntimeException("Email already registered");

    String hashedPassword = passwordEncoder.encode(request.getPassword());

    User user = new User(request.getName(), request.getEmail(), hashedPassword);
    user.setRole(request.getRole());                    // ← role comes from the CLIENT

    User savedUser = userRepository.save(user);

    if (request.getRole() == Role.BUYER || request.getRole() == Role.SELLER) {
        accountService.createAccount(OwnerType.USER, savedUser.getId(), "ACC" + savedUser.getId());
    }
}
```
`AccountService.createAccount` then does something surprising:
```java
if (ownerType == OwnerType.USER) {
    Account escrowHoldingAccount = acc_repo.findByAccountNumber("ESCROW_HOLDING").orElseThrow(...);
    ledgerService.transfer(escrowHoldingAccount, savedAccount, new BigDecimal(5000), savedAccount.getId());
}
```
**It funds every new account with ₹5000 taken from the escrow holding account.**

### F. Execution trace
```
POST /api/auth/register {"name":"A","email":"a@x.com","password":"pw","role":"BUYER"}
→ @Valid passes
→ existsByEmail → SELECT … → false
→ passwordEncoder.encode("pw")
   └ DelegatingPasswordEncoder("argon2") → "{argon2}$argon2id$v=19$m=16384,t=2,p=1$…"
→ INSERT users (id=7)
→ createAccount(USER, 7, "ACC7")
   → INSERT accounts (id=12, accountNumber='ACC7', ownerType=USER, ownerId=7)
   → findByAccountNumber("ESCROW_HOLDING") → account id=1
   → ledgerService.transfer(holding, ACC7, 5000, referenceId=12)
      → lock accounts 1 and 12 (ascending id)
      → calculateBalance(1) → COALESCE(SUM(...),0) → 0 on a fresh DB
      → 0.compareTo(5000) < 0 → throw IllegalArgumentException("Insufficient available balance")
→ exception propagates, NO @Transactional anywhere → the users row and the accounts row are ALREADY COMMITTED
→ GlobalExceptionHandler.handleIllegalArgument → 400 {"message":"Insufficient available balance"}
```

**Two defects in one trace:**
1. **Fresh-database registration always fails.** `ESCROW_HOLDING` starts at balance 0, so there is nothing to give away. The demo-funding idea only works after someone has funded an escrow.
2. **Registration is not transactional.** The user exists but has no usable account, and the client got a 400 so they'll retry and hit "Email already registered". A partially-created user.
3. **Privilege escalation**: `role: "ADMIN"` in the body creates an admin. Nothing checks it.

### G. Alternatives
Email verification before account creation; a two-phase registration (create → verify → provision account); seeding demo funds from a dedicated `SYSTEM_FAUCET` account created in a migration; letting admins create admins only.

### H. Trade-offs
Auto-provisioning an account in the same request is good UX. Doing it *with money movement* inside an untransactional flow is what breaks it. The correct shape is one `@Transactional` method covering user + account + optional funding, with the funding guarded (or moved to a separate seeded source account).

### I. Failure scenario
Already traced above: on a fresh DB, register fails 400; on a DB where escrow has money, register *steals* customer escrow funds to fund a new user. Both are serious. The second is the more dangerous one — free money at the expense of a real buyer whose escrow is holding funds.

### J/K. Interview
> **Q:** Walk me through hashing during registration.
> **A:** `PasswordEncoder.encode` with the `DelegatingPasswordEncoder` whose default is Argon2 (`Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` — m=16384 KB, t=2, p=1, 16-byte salt) produces `{argon2}$argon2id$…`. The prefix is the delegating encoder's key: at `matches()` time it routes to the right algorithm. Salt is random per password, so identical passwords produce different hashes — that defeats rainbow tables, and Argon2's memory cost defeats GPU brute force.

> **Follow-up:** *What is the single worst bug in `register`?*
> **A:** Taking `role` from the request. Everything else in the file is a correctness or UX problem; that one is a full authorization bypass — anyone can register as ADMIN and then call `POST /api/escrow/{id}/resolve` to release or refund arbitrary escrows.

> **Follow-up 2:** *How would you fix the money bug?*
> **A:** Make `register` `@Transactional`, and fund new users from a dedicated, pre-seeded `SYSTEM_ALLOCATION` account, or drop the demo funding entirely and instead make the *escrow* flow work without it. Never take from `ESCROW_HOLDING` — that account holds other people's money and its balance should only ever be moved by the escrow state machine.

### L. Practice
Sketch the table of what's committed when the exception occurs (users row? accounts row? ledger rows?) given that `register` has no `@Transactional` and `LedgerService.transfer` does. Note that Hibernate flushes on transaction commit — and `save` outside a transaction is its own mini-transaction.

---

## 4.2 Password hashing — Argon2, BCrypt, and the migration path

### A. Basic idea
A password hash is a deliberately slow one-way function with a random salt. Verification re-hashes the input with the stored salt and compares.

### B. Why it exists
Databases leak. If hashes are fast (SHA-256), an attacker tests billions of guesses per second. If they are slow *and* memory-hungry (Argon2), each guess costs real hardware.

### C. Analogy
A safe that takes 0.5 s to open. Fine for one legitimate owner; useless for someone trying a million combinations.

### E. RevertPay implementation

`config/SecurityConfig`:
```java
@Bean
public PasswordEncoder passwordEncoder() {
    String idForEncode = "argon2";
    Map<String, PasswordEncoder> encoders = new HashMap<>();
    encoders.put("argon2", Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8());
    encoders.put("bcrypt", new BCryptPasswordEncoder());
    return new DelegatingPasswordEncoder(idForEncode, encoders);
}
```
This is textbook **algorithm migration**: new passwords are Argon2; old `{bcrypt}` hashes still verify.

`AuthService.verify` implements the migration **and** handles legacy un-prefixed BCrypt:
```java
String storedHash = user.getPassword();
boolean passwordMatches;
if (storedHash.startsWith("{bcrypt}"))      passwordMatches = passwordEncoder.matches(pw, storedHash);
else if (storedHash.startsWith("{argon2}")) passwordMatches = passwordEncoder.matches(pw, storedHash);
else if (storedHash.startsWith("$2a$") || storedHash.startsWith("$2b$") || storedHash.startsWith("$2y$"))
                                            passwordMatches = legacyBcrypt.matches(pw, storedHash);
else throw new RuntimeException("Invalid email or password");

if (!passwordMatches) throw new RuntimeException("Invalid email or password");

// Transparent upgrade
if (!storedHash.startsWith("{argon2}")) {
    user.setPassword(passwordEncoder.encode(loginRequest.getPassword()));
    userRepository.save(user);
}
```
Note `private final BCryptPasswordEncoder legacyBcrypt = new BCryptPasswordEncoder();` — constructed by `new`, not injected, so Lombok's `@RequiredArgsConstructor` ignores it. Deliberate, and it works, but it means the class bypasses its own DI for one dependency.

### F. Execution trace (login with a legacy hash)
```
POST /api/auth/login {"email":"a@x.com","password":"pw"}
→ findByEmail → user with password "$2a$10$…"
→ storedHash.startsWith("$2a$") → legacyBcrypt.matches("pw", hash) → true
→ !startsWith("{argon2}") → passwordEncoder.encode("pw") → "{argon2}$argon2id$…"
→ userRepository.save(user) → UPDATE users SET password='{argon2}…'
→ jwtService.generateToken(user)
→ returns the raw JWT as a plain string, HTTP 200
```
The user never knows their hash was upgraded. This is the correct pattern for a live migration.

### G. Alternatives
Re-hash on next login (what this does); global re-hash with the plaintext (impossible); force-reset all passwords (safe but hostile); keep BCrypt (still fine).

### H. Trade-offs
Argon2 is memory-hard (16 MB per hash here) — it is *designed* to be resource-expensive, so on a small container an auth spike becomes a memory spike. BCrypt costs ~100 ms of CPU. Both are acceptable; Argon2 is the OWASP-current recommendation. The password is also a `String`, not `char[]`, so it lingers in the heap.

### I. Failure scenario
If `passwordEncoder` had only `"argon2"` in its map (no `"bcrypt"` entry), `DelegatingPasswordEncoder.matches("{bcrypt}…")` would throw `IllegalArgumentException("There is no PasswordEncoder mapped for the id \"bcrypt\"")` → any legacy user gets a **500 on login**, not an invalid-credentials error. Registering the bcrypt encoder is what prevents a lockout. This is the single most common production bug when teams adopt `DelegatingPasswordEncoder`.

### J/K. Interview
> **Q:** Why is `DelegatingPasswordEncoder` better than a raw `BCryptPasswordEncoder` bean?
> **A:** It stores the algorithm in the hash (`{argon2}`, `{bcrypt}`, `{pbkdf2}`), so you can upgrade the algorithm without a flag day — new hashes use the current default, old ones still verify, and you re-hash opportunistically on login. A raw encoder pins you to one algorithm forever, or forces a forced-reset migration.

> **Follow-up:** *Is auto-upgrading on login safe?*
> **A:** Yes, because you've just proven the user knows the plaintext. The risks are (a) the write is outside an explicit transaction here, so a failure after the save is harmless but a failure before it just means "retry next login"; and (b) you must not do it on a *failed* match. The code correctly upgrades only after `passwordMatches`.

> **Follow-up 2:** *Argon2 vs BCrypt vs SHA-256?*
> **A:** SHA-256 is fast and unsalted → rainbow tables + GPU cracking, never for passwords. BCrypt is slow and salted but uses little memory. Argon2id is slow, salted, and memory-hard, which is what defeats GPU/ASIC parallel attacks; OWASP recommends Argon2id with ~19 MiB, t=2, p=1 — close to this repo's 16 MiB/t=2/p=1.

### L. Practice
`PasswordEncoderTest` asserts two hashes of the same password differ and both verify. Explain in one sentence why that test would *fail* with a `NoOpPasswordEncoder`, and why it would also fail with a deterministic hash.

---

## 4.3 JWT — generation, structure, validation

### A. Basic idea
A JWT is three base64url segments: `header.payload.signature`. The server signs `header.payload` with a secret; anyone can *read* the payload, but only the server can *produce* a valid signature.

### B. Why it exists
HTTP is stateless. Rather than store sessions server-side, the server sends a signed token that proves identity on every request.

### C. Analogy
A stamped entry wristband. The club can verify the stamp; the wearer can read the date; nobody can forge the stamp without the die.

### E. RevertPay implementation

`security/JwtService`:
```java
@Value("${jwt.secret}") private String secret;

public SecretKey getSecretKey() {
    return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));  // requires >= 32 bytes for HS256
}

public String generateToken(User user) {
    return Jwts.builder()
            .subject(user.getId().toString())
            .claim("email", user.getEmail())
            .claim("role", user.getRole().name())
            .issuedAt(new Date())
            .expiration(new Date(System.currentTimeMillis() + 1000L * 60 * 60))  // 1 hour
            .signWith(getSecretKey())          // HS256 chosen automatically from key length
            .compact();
}

public Claims extractClaims(String token) {
    return Jwts.parser().verifyWith(getSecretKey()).build()
            .parseSignedClaims(token).getPayload();
}

public Long extractUserId(String token) { return Long.parseLong(extractClaims(token).getSubject()); }

public boolean isTokenValid(String token) {
    try {
        Date expiration = extractClaims(token).getExpiration();
        return expiration != null && expiration.after(new Date());
    } catch (RuntimeException exception) { return false; }
}
```
Resulting payload:
```json
{ "sub": "7", "email": "a@x.com", "role": "BUYER", "iat": 1733900000, "exp": 1733903600 }
```

Important properties of this implementation:
- **No `jti`, no issuer, no audience.** So a token cannot be individually revoked and cannot be scoped.
- **`sub` is the user id** — good, because the filter uses it to reload the user from the DB (so a deleted/changed user is honoured immediately, and the `role` claim is *not* trusted for authorization — see `JwtAuthenticationFilter`).
- **`isTokenValid` catches `RuntimeException`** — this also swallows `WeakKeyException` from a bad secret, so a misconfigured secret looks like "invalid token" rather than a config error.
- **Expiry is 1 hour, hard.** No refresh token. After 60 minutes the user's UI starts failing with 401s and `App.jsx` has no interceptor to log them out — they just see errors until they reload.

### F. Execution trace (validation on a request)
```
Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI3Iiwi…
→ JwtAuthenticationFilter: header present, startsWith("Bearer ")
→ authHeader.substring(7) → the token
→ jwtService.isTokenValid(token)
   → extractClaims → Jwts.parser().verifyWith(key).parseSignedClaims(token)
     ├ signature check (HMAC-SHA256)   → bad signature ⇒ SignatureException (caught ⇒ false)
     ├ exp check by the library        → expired ⇒ ExpiredJwtException (caught ⇒ false)
     └ returns false ⇒ logger.warn("JWT validation failed …") and NO authentication is set
→ filterChain.doFilter continues UNAUTHENTICATED
→ SecurityFilterChain: anyRequest().authenticated() ⇒ AuthorizationFilter denies
⇒ ExceptionTranslationFilter ⇒ RestAuthenticationEntryPoint ⇒ 401 JSON
```
Note the critical subtlety: **the filter never short-circuits**. An invalid token does not produce an error inside the filter; it produces an anonymous request, and *authorization* rejects it. That is why `/api/auth/login` works with a garbage `Authorization` header.

### G. Alternatives
Opaque session tokens + Redis (revocable, stateful); PASETO; JWE (encrypted claims); OAuth2/OIDC with an external IdP; short-lived access + refresh token pair.

### H. Trade-offs
Stateless JWT scales without shared state but **cannot be revoked** — logout is client-side only, and this app has no blacklist. 1-hour expiry bounds the damage. Storing it in `localStorage` (what `App.jsx` does) makes it readable by any injected script (XSS); `HttpOnly` cookies are safer but reintroduce CSRF, which is why the usual recommendation for an SPA is a short-lived access token in memory + a refresh token in an `HttpOnly` cookie.

### I. Failure scenario
A user's laptop is stolen. There is no way to invalidate the session for up to an hour: `POST /api/auth/logout` does not exist; `App.jsx.logout()` just deletes `localStorage`. A `password-reset` also does not invalidate existing JWTs, because nothing tracks a token version. In a money app, "the token works until it expires" is a genuine security gap.

### J/K. Interview
> **Q:** Can a client tamper with the `role` claim? What happens if they do?
> **A:** They can change the payload (it is only base64, not encrypted) — but the signature check fails, so `extractClaims` throws and `isTokenValid` returns false → 401. Even if they had the signing key, `JwtAuthenticationFilter` **reloads the user from the database** and builds the authority from `actualUser.getRole()`, not from the claim. So the `role` claim is effectively informational; the DB is the source of truth. That's a good design decision worth calling out.

> **Follow-up:** *Why reload the user on every request instead of trusting the claim?*
> **A:** To honour role changes and deletions immediately, and to attach a real `User` principal that `@PreAuthorize` and `ResourceOwnershipService` can use. The cost is one SELECT per request — which is a legitimate place for a short-TTL cache (and would be a real use for the Redis that is currently idle).

> **Follow-up 2:** *How would you add revocation?*
> **A:** Either (a) a `tokenVersion` column on `users`, embedded as a claim; validate `claim == user.tokenVersion`, and bump it on logout/password-change — stateless and cheap; or (b) a Redis denylist of `jti` values with TTL = remaining expiry. (a) requires one extra DB read you're already doing; (b) needs the `jti` claim, which this code doesn't set.

### L. Practice
Take `eyJzdWIiOiI3In0` style payloads and write down what `sub`, `role`, `exp` decode to. Then explain why `isTokenValid` returning `false` is not the same as an error response.

---

## 4.4 The security filter chain, `SecurityContext`, and authorization layering

### A. Basic idea
Spring Security is a chain of servlet filters. One of them (the authorization filter) decides whether to let the request through; another populates a thread-local "who is calling".

### B. Why it exists
Cross-cutting: you don't want auth code in 12 controllers.

### C. Analogy
Airport security lanes in series: ID check (authentication) → boarding-pass scan (authorization) → gate.

### E. RevertPay implementation

`config/SecurityConfig`:
```java
@Configuration
@EnableMethodSecurity
public class SecurityConfig {
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> {})
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e
                    .authenticationEntryPoint(authenticationEntryPoint)   // 401 JSON
                    .accessDeniedHandler(accessDeniedHandler))            // 403 JSON
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/api/auth/register", "/api/auth/login",
                                     "/api/auth/forgot-password", "/api/auth/reset-password").permitAll()
                    .anyRequest().authenticated())
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
```
Facts you must be able to defend:
- **`csrf` disabled** — correct for a stateless bearer-token API (no cookies ⇒ no CSRF surface). It would be wrong if the token moved to a cookie.
- **`STATELESS`** — no `HttpSession`, so no server memory per user. Also means `SecurityContext` is per-request only.
- **`permitAll` list**: register, login, forgot-password, reset-password. Notice `/actuator/health` is **not** permitted — so Kubernetes' `readinessProbe`/`livenessProbe` on `/actuator/health` get **401** and the pods will be marked unready and killed. This is a real deployment blocker (see Phase 13).
- `.cors(cors -> {})` picks up the `corsConfigurationSource` bean from the same class.
- **`anyRequest().authenticated()`** means the debug controllers (`/api/bruno`, `/api/testy`, `/api/test`) are live for any logged-in user.

`security/JwtAuthenticationFilter` — `OncePerRequestFilter`, so it runs once even on forwards:
```java
if (authHeader != null && authHeader.startsWith("Bearer ")) {
    String token = authHeader.substring(7);
    try {
        if (jwtService.isTokenValid(token)) {
            Long userId = jwtService.extractUserId(token);
            userRepository.findById(userId).ifPresent(actualUser -> {
                if (SecurityContextHolder.getContext().getAuthentication() == null) {
                    var authority = new SimpleGrantedAuthority("ROLE_" + actualUser.getRole().name());
                    var auth = new UsernamePasswordAuthenticationToken(actualUser, null, List.of(authority));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            });
        } else { log.warn(...); }
    } catch (RuntimeException ex) { SecurityContextHolder.clearContext(); log.error(...); }
}
filterChain.doFilter(request, response);
```
- Principal = the **`User` entity**. This is why `ResourceOwnershipService.getAuthenticatedUser` can do `instanceof User user`.
- Authorities = exactly one, `ROLE_BUYER` / `ROLE_SELLER` / `ROLE_ADMIN`.
- **One DB query per authenticated request** (`findById`).
- The `getAuthentication() == null` guard prevents overwriting an existing authentication (relevant for async/forward dispatch).

### Authorization, three layers (know all three)

**Layer 1 — URL rules** (`authorizeHttpRequests`): coarse, only "authenticated or not".
**Layer 2 — method security** (`@PreAuthorize`, requires `@EnableMethodSecurity`):
- Role checks: `@PreAuthorize("hasRole('BUYER')")` on `/initiate`, `/buyer`; `hasRole('SELLER')` on `/seller`; `hasRole('ADMIN')` on `/admin`, `AdminLedgerController` (class-level), `DisputeController.resolveDispute`.
- **Ownership checks via SpEL bean reference**: `@PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")` on `confirm-delivery`, `fund`, `cancel`, `confirm`; `isSeller` on `ship`; `canAccessDispute` on dispute respond; a three-way `or` on dispute read.

**Layer 3 — inline service checks** (defence in depth, and duplicated):
```java
// EscrowService.fundTransaction
Long buyerId = jwtService.extractUserId(token);
if (!buyerId.equals(transaction.getBuyer().getId())) throw new RuntimeException("Unauthorized: Not the transaction buyer");
```
So the *same* ownership rule runs twice: once in `@PreAuthorize` (before the method) and once inside the service (after re-parsing the token). That's redundant but safe — except the redundancy is where the bugs live: `DisputeController.raiseDispute` has **no** `@PreAuthorize` at all and relies solely on the inline check.

### F. Execution trace (403 vs 401)
| Case | Where it fails | Result |
|---|---|---|
| No `Authorization` header | `AuthorizationFilter` | `anonymousAuthenticationToken` fails `authenticated()` → `AuthenticationException` → `RestAuthenticationEntryPoint` → **401** |
| Bad/expired token | `JwtAuthenticationFilter` sets nothing | same as above → **401** |
| Valid token, wrong role (`@PreAuthorize("hasRole('ADMIN')")`) | `MethodSecurityInterceptor` | `AccessDeniedException` → `RestAccessDeniedHandler` → **403** |
| Valid token, not the owner | `resourceOwnershipService.isBuyer` returns false → `AccessDeniedException` | **403** |
| Valid token, ownership check **absent** (`raiseDispute`) | service-level `throw new AccessDeniedException` | ❗ **500**, because `GlobalExceptionHandler` has no `AccessDeniedException` handler and the exception is thrown *inside* the controller, after `ExceptionTranslationFilter` (outside the proxy chain it watches) |

That last row is a real, subtle bug and an excellent interview talking point: `ExceptionTranslationFilter` only converts `AccessDeniedException` thrown *within the filter chain's downstream*, and *method-security* denials do get converted — but an `AccessDeniedException` thrown by your own service code inside a controller method is caught by the `DispatcherServlet`'s exception resolvers first, which route it to `@RestControllerAdvice` → catch-all → 500.

### G. Alternatives
`@Secured`/`@RolesAllowed` (simpler, no SpEL); a custom `PermissionEvaluator`; OAuth2 resource server with `JwtAuthenticationConverter`; ownership enforced in the repository query (`findByIdAndBuyerId`) so a missing check returns empty instead of leaking.

### H. Trade-offs
SpEL ownership checks are elegant and declarative but run a **second query** for the escrow (the service loads it again) and fail with a generic 403 that can't distinguish "not yours" from "doesn't exist" (actually good for enumeration defence). Enforcing ownership in the *query* (`findByIdAndBuyerId(id, userId)`) is cheaper and impossible to forget, but scatters authorization across repositories.

### I. Failure scenario
Add a new endpoint `POST /api/escrow/{id}/refund` and copy `fundTransaction`'s body but forget `@PreAuthorize`. The inline `buyerId.equals(...)` check is the only thing standing between a stranger and another user's escrow. If you also forget that (easy — `raiseDispute` did), the endpoint is open to any logged-in user. **Nothing in the build fails.** That is why "authorization is enforced at exactly one layer" is a better rule than "defence in depth by copy-paste".

### J/K. Interview
> **Q:** Where would you enforce escrow ownership, and why?
> **A:** Ideally in one place that cannot be forgotten — a repository method scoped by owner (`findByIdAndBuyerId`) used by every mutating service method, so a missing `@PreAuthorize` cannot open a hole. The current design enforces it twice (SpEL + inline) but with gaps (`raiseDispute` has neither in the annotation layer), and the two implementations can drift. If I kept the current shape, I'd add a compile-time-ish safety net: a test that enumerates every `@PostMapping` under `/api/escrow` and asserts each one either has `@PreAuthorize` or is explicitly listed as public.

> **Follow-up:** *Why is 403 vs 404 a security decision?*
> **A:** Returning 404 for "not found" and 403 for "exists but not yours" lets an attacker enumerate ids. Returning 403 for both leaks existence; returning 404 for both leaks nothing. This repo returns 403 for non-ownership and 500 for genuine absence — the worst of both, because the two are distinguishable.

> **Follow-up 2:** *Why does the filter do a DB lookup per request?*
> **A:** To detect deleted users and role changes without a revocation list. The cost is one indexed primary-key lookup per request; it would be a natural place for a 30-second Redis cache — the first genuinely useful thing to do with the Redis instance this project already ships.

### L. Practice
Enumerate every endpoint under `/api/escrow` and write a table: `@PreAuthorize` expression | inline ownership check (file:method) | what an unrelated authenticated user would get. You will find `raiseDispute` is `none | inline (500 not 403)`.

---

## 4.5 Password reset — a security feature done mostly right

### A. Basic idea
A time-limited, single-use, unguessable token is emailed; presenting it allows one password change.

### E. RevertPay implementation

`user/PasswordResetService`:
```java
private String generateRawToken() {                     // 32 bytes of SecureRandom
    byte[] randomBytes = new byte[32];
    secureRandom.nextBytes(randomBytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
}
private String hashToken(String rawToken) { /* SHA-256 → hex */ }

@Transactional
public void requestPasswordReset(String email) {
    userRepository.findByEmail(email).ifPresent(user -> {
        tokenRepository.invalidateUnusedTokensForUser(user.getId());   // @Modifying UPDATE used=true
        String rawToken = createResetToken(user);                      // stores hash + 15-min expiry
        sendResetEmail(user.getEmail(), rawToken);                     // plain link with raw token
    });
}

@Transactional
public void resetPassword(String rawToken, String newPassword) {
    if (rawToken == null || rawToken.isBlank()) throw new IllegalArgumentException("Reset token is required.");
    if (newPassword == null || newPassword.length() < 8) throw new IllegalArgumentException("Password must contain at least 8 characters.");
    PasswordResetToken resetToken = tokenRepository.findByTokenHash(hashToken(rawToken))
            .orElseThrow(() -> new IllegalArgumentException("Invalid or expired reset link."));
    if (resetToken.isUsed() || !resetToken.getExpiresAt().isAfter(Instant.now()))
        throw new IllegalArgumentException("Invalid or expired reset link.");
    User user = resetToken.getUser();
    user.setPassword(passwordEncoder.encode(newPassword));
    userRepository.save(user);
    resetToken.setUsed(true);
    tokenRepository.save(resetToken);
    tokenRepository.invalidateUnusedTokensForUser(user.getId());
}
```

**What is genuinely good:**
- Raw token never stored; only SHA-256 in the DB.
- 15-minute expiry, single use, and *all prior unused tokens* invalidated on each new request — kills link-sharing and replay.
- Enumeration resistance: `AuthController.forgotPassword` returns the same message whether or not the email exists (`ifPresent`), and `requestPasswordReset` is `@Transactional` so the token write and the email are atomic-ish.
- Reset does **not** auto-login, so a stolen link needs the new password to be usable... actually it *does* let the attacker set the password. That's inherent to the design.

**Gaps:**
1. **`resetPassword` does not invalidate existing JWTs.** A user who resets a password because their account was compromised keeps the attacker's session alive for up to an hour. Needs a `tokenVersion` bump.
2. **No rate limiting.** `RateLimitService` exists and is not called; `POST /api/auth/forgot-password` can be used to spam a victim's inbox and to burn SMTP quota.
3. **No attempt counter on reset tokens** — with a 256-bit token that's fine.
4. **The email link is hardcoded** to `http://localhost:5173/reset-password?token=…` (the unused `app.frontend-url` property again). In production every reset link points at localhost. **This is a shipping blocker.**
5. **`sendResetEmail` is inside the transaction.** If SMTP is slow, the DB transaction (and its row locks on `password_reset_tokens`) is held open for the duration. Correct pattern: commit first, send after commit (`@TransactionalEventListener(phase = AFTER_COMMIT)` or an outbox).
6. **`invalidateUnusedTokensForUser` is `@Modifying` but has no `clearAutomatically`/`flushAutomatically`**, so the persistence context may hold a stale `used=false` entity for a token just invalidated in the same transaction.
7. `PasswordResetToken.user` is `LAZY` and accessed inside `@Transactional` — correct. Outside it would throw `LazyInitializationException`.

### I. Failure scenario
Attacker who compromised a session resets nothing but simply keeps using the JWT. Victim resets their password, feels safe, and the attacker continues for up to 60 minutes. No alert, no revocation. This is the concrete cost of stateless-JWT-without-versioning.

### J/K. Interview
> **Q:** Why store a hash of the reset token instead of the token?
> **A:** So a database read (leak, backup exposure, SQL injection) does not hand the attacker working reset links. Because the token is high-entropy (`SecureRandom`, 256 bits), a fast hash is safe — there is nothing to brute force — and it keeps an index-friendly unique lookup. Passwords need a slow hash *because* they are low-entropy; reset tokens do not.

> **Follow-up:** *What's wrong with sending the email inside the transaction?*
> **A:** It extends the transaction lifetime to include an external I/O call (SMTP), holding locks and a connection. If SMTP hangs, the transaction hangs and eventually times out; if the mail sends and the transaction then rolls back, you've emailed a link that does not exist. Send after commit.

### L. Practice
Design the `tokenVersion` column: where it goes, when it is bumped, how the filter validates it, and what happens to in-flight requests when it changes.

---

## 4.6 Common vulnerabilities mapped to this codebase

| Vulnerability | Present? | Where |
|---|---|---|
| Privilege escalation via mass assignment | **Yes** | `RegisterRequest.role`; `AccountController.saveAccount(@RequestBody Account)` |
| Broken object-level authorization (BOLA) | **Partly** | `raiseDispute` has no `@PreAuthorize`; `AccountController` endpoints have no ownership check at all (`GET /api/accounts/ACC3` is readable by any logged-in user) |
| Unauthenticated money movement | **Yes (authenticated-only)** | `POST /api/auth/transfer` — no role or ownership check |
| Secrets in code | No | env vars; `.env` git-ignored |
| SQL injection | No | all JPQL/derived queries are parameterised; the one `nativeQuery` (`findPendingForUpdateSkipLocked`) has no parameters |
| XSS → token theft | **Yes (design)** | JWT in `localStorage` |
| CSRF | No | stateless, no cookies |
| Information disclosure in errors | No (too far the other way) | catch-all hides everything, logs nothing |
| Missing rate limiting | **Yes** | login/forgot-password unlimited; `RateLimitService` unused |
| Weak secret handling | Partly | `JWT_SECRET` unvalidated at startup (`WeakKeyException` at first login) |
| Enumeration | Partly | login is safe (`"Invalid email or password"` both ways); register leaks via "Email already registered" |
| No audit on security events | **Yes** | `audit_log` table exists but nothing writes to it |
| Debug endpoints in prod | **Yes** | `/api/bruno`, `/api/testy`, `/api/test` |
| Password policy | Weak | only `@NotBlank` on register; 8 chars only in reset |

---

## Phase 4 completion checklist

- [ ] I can explain `{argon2}` prefix routing in `DelegatingPasswordEncoder`.
- [ ] I can explain why registering the `bcrypt` encoder prevents a login lockout.
- [ ] I can trace a token from `localStorage` to `SecurityContextHolder` and name the principal type.
- [ ] I can list the three authorization layers with the specific classes.
- [ ] I know why an invalid token yields 401 and not an error from the filter.
- [ ] I can explain the `raiseDispute` 500-instead-of-403 bug.
- [ ] I can explain why `csrf().disable()` is safe here and when it would not be.
- [ ] I can name 5 real vulnerabilities with file paths.

**Next:** [[Phase 5 - JPA and Hibernate]]
