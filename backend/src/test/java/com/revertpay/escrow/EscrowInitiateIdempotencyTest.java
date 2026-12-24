package com.revertpay.escrow;

import com.revertpay.dto.EscrowInitiateRequest;
import com.revertpay.dto.EscrowInitiateResponse;
import com.revertpay.security.JwtService;
import com.revertpay.user.Role;
import com.revertpay.user.User;
import com.revertpay.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EscrowInitiateIdempotencyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private EscrowService escrowService;

    private static final String IDEMPOTENCY_KEY = "11111111-2222-3333-4444-555555555555";

    private static final String BODY = """
            {"sellerAccountNumber":"ACC21","itemName":"Laptop","amount":100.00}
            """;

    private String bearerToken;

    @BeforeEach
    void createBuyerAndToken() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User buyer = new User("Slice Buyer", "slice-" + suffix + "@test.local", "x");
        buyer.setRole(Role.BUYER);
        buyer = userRepository.saveAndFlush(buyer);

        bearerToken = "Bearer " + jwtService.generateToken(buyer);
    }

    // ───────────────────────── idempotency contract ─────────────────────────

    @Test
    @DisplayName("idempotency key reused with a different payload returns HTTP 409")
    void mismatchedPayloadReturnsConflict() throws Exception {

        when(escrowService.transactionRequest(
                any(EscrowInitiateRequest.class), any(), eq(IDEMPOTENCY_KEY)))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Idempotency key reused with different request data"));

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Authorization", bearerToken)
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message")
                        .value("Idempotency key reused with different request data"))
                .andExpect(jsonPath("$.path").value("/api/escrow/initiate"));
    }

    @Test
    @DisplayName("a first-time key reaches the service and returns 200")
    void firstRequestSucceeds() throws Exception {

        EscrowInitiateResponse response = new EscrowInitiateResponse();
        response.setEscrowid(21L);
        response.setStatus(EscrowStatus.PAYMENT_INITIATED);

        when(escrowService.transactionRequest(
                any(EscrowInitiateRequest.class), any(), eq(IDEMPOTENCY_KEY)))
                .thenReturn(response);

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Authorization", bearerToken)
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escrowid").value(21));
    }

    @Test
    @DisplayName("missing Idempotency-Key is rejected with 400 before reaching the service")
    void missingKeyIsRejected() throws Exception {

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Authorization", bearerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("Idempotency-Key header missing"));

        verifyNoInteractions(escrowService);
    }

    @Test
    @DisplayName("a non-positive amount is a 400 and never reaches the service")
    void invalidAmountIsRejectedByBeanValidation() throws Exception {

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Authorization", bearerToken)
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sellerAccountNumber":"ACC21","itemName":"Laptop","amount":-5}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("Amount must be greater than zero")));

        verifyNoInteractions(escrowService);
    }

    @Test
    @DisplayName("an unauthenticated caller is rejected with 401")
    void anonymousIsRejected() throws Exception {

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(escrowService);
    }
}