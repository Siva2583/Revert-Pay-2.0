package com.revertpay.escrow;

import com.revertpay.dto.EscrowInitiateRequest;
import com.revertpay.dto.EscrowInitiateResponse;
import com.revertpay.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves the resume claim: "mismatched payloads return HTTP 409".
 *
 * <p>This is a <b>slice test</b> ({@code @WebMvcTest}): it loads the web layer,
 * {@code GlobalExceptionHandler}, and {@code SecurityConfig}'s method-security
 * infrastructure, but NOT the database. That makes it fast and hermetic, and it is the
 * only class of test that can assert a specific HTTP status code.
 *
 * <p>The bug this test was written to catch: before the fix, the service threw
 * {@code ResponseStatusException(HttpStatus.CONFLICT)} and {@code GlobalExceptionHandler}'s
 * {@code @ExceptionHandler(Exception.class)} swallowed it, returning <b>500</b>.
 */
@WebMvcTest(EscrowController.class)
class EscrowInitiateIdempotencyTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private EscrowService escrowService;

    // EscrowController has no other collaborators, but the security slice needs a
    // JwtAuthenticationFilter bean and the SpEL ownership bean to resolve.
    @MockitoBean
    private com.revertpay.security.JwtAuthenticationFilter jwtAuthenticationFilter;

    @MockitoBean
    private com.revertpay.security.ResourceOwnershipService resourceOwnershipService;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.revertpay.security.RestAuthenticationEntryPoint restAuthenticationEntryPoint;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.revertpay.security.RestAccessDeniedHandler restAccessDeniedHandler;

    private static final String IDEMPOTENCY_KEY = "11111111-2222-3333-4444-555555555555";

    private static final String BODY = """
            {"sellerAccountNumber":"ACC21","itemName":"Laptop","amount":100.00}
            """;

    @BeforeEach
    void allowTheRequestThroughTheFilter() throws Exception {
        // Make the mocked JwtAuthenticationFilter behave like a pass-through.
        org.mockito.Mockito.doAnswer(invocation -> {
            jakarta.servlet.http.HttpServletResponse response = invocation.getArgument(1);
            jakarta.servlet.FilterChain chain = invocation.getArgument(2);
            chain.doFilter(invocation.getArgument(0), response);
            return null;
        }).when(jwtAuthenticationFilter).doFilter(any(), any(), any());
    }

    /**
     * THE CLAIM: same key + different request body => 409, not 500.
     */
    @Test
    @DisplayName("idempotency key reused with a different payload returns HTTP 409")
    void mismatchedPayloadReturnsConflict() throws Exception {

        when(escrowService.transactionRequest(any(EscrowInitiateRequest.class), any(), eq(IDEMPOTENCY_KEY)))
                .thenThrow(new ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "Idempotency key reused with different request data"));

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message")
                        .value("Idempotency key reused with different request data"))
                .andExpect(jsonPath("$.path").value("/api/escrow/initiate"));
    }

    /**
     * The happy path still works, and the key reaches the service unchanged.
     */
    @Test
    @DisplayName("a first-time key reaches the service and returns 200")
    void firstRequestSucceeds() throws Exception {

        EscrowInitiateResponse response = new EscrowInitiateResponse();
        response.setEscrowid(21L);
        response.setStatus(EscrowStatus.PAYMENT_INITIATED);

        when(escrowService.transactionRequest(any(EscrowInitiateRequest.class), any(), eq(IDEMPOTENCY_KEY)))
                .thenReturn(response);

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escrowid").value(21));
    }

    /**
     * A request that omits the key must be rejected as 400. The controller throws
     * IllegalArgumentException, which handleIllegalArgument maps to BAD_REQUEST.
     * (Before the fix it threw a bare RuntimeException, which the catch-all turned
     * into a 500 — a client mistake reported as a server fault.)
     */
    @Test
    @DisplayName("missing Idempotency-Key is rejected with 400 before reaching the service")
    void missingKeyIsRejected() throws Exception {

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message")
                        .value("Idempotency-Key header missing"));

        verifyNoInteractions(escrowService);
    }

    /**
     * Validation must run before the service is touched, and must yield 400.
     */
    @Test
    @DisplayName("a non-positive amount is a 400 and never reaches the service")
    void invalidAmountIsRejectedByBeanValidation() throws Exception {

        mockMvc.perform(post("/api/escrow/initiate")
                        .header("Idempotency-Key", IDEMPOTENCY_KEY)
                        .header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sellerAccountNumber":"ACC21","itemName":"Laptop","amount":-5}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("Amount must be greater than zero")));

        org.mockito.Mockito.verifyNoInteractions(escrowService);
    }
}
