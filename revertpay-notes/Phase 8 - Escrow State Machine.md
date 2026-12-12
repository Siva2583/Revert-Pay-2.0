# Phase 8 — The Escrow Lifecycle as a State Machine

← [[Phase 7 - Concurrency and Locking]] | Next: [[Phase 9 - Ledger and Idempotency]]

---

## 8.1 The state machine (authoritative, from `EscrowTransitionService.isValid`)

```mermaid
stateDiagram-v2
    [*] --> PAYMENT_INITIATED : POST /api/escrow/initiate

    PAYMENT_INITIATED --> CREATED  : buyer confirm (40s window)
    PAYMENT_INITIATED --> CANCELLED: buyer cancel (within 40s)
    PAYMENT_INITIATED --> EXPIRED  : scheduler checkExpiry (past 40s)

    CREATED --> FUNDED  : buyer fund (money: buyer → ESCROW_HOLDING)
    FUNDED  --> SHIPPED : seller ship (sets shippedAt, autoReleaseAt = +5min)

    SHIPPED --> RELEASED     : buyer confirm-delivery (money: ESCROW_HOLDING → seller)
    SHIPPED --> UNDER_REVIEW : buyer raise dispute (no money)
    SHIPPED --> RELEASED     : scheduler auto-release (money: ESCROW_HOLDING → seller)

    UNDER_REVIEW --> RELEASED  : admin resolve RELEASE (money: ESCROW_HOLDING → seller)
    UNDER_REVIEW --> REFUNDED  : admin resolve REFUND  (money: ESCROW_HOLDING → buyer)

    CANCELLED --> [*]
    EXPIRED   --> [*]
    RELEASED  --> [*]
    REFUNDED  --> [*]
```

### The same thing as the table you should memorise

| From | Allowed to | Trigger (class.method) | Money moves? | Endpoint |
|---|---|---|---|---|
| `PAYMENT_INITIATED` | `CREATED` | `EscrowService.confirmTransaction` | no | `POST /{id}/confirm` |
| `PAYMENT_INITIATED` | `CANCELLED` | `EscrowService.cancelTransaction` | no | `POST /{id}/cancel` |
| `PAYMENT_INITIATED` | `EXPIRED` | `EscrowService.checkExpiry` (scheduler) | no | — |
| `CREATED` | `FUNDED` | `EscrowService.fundTransaction` | **yes** buyer → holding | `POST /{id}/fund` |
| `FUNDED` | `SHIPPED` | `EscrowService.shipTransaction` | no | `POST /{id}/ship` |
| `SHIPPED` | `RELEASED` | `EscrowService.confirmEscrow` | **yes** holding → seller | `POST /{id}/confirm-delivery` |
| `SHIPPED` | `RELEASED` | `EscrowService.autoReleaseEscrow` | **yes** holding → seller | — (scheduler) |
| `SHIPPED` | `UNDER_REVIEW` | `DisputeService.Underreview` | no | `POST /{id}/dispute` |
| `UNDER_REVIEW` | `RELEASED` | `DisputeService.resolveDispute` (`RELEASE`) | **yes** holding → seller | `POST /{disputeId}/resolve` |
| `UNDER_REVIEW` | `REFUNDED` | `DisputeService.resolveDispute` (`REFUND`) | **yes** holding → buyer | `POST /{disputeId}/resolve` |
| terminal | nothing | — | — | — |

Terminal = `CANCELLED`, `EXPIRED`, `RELEASED`, `REFUNDED`. `isValid` returns `false` for every transition out of them.

### Two observations an interviewer will make

1. **`UNDER_REVIEW` is only reachable from `SHIPPED`** (per `isValid`). So a buyer cannot dispute a `FUNDED` escrow that was never shipped. In the UI, `BuyerEscrows.jsx` only renders "Raise dispute" when `status === "SHIPPED"`, so UI and backend agree. Good.
2. **`REFUNDED` is only reachable from `UNDER_REVIEW`.** There is no "seller never shipped, refund me" path, and no timeout that refunds a `FUNDED` escrow. Money in `ESCROW_HOLDING` from a `FUNDED` escrow that nobody ships is **stuck forever**. That is a genuine product/ledger gap: `FUNDED` has no expiry. Say this before you're asked.

---

## 8.2 Why a state machine at all (the concept)

**A. Basic idea.** A state machine is a closed set of states plus an exhaustive table of legal transitions. Every mutation goes through one function that validates the edge.

**B. Why it exists.** Without it, each service method does `if (status != X) throw`. Six methods × nine states = a matrix nobody owns, and every new method re-implements the rules slightly differently. One of them will forget.

**C. Analogy.** A traffic light: green → amber → red → green. There is no "red → green instantly" even if someone is in a hurry.

**D. Java foundation.** An `enum` + a `switch` expression is the smallest possible state machine. You already know `switch`; the new part is making it *exhaustive* and *authoritative*.

**E. Where it lives.** `escrow/EscrowTransitionService` — one `transition(...)` method, one `isValid(...)` table. Every state change in the app calls it. That is the entire value: **a single chokepoint**.

**F. Execution trace.** Already covered in Phase 1.1 and 7.3; the important part is that it also writes the audit log in the same call:
```java
transaction.setStatus(new_status);
logService.logTransition(transaction, cur_status, new_status, actorId, reason);
```
So a transition is **inseparable** from its audit row.

**G. Alternatives.** A `Map<Status, Set<Status>>` (data-driven, hot-reloadable, loses compile-time exhaustiveness); Spring StateMachine (adds actions, guards, persistence); a workflow engine (Temporal/Camunda); event sourcing (state = fold over events).

**H. Trade-offs.** A `switch` is the cheapest thing that can be exhaustively tested (and it *is* exhaustively tested here — `EscrowTransitionServiceTest` iterates all 81 from/to pairs). A workflow engine buys you retries, timeouts, and visibility at the cost of an entire new system.

**I. Failure scenario.** If `isValid` allowed `FUNDED → RELEASED`, the buyer could release before shipping. If it allowed `RELEASED → REFUNDED`, money could be paid twice. **The transition table is the money invariant.** Which is why the exhaustive test matters more than the coverage percentage.

**J/K. Interview.**
> **Q:** Why validate transitions in a service instead of inline in each method?
> **A.** "Because there are 9 states and 10 transition sites. Inline checks mean the rule is written ten times and will drift; a single `transition()` method with a `switch` expression that has no `default` makes the compiler force you to handle a newly added state. I test it by enumerating all 81 ordered pairs and asserting exactly the 10 legal ones pass."

> **Follow-up:** *Is the transition guarded against concurrent modification?*
> **A.** "Partly. The release and expiry paths take `SELECT … FOR UPDATE` on the escrow before calling `transition`, so the from-status is stable; the fund/ship/cancel paths don't, so they rely on `@Version` at flush. The robust fix is a conditional update `WHERE id=? AND status=?` and checking the row count."

**L. Practice.** From the table above, list every state that can be reached by more than one edge, and name the two competing actors for each. (Answer: `RELEASED` has three inbound edges; `PAYMENT_INITIATED` has none but three outbound.)

---

## 8.3 Why the `confirmationDeadline` exists (and the `autoReleaseAt` twin)

Two time-boxes are encoded as columns, not as scheduled rescans of "everything":

| Column | Set where | Duration | Enforced by |
|---|---|---|---|
| `confirmationDeadline` | `transactionRequest`: `now.plusSeconds(40)` | **40 seconds** | `confirmTransaction`, `cancelTransaction` (reject if past), `checkExpiry` (expire if past) |
| `autoReleaseAt` | `shipTransaction`: `now.plusMinutes(5)` | **5 minutes** | `autoReleaseEscrow` (release if past) |

These are demo-scale values. In a real escrow, confirmation would be minutes-to-hours and auto-release days. **Say that first** — it shows you know the difference between a working mechanism and a sensible parameter.

**Defect worth knowing:** `transactionRequest` sets `createdAt` twice:
```java
escrowTransaction.setCreatedAt(LocalDateTime.now());
...
LocalDateTime now = LocalDateTime.now();
escrowTransaction.setCreatedAt(now);
escrowTransaction.setConfirmationDeadline(now.plusSeconds(40));
```
The second wins. Harmless, but it's the kind of thing that makes an interviewer ask "did anyone review this file?" — have an answer ready ("yes, and it's on my cleanup list; the deadline logic is correct, the duplicate assignment is dead code").

**Also:** the deadline is checked with `LocalDateTime.now()` — the **application** clock. With two replicas and clock skew, one pod could expire an escrow the other considers valid for a few seconds. `Instant`/`TIMESTAMPTZ` plus DB-side `now()` would remove the ambiguity.

---

## 8.4 Ownership — who may pull which lever

Two mechanisms, deliberately overlapping (defence in depth), plus one gap.

| Endpoint | `@PreAuthorize` | Inline check in service | Effective |
|---|---|---|---|
| `POST /{id}/confirm` | `@resourceOwnershipService.isBuyer(#id, authentication)` | `buyerId.equals(tx.getBuyer().getId())` | ✅ buyer only |
| `POST /{id}/cancel` | `isBuyer` | same | ✅ |
| `POST /{id}/fund` | `isBuyer` | same | ✅ |
| `POST /{id}/ship` | `isSeller` | `t_sellerid.equals(esc_sellerid)` | ✅ seller only |
| `POST /{id}/confirm-delivery` | `isBuyer` | `buyerId.equals(tokenId)` | ✅ |
| `POST /initiate` | `hasRole('BUYER')` | checks seller is a SELLER, buyer ≠ seller, buyer role | ✅ |
| `GET /buyer` | `hasRole('BUYER')` | filters by token user id | ✅ |
| `GET /seller` | `hasRole('SELLER')` | same | ✅ |
| `GET /admin` | `hasRole('ADMIN')` | — | ✅ |
| `GET /{escrowId}/ledger-details` | **none** | admin OR buyer OR seller (in `EscrowLedgerDetailsService`) | ✅ but 403→500 (see Phase 4) |
| `POST /{id}/dispute` (raise) | **none** | buyer only | ⚠️ works, but 500 on denial |
| `POST /{disputeId}/respond` | `canAccessDispute` | seller only | ✅ |
| `POST /{disputeId}/resolve` | `hasRole('ADMIN')` | admin-only + token/principal match | ✅ |

**The `ResourceOwnershipService` cost:** every `@PreAuthorize` invocation calls `escrowRepository.findById(escrowId)`. Since the service method then loads the same escrow again, **every protected escrow endpoint does two loads of the same row**. At ~1 ms each, that's free here; it's a design note, not a bug. The fix (a request-scoped cache, or passing the loaded entity) is not worth it at this scale — say that instead of pretending it's a problem.

**The role model is single-role.** `Role { BUYER, SELLER, ADMIN }` and a user has exactly one. So a person cannot be both buyer and seller, and `@PreAuthorize("hasRole('SELLER')")` on `GET /seller` means an ADMIN cannot list seller escrows. That's a modelling constraint worth naming: real marketplaces need a user to hold both roles, which means the authorization model must move from "role" to "capability per resource".

---

## 8.5 Full lifecycle trace — one escrow, start to finish

This is the sequence you should be able to narrate from memory, with money movements.

```
── 0. Bootstrap (once, on startup)
   CommandLineRunner → AccountService.createEscrowHoldingAccount()
   INSERT accounts(accountNumber='ESCROW_HOLDING', ownerType=SYSTEM, ownerId=0)   balance ₹0

── 1. Buyer registers (BUYER)
   POST /api/auth/register → AuthService.register
   INSERT users(id=7, role=BUYER)
   AccountService.createAccount(USER, 7, "ACC7")
     INSERT accounts(id=12, 'ACC7')
     transfer(holding → ACC7, ₹5000)  ⚠️  fails on a fresh DB (holding = ₹0)

── 2. Seller registers (SELLER)
   same path → accounts(id=13, 'ACC13')   ⚠️ same failure

── 3. Buyer initiates
   POST /api/escrow/initiate   Idempotency-Key: k1
   {sellerAccountNumber:"ACC13", itemName:"Laptop", amount:50000}
   EscrowService.transactionRequest
     requestHash = SHA-256("ACC13|50000|Laptop")
     findByIdempotencyKey("k1") → empty
     seller lookup → ownerId 8 → Seller must have Role.SELLER ✔, buyer ≠ seller ✔
     INSERT escrow_transaction(id=21, status=PAYMENT_INITIATED,
            confirmation_deadline = now+40s, idempotency_key='k1', version=0)
   ← 200 {escrowid:21, status:"PAYMENT_INITIATED", sellername:"…", amount:50000}

── 4. Buyer confirms  (within 40 s)
   POST /api/escrow/21/confirm
   @PreAuthorize isBuyer(21) ✔
   confirmTransaction → findByIdForUpdate(21) → status PAYMENT_INITIATED, deadline ok
   transition(→ CREATED)  +  INSERT escrow_status_log(PAYMENT_INITIATED→CREATED, actor=7)
   UPDATE escrow_transaction SET status='CREATED', version=1 WHERE id=21 AND version=0

── (alternative) buyer does nothing → scheduler expires it
   checkExpiry → transition(→ EXPIRED, actorId=null)   no money moved

── 5. Buyer funds
   POST /api/escrow/21/fund
   @PreAuthorize isBuyer(21) ✔
   fundTransaction → findById(21)  ⚠️ no lock → status CREATED ✔
     accounts: ACC7 (id 12), ESCROW_HOLDING (id 1)
     LedgerService.transfer(ACC7 → HOLDING, 50000, ref=21)
        FOR UPDATE id=1, then id=12   (ascending order)
        calculateBalance(12) must be ≥ 50000
        INSERT ledger_entry(DEBIT,  acc=12, 50000, ref=21)
        INSERT ledger_entry(CREDIT, acc=1,  50000, ref=21)
     transition(→ FUNDED) + log
     UPDATE escrow_transaction SET status='FUNDED', version=2
   Balances: ACC7 = −45000…  (well, 5000−50000 = insufficient in the demo)

── 6. Seller ships
   POST /api/escrow/21/ship
   @PreAuthorize isSeller(21) ✔
   shipTransaction  ⚠️ NO @Transactional, NO lock
     transition(→ SHIPPED) + log    ← commits on its own
     setShippedAt(now); setAutoReleaseAt(now+5min)
     save(tx)                        ← second transaction
   UPDATE escrow_transaction SET status='SHIPPED', auto_release_at=…, version=3

── 7a. Buyer confirms delivery (happy path)
   POST /api/escrow/21/confirm-delivery
   @PreAuthorize isBuyer(21) ✔
   confirmEscrow → findByIdForUpdate(21) → SHIPPED ✔
     transfer(HOLDING → ACC13, 50000, ref=21)
        FOR UPDATE id=1 then id=13
        balance(holding) ≥ 50000 ✔
        INSERT DEBIT  on holding 50000
        INSERT CREDIT on ACC13   50000
     transition(→ RELEASED, actor=7) + log
     UPDATE escrow_transaction SET status='RELEASED', version=4
   ← 200 with EMPTY BODY (void) → the React UI refetches

── 7b. Nobody confirms → scheduler auto-releases at +5 min
   autoReleaseEscrows → findByStatusAndAutoReleaseAtLessThanEqual(SHIPPED, now)
   for each → autoReleaseEscrow(id)  (own transaction, proxy)
     findByIdForUpdate → still SHIPPED ✔ → deadline passed ✔
     transfer(HOLDING → seller) ; transition(→ RELEASED, actor=null)

── 8. Dispute path instead of 7
   POST /api/escrow/21/dispute {reason:"DAMAGED_ITEM", description:"…"}
   Underreview  ⚠️ no @PreAuthorize, no lock
     buyer check (inline) ✔
     transition(SHIPPED → UNDER_REVIEW)  ⚠️ a SHIPPED-only rule
     INSERT dispute(escrow_id=21, status=OPENED)
   Seller: POST /api/escrow/{disputeId}/respond {response:"…"} → status RESPONDED
   Admin:  POST /api/escrow/{disputeId}/resolve {resolution:"REFUND"}
     hasRole('ADMIN') ✔
     status must be UNDER_REVIEW
     transfer(HOLDING → ACC7, 50000)          ← refund
     transition(→ REFUNDED, actor=adminId)
     ⚠️ dispute.status stays "RESPONDED" — never set to RESOLVED
     ⚠️ escrow.resolvedAt / escrow.resolution never set
```

**Ledger invariant after step 7a**: every `transfer` wrote one DEBIT and one CREDIT of equal amount, so `SUM(all entries) = 0` globally. That is the assertion an auditor runs.

**Step 8 defects (all real, all defensible if you name them):**
- `dispute.status` is never moved to `RESOLVED`, and `resolvedAt` is never set → `DisputeStatus.RESOLVED` is a dead enum constant.
- `EscrowTransaction.resolvedAt`/`resolution` are never set → dead columns, and the UI's `TransactionDetailsModal` shows "—" for "Resolved".
- The resolution is not recorded on the escrow, so you can't tell from the escrow row whether it was released by buyer confirm, auto-release, or admin decision — only `escrow_status_log.actor_id` (null vs buyer vs admin) and `reason` distinguish them. Actually they do distinguish them, which is a decent save. **Say that**: the audit log is the source of truth for "how it ended".

---

## 8.6 The states that are unreachable or underused

| State | Reachable? | Notes |
|---|---|---|
| `PAYMENT_INITIATED` | ✅ entry point | |
| `CREATED` | ✅ | |
| `FUNDED` | ✅ | **no outbound edge except SHIPPED** → no refund/timeout from here → money can be stuck |
| `SHIPPED` | ✅ | two outbound edges |
| `UNDER_REVIEW` | ✅ | only from SHIPPED |
| `RELEASED` | ✅ | three inbound edges |
| `REFUNDED` | ✅ | only from UNDER_REVIEW |
| `CANCELLED` | ✅ | only from PAYMENT_INITIATED |
| `EXPIRED` | ✅ | only from PAYMENT_INITIATED |

**The gap to call out:** there is no `FUNDED → EXPIRED` (seller never ships) and no `FUNDED → REFUNDED`. A funded escrow depends entirely on the seller acting or the buyer disputing from `SHIPPED`. If the seller never ships, the buyer cannot even raise a dispute (dispute requires SHIPPED). **Money is permanently locked in `ESCROW_HOLDING`.** That is the single strongest product-level criticism of the state machine, and fixing it is a one-line change (`case FUNDED -> SHIPPED || EXPIRED`) plus a scheduler query. Offer it as your improvement, not as an existing feature.

---

## 8.7 The state machine as an interview centrepiece

Rehearse these three answers verbatim.

> **Q: Describe your escrow state machine.**
> "Nine states in `EscrowStatus`, and one class, `EscrowTransitionService`, that owns the legal edges. It's a `switch` expression over the current status with no `default`, so adding a state is a compile error until the author decides its edges — the compiler enforces the table. `transition()` validates the edge, mutates the entity, and appends an `escrow_status_log` row in the same call, so a state change without an audit record is impossible. The table is exhaustive-tested across all 81 ordered pairs."

> **Q: How do you stop a buyer from releasing funds they shouldn't?**
> "Three layers. `@PreAuthorize("@resourceOwnershipService.isBuyer(#id, authentication)")` resolves before the method body and returns 403; the service re-checks `buyerId.equals(tx.getBuyer().getId())` from the token; and the state machine only permits `SHIPPED → RELEASED`, so even a valid buyer can't release an unfunded escrow. The weakness is that the layers are independent — `raiseDispute` has no annotation and relies solely on the inline check, which means a denial there surfaces as 500 instead of 403."

> **Q: A buyer clicks confirm and the auto-release job fires at the same time. What happens?**
> "Both paths take `SELECT … FOR UPDATE` on the escrow. Whichever commits first wins; the other re-reads, sees the status is no longer `SHIPPED`, and aborts. `LedgerService.transfer` would also refuse a second debit because the holding account balance is already zero. So the money is correct — exactly one release — but the loser gets a 500 instead of a 409, and that's on my fix list. `EscrowAutoReleaseConcurrencyTest` asserts the no-double-payment property."

---

## 8.8 Practice set

1. Draw the state diagram from memory, marking the four edges that move money.
2. Given an escrow in `FUNDED`, list every action a buyer can take. (Answer: none — and explain why that's a bug.)
3. Write the `isValid` cases you'd add for `FUNDED → EXPIRED` and `FUNDED → REFUNDED`, plus the scheduler query that would drive the first.
4. An admin resolves a dispute with `REFUND` twice, 10 ms apart. Trace what stops the second, and what would have happened if a *second* escrow had money in the holding account.
5. Explain why `escrow_status_log.actor_id` being `null` is a *feature* (system actor) and not a missing value.

**Next:** [[Phase 9 - Ledger and Idempotency]]
