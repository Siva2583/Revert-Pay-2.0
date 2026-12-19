package com.revertpay.security;
import com.revertpay.ledger.LedgerService;
import com.revertpay.account.Account;
import com.revertpay.account.AccountRepository;
import com.revertpay.account.OwnerType;
import com.revertpay.escrow.EscrowRepository;
import com.revertpay.escrow.EscrowStatus;
import com.revertpay.escrow.EscrowTransaction;
import com.revertpay.user.Role;
import com.revertpay.user.User;
import com.revertpay.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves the resume claim: "integration tests confirm non-owners cannot fund or
 * confirm delivery".
 *
 * <p>Full application context plus the real Spring Security filter chain, so a real JWT
 * travels MockMvc -> JwtAuthenticationFilter -> @PreAuthorize SpEL -> controller. This is
 * the only layer that can prove the wiring, which a Mockito test of the ownership helper
 * cannot.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EscrowAuthorizationIntegrationTest {
    @Autowired private LedgerService ledgerService;
    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private EscrowRepository escrowRepository;
    @Autowired private JwtService jwtService;
    @Autowired private PlatformTransactionManager transactionManager;

    private User buyer;
    private User seller;
    private User stranger;
    private String buyerToken;
    private String sellerToken;
    private String strangerToken;
    private Long escrowId;

    @BeforeEach
    void setUp() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        tx.executeWithoutResult(status -> {
            // role must be set BEFORE saveAndFlush: users.role is NOT NULL and
            // saveAndFlush fires the INSERT immediately.
            buyer = new User("Buyer", "b-" + suffix + "@test.local", "x");
            buyer.setRole(Role.BUYER);
            buyer = userRepository.saveAndFlush(buyer);

            seller = new User("Seller", "s-" + suffix + "@test.local", "x");
            seller.setRole(Role.SELLER);
            seller = userRepository.saveAndFlush(seller);

            stranger = new User("Stranger", "t-" + suffix + "@test.local", "x");
            stranger.setRole(Role.BUYER);
            stranger = userRepository.saveAndFlush(stranger);

                   Account buyerAccount = accountRepository.saveAndFlush(
                                   new Account(OwnerType.USER, buyer.getId(), "ACC" + buyer.getId()));
          Account mintAccount = accountRepository.saveAndFlush(
                                        new Account(OwnerType.SYSTEM, 900_004L, "TEST-MINT-" + suffix));

                               long seedRef = Math.abs(System.nanoTime());
                       ledgerService.doCredit(mintAccount, new BigDecimal("500.00"), seedRef);
                       ledgerService.transfer(mintAccount, buyerAccount, new BigDecimal("500.00"), seedRef);
                    accountRepository.saveAndFlush(
                            new Account(OwnerType.USER, seller.getId(), "ACC" + seller.getId()));
            if (accountRepository.findByAccountNumber("ESCROW_HOLDING").isEmpty()) {
                accountRepository.saveAndFlush(
                        new Account(OwnerType.SYSTEM, 0L, "ESCROW_HOLDING"));
            }

            EscrowTransaction escrow = new EscrowTransaction();
            escrow.setBuyer(buyer);
            escrow.setSeller(seller);
            escrow.setItemName("Authorization test item");
            escrow.setAmount(new BigDecimal("100.00"));
            escrow.setStatus(EscrowStatus.CREATED);
            escrow.setCreatedAt(LocalDateTime.now());
            escrow.setConfirmationDeadline(LocalDateTime.now().plusMinutes(5));
            escrow.setIdempotencyKey("authz-" + suffix);
            escrow.setRequestHash("hash-" + suffix);
            escrowId = escrowRepository.saveAndFlush(escrow).getId();
        });

        // Outside the transaction: the users are committed, so the ids are real
        // and generateToken can embed them.
        buyerToken = "Bearer " + jwtService.generateToken(buyer);
        sellerToken = "Bearer " + jwtService.generateToken(seller);
        strangerToken = "Bearer " + jwtService.generateToken(stranger);
    }

    // ─────────────────────── ACCOUNT OWNERSHIP ───────────────────────

    @Test
    @DisplayName("an account owner can read their own account, ledger and balance")
    void accountOwnerCanReadOwnAccountData() throws Exception {
        String buyerAccountNumber = "ACC" + buyer.getId();

        mockMvc.perform(get("/api/accounts/{accountNumber}", buyerAccountNumber)
                        .header("Authorization", buyerToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/accounts/{accountNumber}/ledger", buyerAccountNumber)
                        .header("Authorization", buyerToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/accounts/{accountNumber}/balance", buyerAccountNumber)
                        .header("Authorization", buyerToken))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("a different user cannot read another user's account, ledger or balance -> 403")
    void strangerCannotReadAnotherUsersAccountData() throws Exception {
        String buyerAccountNumber = "ACC" + buyer.getId();

        mockMvc.perform(get("/api/accounts/{accountNumber}", buyerAccountNumber)
                        .header("Authorization", strangerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/accounts/{accountNumber}/ledger", buyerAccountNumber)
                        .header("Authorization", strangerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/accounts/{accountNumber}/balance", buyerAccountNumber)
                        .header("Authorization", strangerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a user cannot transfer from another user's account -> 403")
    void strangerCannotTransferFromAnotherUsersAccount() throws Exception {
        String transferBody = "{\"account1\":\"ACC" + buyer.getId()
                + "\",\"account2\":\"ACC" + seller.getId()
                + "\",\"amount\":\"1.00\",\"referenceId\":12345}";

        mockMvc.perform(post("/api/auth/transfer")
                        .header("Authorization", strangerToken)
                        .contentType("application/json")
                        .content(transferBody))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a regular user cannot create arbitrary accounts -> 403")
    void regularUserCannotCreateAccount() throws Exception {
        String accountBody = "{\"ownerType\":\"SYSTEM\",\"ownerId\":0,"
                + "\"accountNumber\":\"FORGED-ACCOUNT\"}";

        mockMvc.perform(post("/api/accounts/new")
                        .header("Authorization", buyerToken)
                        .contentType("application/json")
                        .content(accountBody))
                .andExpect(status().isForbidden());
    }

    // ─────────────────────────── FUND ───────────────────────────

    @Test
    @DisplayName("the owning buyer can fund their own escrow")
    void buyerCanFundOwnEscrow() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/fund", escrowId)
                        .header("Authorization", buyerToken))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("a different buyer cannot fund someone else's escrow -> 403")
    void strangerCannotFund() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/fund", escrowId)
                        .header("Authorization", strangerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("the assigned seller cannot fund the escrow -> 403")
    void sellerCannotFund() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/fund", escrowId)
                        .header("Authorization", sellerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("an unauthenticated request cannot fund -> 401")
    void anonymousCannotFund() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/fund", escrowId))
                .andExpect(status().isUnauthorized());
    }

    // ──────────────────── CONFIRM DELIVERY ─────────────────────

    @Test
    @DisplayName("a non-owner cannot confirm delivery -> 403")
    void strangerCannotConfirmDelivery() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/confirm-delivery", escrowId)
                        .header("Authorization", strangerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("the seller cannot confirm delivery on the buyer's behalf -> 403")
    void sellerCannotConfirmDelivery() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/confirm-delivery", escrowId)
                        .header("Authorization", sellerToken))
                .andExpect(status().isForbidden());
    }

    // ─────────────────────────── SHIP ──────────────────────────

    @Test
    @DisplayName("the buyer cannot ship their own escrow -> 403 (ship is seller-only)")
    void buyerCannotShip() throws Exception {
        mockMvc.perform(post("/api/escrow/{id}/ship", escrowId)
                        .header("Authorization", buyerToken))
                .andExpect(status().isForbidden());
    }

    // ─────────────── THE KNOWN BUG, PINNED ────────────────────

    @Test
    @DisplayName("DISPUTE/raise: a non-buyer is denied -> 403")
    void strangerCannotRaiseDispute() throws Exception {
        // raiseDispute has NO @PreAuthorize, so the denial is thrown by service code
        // *inside* the controller and resolved by @RestControllerAdvice. That path is
        // downstream of ExceptionTranslationFilter, so the advice's mapping is what the
        // client sees — which is why GlobalExceptionHandler has an AccessDeniedException
        // handler. Before that handler existed this returned 500.
        mockMvc.perform(post("/api/escrow/{id}/dispute", escrowId)
                        .header("Authorization", strangerToken)
                        .contentType("application/json")
                        .content("{\"reason\":\"DAMAGED_ITEM\",\"description\":\"not mine\"}"))
                .andExpect(status().isForbidden());
    }
}