package com.revertpay.security;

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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves the resume claim: "integration tests confirm non-owners cannot fund or
 * confirm delivery".
 *
 * <p><b>Why this test was necessary:</b> the pre-existing
 * {@code ResourceOwnershipServiceTest} is a Mockito unit test of the ownership
 * <i>helper</i> with hand-built {@code Authentication} objects. It never proves that
 * {@code @PreAuthorize} is actually wired, that the filter populates the principal, or
 * that the HTTP layer returns 403. This test goes through <b>MockMvc → real Spring
 * Security filter chain → @PreAuthorize SpEL → controller</b>, with real JWTs.
 *
 * <p>The assertions encode the difference between the two denial paths, which is a real
 * latent bug in the codebase:
 * <ul>
 *   <li>{@code @PreAuthorize} denial runs inside the method-security interceptor, which is
 *       downstream of {@code ExceptionTranslationFilter} ⇒ clean <b>403</b>.</li>
 *   <li>A denial thrown by service code <i>inside</i> the controller (as
 *       {@code DisputeController.raiseDispute} does, having no {@code @PreAuthorize}) is
 *       resolved by {@code @RestControllerAdvice} first ⇒ historically <b>500</b>.</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EscrowAuthorizationIntegrationTest {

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
            buyer = userRepository.saveAndFlush(new User("Buyer", "b-" + suffix + "@test.local", "x"));
            buyer.setRole(Role.BUYER);
            seller = userRepository.saveAndFlush(new User("Seller", "s-" + suffix + "@test.local", "x"));
            seller.setRole(Role.SELLER);
            stranger = userRepository.saveAndFlush(new User("Stranger", "t-" + suffix + "@test.local", "x"));
            stranger.setRole(Role.BUYER);

            accountRepository.saveAndFlush(
                    new Account(OwnerType.USER, buyer.getId(), "ACC" + buyer.getId()));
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

        buyerToken = "Bearer " + jwtService.generateToken(buyer);
        sellerToken = "Bearer " + jwtService.generateToken(seller);
        strangerToken = "Bearer " + jwtService.generateToken(stranger);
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
