# Phase 10 — React Frontend Architecture

← [[Phase 9 - Ledger and Idempotency]] | Next: [[Phase 11 - Full Stack Trace]]

---

## 10.1 Structure — and what is not there

```
frontend/
├── index.html                     <div id="root">
├── vite.config.js                 dev server + /api proxy → localhost:8080
├── package.json                   react 19, axios (unused), jwt-decode
├── scripts/render-smoke.mjs       SSR smoke test for 15 components
└── src/
    ├── main.jsx                   createRoot + StrictMode
    ├── App.jsx                    ⭐ ALL routing + auth state lives here
    ├── services/
    │   ├── api.js                 URL constants (single source of API paths)
    │   ├── request.js             apiRequest() — the only fetch wrapper
    │   └── authService.js         EMPTY
    ├── hooks/
    │   ├── useResource.js         load / refresh / loading / error / abort
    │   ├── useAsyncAction.js      one-at-a-time mutation with `pending` key
    │   └── useAuth.js             EMPTY
    ├── context/AuthContext.jsx    EMPTY
    ├── routes/AppRoutes.jsx       EMPTY
    ├── pages/{Login,Register,Dashboard}.jsx   EMPTY
    ├── utils/
    │   ├── auth.js                getRoleFromToken (jwt-decode), getRoleLabel
    │   ├── navigation.js          getNavigation(role) → nav groups + allowed pages
    │   ├── formatters.js          formatMoney / formatDate / formatStatus / readResponse / getErrorMessage
    │   └── escrow.js              getEscrowId / getParty (field-name tolerance)
    └── components/                34 .jsx files
```

### Implemented vs stub
| Claim | Reality |
|---|---|
| "React Router for routing" | **No router at all.** `package.json` has no `react-router-dom`. `App.jsx` holds `const [page, setPage] = useState("overview")` and renders with `&&` chains. `routes/AppRoutes.jsx` and `pages/*` are **empty files**. |
| "Context for auth state" | `AuthContext.jsx` is **empty**. Auth is a `useState` in `App.jsx` + `localStorage`. |
| "axios API client" | `axios` is a dependency but **never imported**. All HTTP goes through `fetch` in `services/request.js`. |
| "Protected routes" | Route protection is `getAllowedPages(role)` filtering a `page` string, not a route guard. The role comes from an **unverified** decoded JWT. |
| "Reusable hooks" | ✅ `useResource`, `useAsyncAction` are real and good. |
| Orphaned components | `Transfer.jsx`, `Dashboard.jsx`, `Navbar.jsx`, `Register.jsx`, `AccountDetails.jsx`, `AccountSnapshot.jsx`(used), `Input.jsx`(used), `Button`, `Modal`, `Toast`, `Feedback`, `LoadingSpinner`, `Icon`, `Logo`, `Header`, `Sidebar`, `EscrowCard`, `EscrowFilters`, `EscrowLifecycle`, `LedgerTable`, `TransactionDetailsModal`. `App.jsx` imports only 13 of them. |

**What this means for you in an interview:** never say "React Router" or "Context API". Say: *"App.jsx owns the current page as state and derives the allowed page list from the JWT role; I kept routing dependency-free because the app is a single authenticated workspace, and I'd move to React Router if deep-linkable URLs became a requirement — the empty `routes/` and `pages/` files are the scaffolding for that."*

---

## 10.2 `App.jsx` — the shell, the token, the "routing"

```jsx
function App() {
  const [token, setToken] = useState(() => localStorage.getItem("token"));
  const [page, setPage] = useState("overview");
  const [toast, setToast] = useState(null);
  const [navigationOpen, setNavigationOpen] = useState(false);

  const isResetPasswordPage = window.location.pathname === "/reset-password";
  const resetToken = new URLSearchParams(window.location.search).get("token");

  const role = getRoleFromToken(token);
  const allowedPages = getAllowedPages(role);
  const activePage = allowedPages.includes(page) ? page : "overview";

  const login  = (newToken) => { localStorage.setItem("token", newToken); setToken(newToken); setPage("overview"); };
  const logout = () => { localStorage.removeItem("token"); setToken(null); setPage("overview"); };

  if (isResetPasswordPage) return <ResetPassword token={resetToken} onBackToLogin={…} />;
  if (!token)              return <AuthScreen onLogin={login} />;
  return ( /* Sidebar + Header + one page component by activePage */ );
}
```

Points to know:
- **Lazy state initialiser** `useState(() => localStorage.getItem("token"))` — runs once, not on every render. Correct.
- **The reset-password route is the only real URL.** It's handled by reading `window.location.pathname` directly — a hand-rolled router for exactly one route. Everything else is state.
- **`activePage` is a derived guard**: if the role changes (or a stale `page` is in state), it falls back to `overview`. That prevents an ADMIN-only component from rendering after a role switch. It is *display* protection only.
- **`logout` is purely client-side** — no server call, no token revocation. The JWT stays valid for its full hour.
- Token in **`localStorage`**: survives reloads, readable by any XSS. The alternative (`HttpOnly` cookie) needs CSRF handling; the pragmatic middle is memory + refresh token.
- **No expiry handling.** When the token expires, every request starts returning 401 and the UI just shows error states. There's no interceptor that calls `logout()` on 401, so the user is stuck until they manually reload and clear storage. **This is the most user-visible frontend defect.**

---

## 10.3 The service layer — `api.js` + `request.js`

`services/api.js` is a flat object of URL builders — a good pattern (one place to change a path):
```js
const API = {
  login: "/api/auth/login",
  me: "/api/me",
  register: "/api/auth/register",
  resetPassword: "/api/auth/reset-password",
  forgotPassword: "/api/auth/forgot-password",
  createAccount: "/api/accounts/new",
  getAccount: (n) => `/api/accounts/${encodeURIComponent(n)}`,
  getBalance: (n) => `/api/accounts/${encodeURIComponent(n)}/balance`,
  getLedger: (n) => `/api/accounts/${encodeURIComponent(n)}/ledger`,
  transfer: "/api/auth/transfer",
  sellerEscrows: "/api/escrow/seller",
  buyerEscrows: "/api/escrow/buyer",
  adminEscrows: "/api/escrow/admin",
  adminLedger: "/api/admin/ledger/holding",
  escrowInitiate: "/api/escrow/initiate",
  escrowAction: (id, action) => `/api/escrow/${id}/${action}`,
  getDispute: (id) => `/api/escrow/${id}/dispute`,
  raiseDispute: (id) => `/api/escrow/${id}/dispute`,
  respondToDispute: (d) => `/api/escrow/${d}/respond`,
  resolveDispute: (d) => `/api/escrow/${d}/resolve`,
  getEscrowLedgerDetails: (id) => `/api/escrow/${id}/ledger-details`,
};
```
Note the **relative** paths (`/api/...`), which is what makes the Vite dev proxy and any reverse proxy work without a base URL. Correct.

`services/request.js` — the single fetch wrapper:
```js
export class ApiError extends Error {
  constructor(message, status, data) { super(message); this.name = "ApiError"; this.status = status; this.data = data; }
}

export async function apiRequest(path, { token, method = "GET", body, headers = {}, signal, fallbackMessage } = {}) {
  const requestHeaders = { ...headers };
  if (token) requestHeaders.Authorization = `Bearer ${token}`;

  let requestBody = body;
  if (body !== undefined && body !== null && typeof body !== "string") {
    requestHeaders["Content-Type"] = "application/json";
    requestBody = JSON.stringify(body);
  }
  if (typeof body === "string") requestHeaders["Content-Type"] = "application/json";

  const response = await fetch(path, { method, headers: requestHeaders, body: requestBody, signal });

  const data = await readResponse(response);
  if (!response.ok) throw new ApiError(getErrorMessage(data, fallbackMessage, response.status), response.status, data);
  return data;
}
```
Design properties worth defending:
- **One place for the `Authorization` header** → no component forgets it.
- **`AbortSignal` support** → request cancellation on unmount (`useResource` aborts).
- **Typed `ApiError` with `status` and `data`** → callers can branch on 409 vs 500.
- **String bodies supported** — because `AuthController.login` returns a **bare JWT string**, not JSON. And `getErrorMessage` handles a string body. That's the frontend adapting to a backend design choice that should be fixed (return `{ "token": "…" }`).
- **Custom headers merge** — that's how `Idempotency-Key` gets through (`headers: { "Idempotency-Key": … }`).

`utils/formatters.js` `readResponse` — content-type-aware:
```js
export async function readResponse(response) {
  if (response.status === 204) return null;
  const contentType = response.headers.get("content-type") || "";
  const text = await response.text();
  if (!text) return null;
  if (contentType.includes("application/json")) { try { return JSON.parse(text); } catch { return text; } }
  return text;
}
```
This is why `void`-returning endpoints (`ship`, `confirm-delivery`, `resolve`) yield `null` — and why `EscrowInitiate.jsx` has:
```js
if (!data) {
  setError("The action was accepted, but updated escrow details were not returned. Open My escrows to retrieve the current state.");
}
```
A UI message that exists **because** the backend returns `void`. Great example of a frontend working around an API design flaw — say it that way.

`getErrorMessage` deliberately hides server detail on 5xx:
```js
if (status >= 500) return fallback;
```
Good security instinct; combined with a backend that logs nothing on 5xx, it means 500s are undebuggable end to end.

---

## 10.4 The two hooks — the best code in the frontend

### `useResource(loader)` — read path
```js
export default function useResource(loader) {
  const [data, setData] = useState(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState("");
  const controllerRef = useRef(null);
  const requestIdRef = useRef(0);
  const mountedRef = useRef(false);

  const load = useCallback(async () => {
    const requestId = ++requestIdRef.current;
    controllerRef.current?.abort();                 // cancel the in-flight request
    const controller = new AbortController();
    controllerRef.current = controller;
    try {
      const result = await loader(controller.signal);
      if (requestId !== requestIdRef.current) return null;   // stale response guard
      setData(result); setError(""); return result;
    } catch (loadError) {
      if (loadError.name === "AbortError" || requestId !== requestIdRef.current) return null;
      setError(loadError.message || "Unable to load this information."); return null;
    } finally {
      if (requestId === requestIdRef.current) { setLoading(false); setRefreshing(false); }
    }
  }, [loader]);

  useEffect(() => {
    let active = true; mountedRef.current = true;
    queueMicrotask(() => { if (active) load(); });
    return () => { active = false; mountedRef.current = false; requestIdRef.current += 1; controllerRef.current?.abort(); };
  }, [load]);

  const refresh = useCallback(async () => { if (!mountedRef.current) return null; setRefreshing(true); return load(); }, [load]);

  return { data, loading, refreshing, error, refresh };
}
```
Four things this gets right that most tutorials don't:
1. **Abort on unmount and on re-load** — no "setState on unmounted component", no wasted bandwidth.
2. **Monotonic `requestId`** — a slow earlier response can't overwrite a newer one (the classic stale-data bug).
3. **`AbortError` is not an error** — aborted requests don't paint an error state.
4. **`queueMicrotask`** defers the first call so it doesn't run during render (a StrictMode double-invoke guard).

**Caveat:** `loader` must be `useCallback`-stable or the effect re-runs forever. Every caller does this correctly:
```js
const loader = useCallback(async (signal) => { … }, [token]);
```
If someone passed an inline arrow, the effect would loop. That's the one footgun of this design.

**StrictMode behaviour:** in dev, effects run twice (mount → cleanup → mount). Because the cleanup aborts and bumps `requestId`, the second run wins and there's no duplicate-render bug — but you *will* see two network calls in dev tools. That's expected, not a bug. Knowing this is a strong signal in interviews.

### `useAsyncAction()` — write path
```js
export default function useAsyncAction() {
  const [pending, setPending] = useState(null);
  const pendingRef = useRef(null);
  const mountedRef = useRef(true);

  const run = useCallback(async (key, operation) => {
    if (pendingRef.current !== null) return null;   // ← single-flight guard
    pendingRef.current = key;
    if (mountedRef.current) setPending(key);
    try { return await operation(); }
    finally { pendingRef.current = null; if (mountedRef.current) setPending(null); }
  }, []);

  return { pending, run };
}
```
- **`pending` is a key, not a boolean** — so the UI can show a spinner on the *specific* button: `loading={pending === "escrow-fund"}`. Better UX than a global boolean.
- **`pendingRef` is a ref, not state** — the guard is synchronous. `if (pending) return` using state would fail because `setPending` is async: two clicks in the same tick would both pass.
- **Single-flight by design** — one mutation at a time per component. This is a deliberate, cheap concurrency defence on the client that mirrors the server's state guards. **Call this out**: double-click prevention at the UI layer is a real (if non-authoritative) part of a money system.

**Gap:** if `operation()` throws, `finally` still clears `pending` (correct) but the error propagates to the caller — every call site wraps in try/catch and sets a local `error`/`setToast`. Consistent, but there's no shared error surface.

---

## 10.5 The auth flow, end to end

```
1. User lands → App.jsx: token = localStorage.getItem("token")
   ├─ no token → <AuthScreen onLogin={login} />
   └─ token → decode role → render workspace

2. AuthScreen submit (login)
   payload = { email, password }
   apiRequest("/api/auth/login", { method:"POST", body:payload })
   → POST /api/auth/login → AuthController.login → AuthService.verify
   → returns a BARE STRING (the JWT), content-type text/plain
   → readResponse returns the string
   → const newToken = typeof data === "string" ? data : data?.token || data?.accessToken;
   → onLogin(newToken)

3. login(newToken)
   localStorage.setItem("token", newToken)
   setToken(newToken)          // triggers re-render
   setPage("overview")

4. role = getRoleFromToken(token)
   jwtDecode(token) → payload { sub, email, role, iat, exp }
   String(payload.role).replace(/^ROLE_/,"").toUpperCase()

5. allowedPages = getAllowedPages(role)
   BUYER  → overview, my-account, escrow, buyer-escrows
   SELLER → overview, my-account, seller-escrows
   ADMIN  → overview, accounts, create, admin-escrows, admin-ledger

6. Every child component gets `token` as a prop and passes it to apiRequest,
   which sets `Authorization: Bearer <token>`.

7. logout → localStorage.removeItem("token"); setToken(null) → back to AuthScreen.
   No server call. The token remains valid until `exp`.
```

**Registration flow:** `AuthScreen` in `mode === "register"` posts `{name, email, password, role}` where `role` comes from a radio group (`BUYER`/`SELLER`/`ADMIN` — yes, the UI offers ADMIN). On success it switches to login mode with a notice. Note the password input has `minLength={6}` while the backend's reset flow requires 8 — **inconsistent validation**, and `RegisterRequest` has no length constraint at all, so `"a"` is a valid password.

**Frontend vs backend validation (say this precisely):**
- Frontend: `required`, `type="email"`, `minLength`, `min="0.01"`, `step="0.01"` — UX only, trivially bypassed.
- Backend: `@Valid` on register/login/initiate only (see Phase 3). So `amount` is validated, `dispute.description` is not.
- **No one validates password length on register.** That's the gap.

---

## 10.6 The page components — patterns worth naming

| Component | Pattern | API calls |
|---|---|---|
| `Overview.jsx` | role-branching loader: ADMIN loads `adminLedger` + `adminEscrows` in `Promise.all`; others load `me` then their escrow list | 2–3 |
| `EscrowInitiate.jsx` | multi-step wizard driven by **server-returned status** (`PAYMENT_INITIATED` → confirm/cancel; `CREATED` → fund; `FUNDED` → done). Idempotency key ref. Confirm dialogs before money. | initiate, confirm, cancel, fund |
| `BuyerEscrows.jsx` | list + client-side search/filter + summary metrics; action panel only when `status === "SHIPPED"`; dispute form inline | buyerEscrows, confirm-delivery, raiseDispute |
| `SellerEscrows.jsx` | loads seller escrows, then `Promise.all` of disputes for every `UNDER_REVIEW` row (**N+1 on the client**) | sellerEscrows + N × getDispute |
| `AdminEscrows.jsx` | same pattern: load `UNDER_REVIEW` queue, then a dispute per escrow | adminEscrows + N × getDispute |
| `AdminLedger.jsx` | single holdng-account read model + `LedgerTable` | adminLedger |
| `MyAccount.jsx` | profile + ledger | me |
| `LedgerTable.jsx` | click a row → fetch `/api/escrow/{reference_id}/ledger-details` → modal | getEscrowLedgerDetails |
| `TransactionDetailsModal.jsx` | renders the record tree (transaction, participants, movements, timeline, dispute) | — |
| `EscrowLifecycle.jsx` | pure stepper from `status`; **renders nothing for terminal states** (with a comment explaining that the audit timeline, not an inferred path, is the source of truth for those) — a genuinely mature decision | — |
| `AccountLookup.jsx` | account + balance + ledger for an arbitrary account number (ADMIN page) | getAccount, getBalance, getLedger |
| `CreateAccount.jsx` | POST `/api/accounts/new` with `{ownerType, ownerId, accountNumber}` | createAccount |

**Two client-side design decisions to praise:**
1. `EscrowInitiate` renders actions **based on the server's status**, never on local assumptions. So the UI can't offer an illegal transition.
2. `EscrowLifecycle` declines to guess a path for terminal states. Inferring "RELEASED came from SHIPPED" would be wrong for the auto-release and admin-release paths.

**Two client-side defects to own:**
1. **N+1 dispute fetches** in `SellerEscrows` and `AdminEscrows` — one extra HTTP round trip per row with no `Promise.allSettled` concurrency limit. A dashboard with 20 disputes issues 21 requests. Fix: include the dispute in the list DTO, or one batch endpoint.
2. **No 401 handling.** A stale token produces a wall of error states with no path back to login except a manual reload.

---

## 10.7 State synchronisation — where staleness can appear

| Source of staleness | Mechanism | Verdict |
|---|---|---|
| Slow response overwriting a fast one | `requestId` guard in `useResource` | ✅ handled |
| Double-click causing two mutations | `pendingRef` single-flight in `useAsyncAction` | ✅ handled |
| List not reflecting an action's effect | `await refresh()` after every mutation | ✅ handled (that's why actions call refresh rather than patching local state) |
| Two browser tabs | **nothing** — each tab has its own `token` state and no `storage` event listener | ❌ stale; logging out in one tab leaves the other authenticated |
| Server changed by another user (seller ships while buyer looks at the list) | **nothing** — no polling, no SSE/WebSocket | ❌ stale until manual refresh; `RefreshButton` is the only mechanism |
| Token expires mid-session | nothing; requests start failing with 401 | ❌ |

**Interview framing:** "The frontend is *read-on-demand with explicit refresh*, not real-time. That's a deliberate trade-off: no websocket infrastructure, no cache invalidation problem. The cost is that a buyer viewing a shipped escrow won't see a status change until they refresh, and a 401 is not recoverable without a reload. The next step would be a 401 interceptor that clears the session, and polling on the escrow list pages — both small and localised."

---

## 10.8 Loading and error states — deliberately thorough

There is a real design system here: `Feedback.jsx` (`Alert`, `EmptyState`, `ErrorState`, `RefreshButton`, `StatusBadge`), `LoadingSpinner.jsx` (`Skeleton`, `Spinner`, `PageSkeleton`, `EscrowListSkeleton`). Every page has three branches:

```jsx
if (loading) return <PageSkeleton />;
if (error && !data) return <ErrorState … onRetry={refresh} retrying={refreshing} />;
if (!data) return <EmptyState … />;
// then: error && data → a warning Alert that keeps the stale data visible
```
That last branch — *show the error but keep the last good data* — is a pattern most junior projects miss. `BuyerEscrows` does it explicitly:
> "Couldn't refresh escrows — {error}. The last loaded orders remain visible."

Also present: `aria-live` regions, `aria-current="step"` on the lifecycle stepper, `role="status"` on spinners, a skip-link in `App.jsx`, `autoComplete` on auth inputs, `disabled` during pending. That is real accessibility work; claim it.

**The one missing state:** a **401** response is rendered as a generic error, not as "your session expired, sign in again". `ApiError.status` is available — nothing reads it.

---

## 10.9 Frontend checklist / practice

**Know cold:**
- [ ] Why there is no router, and what `getAllowedPages` actually protects (nothing security-wise).
- [ ] `useState(() => localStorage…)` lazy init.
- [ ] `useResource`'s four guarantees (abort, requestId, AbortError, microtask).
- [ ] `useAsyncAction`'s ref-based single-flight and why state would fail.
- [ ] Why `known` empty files (`context/`, `routes/`, `pages/`) exist and what you'd build there.
- [ ] The `if (!data)` branch in `EscrowInitiate` and which backend decision caused it.
- [ ] The two N+1s: client-side dispute fetches, and the server-side entity serialization.
- [ ] Where the JWT lives and what that costs.

**Practice:**
1. Write a `useLogoutOn401` interceptor plan: where it hooks into `apiRequest`, how it notifies `App.jsx` without prop-drilling (this is where `AuthContext` would finally earn its place).
2. Convert `App.jsx`'s `page` state into a `BrowserRouter` with `ProtectedRoute` guards. List what breaks (`/reset-password` handling, the `activePage` fallback, prop-drilling `token`).
3. Find every component that receives `token` as a prop. Count them. Then explain what a `AuthContext` would remove.

**Next:** [[Phase 11 - Full Stack Trace]]
