package com.revertpay.exception;

import com.revertpay.escrow.InvalidTransitionException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Guards the single highest-value bug fix in the codebase.
 *
 * <p><b>The bug:</b> {@code @ExceptionHandler(Exception.class)} is the least specific
 * handler, but Spring resolves the <i>most specific</i> match. Because no handler existed
 * for {@code ResponseStatusException}, {@code InvalidTransitionException},
 * {@code DataIntegrityViolationException} or {@code ObjectOptimisticLockingFailureException},
 * every one of them fell through to the catch-all and was reported to the client as
 * <b>HTTP 500</b> — regardless of what the service intended.
 *
 * <p><b>Why this test matters more than most:</b> a wrong status code is invisible to
 * the entire existing suite (there was no {@code MockMvc} usage anywhere). This class
 * pins the mapping so a future refactor cannot silently regress it.
 *
 * <p>These are pure unit tests — no Spring context, instant, run anywhere.
 */
class GlobalExceptionHandlerOrderingTest {

    private GlobalExceptionHandler handler;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
        request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/api/escrow/21/initiate");
        when(request.getMethod()).thenReturn("POST");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bodyOf(ResponseEntity<Map<String, Object>> response) {
        return response.getBody();
    }

    @Test
    @DisplayName("ResponseStatusException(CONFLICT) maps to HTTP 409, not 500")
    void responseStatusConflictIsHonoured() {
        ResponseEntity<Map<String, Object>> response = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatus.CONFLICT,
                        "Idempotency key reused with different request data"),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bodyOf(response))
                .containsEntry("status", 409)
                .containsEntry("message", "Idempotency key reused with different request data")
                .containsEntry("path", "/api/escrow/21/initiate");
    }

    @Test
    @DisplayName("ResponseStatusException(NOT_FOUND) keeps its status")
    void responseStatusNotFoundIsHonoured() {
        ResponseEntity<Map<String, Object>> response = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Escrow not found"),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(bodyOf(response)).containsEntry("message", "Escrow not found");
    }

    @Test
    @DisplayName("a null reason falls back to the status phrase instead of NPE-ing")
    void responseStatusWithNullReasonIsSafe() {
        ResponseEntity<Map<String, Object>> response = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatus.FORBIDDEN),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bodyOf(response)).containsEntry("error", "Forbidden");
    }

    @Test
    @DisplayName("an illegal escrow transition is a 409 conflict, not a server fault")
    void invalidTransitionIsConflict() {
        ResponseEntity<Map<String, Object>> response = handler.handleInvalidTransition(
                new InvalidTransitionException("Invalid transition: FUNDED -> RELEASED"),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bodyOf(response))
                .containsEntry("message", "Invalid transition: FUNDED -> RELEASED");
    }

    @Test
    @DisplayName("a lost optimistic-lock race is a 409, so the client knows to retry")
    void optimisticLockIsConflict() {
        ResponseEntity<Map<String, Object>> response = handler.handleOptimisticLock(
                new ObjectOptimisticLockingFailureException(com.revertpay.escrow.EscrowTransaction.class, 21L),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bodyOf(response)).containsEntry("status", 409);
    }

    @Test
    @DisplayName("a unique-constraint hit is a 409, not a 500")
    void dataIntegrityViolationIsConflict() {
        DataIntegrityViolationException ex =
                new DataIntegrityViolationException("duplicate key value violates unique constraint");

        ResponseEntity<Map<String, Object>> response =
                handler.handleDataIntegrityViolation(ex, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bodyOf(response)).containsEntry("status", 409);
    }

    @Test
    @DisplayName("a genuinely unexpected exception stays 500 and does not leak internals")
    void unexpectedExceptionIsStillInternalServerError() {
        ResponseEntity<Map<String, Object>> response = handler.handleUnexpectedException(
                new IllegalStateException("connection pool exhausted: password=hunter2"),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(bodyOf(response))
                .containsEntry("message", "An unexpected error occurred")
                .doesNotContainValue(org.hamcrest.Matchers.containsString("hunter2"));
    }

    @Test
    @DisplayName("a service-thrown AccessDeniedException is a 403, not a 500")
    void accessDeniedIsForbidden() {
        ResponseEntity<Map<String, Object>> response = handler.handleAccessDenied(
                new org.springframework.security.access.AccessDeniedException(
                        "Only the buyer can raise a dispute"),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bodyOf(response))
                .containsEntry("status", 403)
                .containsEntry("message", "Only the buyer can raise a dispute");
    }

    @Test
    @DisplayName("AccessDeniedException with a null message still returns a usable body")
    void accessDeniedWithNullMessageIsSafe() {
        ResponseEntity<Map<String, Object>> response = handler.handleAccessDenied(
                new org.springframework.security.access.AccessDeniedException(null),
                request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bodyOf(response)).containsEntry("message", "Access denied");
    }
}
