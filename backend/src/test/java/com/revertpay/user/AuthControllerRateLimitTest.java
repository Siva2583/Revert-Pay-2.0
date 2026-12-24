package com.revertpay.user;

import com.revertpay.common.RateLimitService;
import com.revertpay.dto.LoginRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthControllerRateLimitTest {

    private static final String CLIENT_IP = "203.0.113.42";
    private static final String RATE_LIMIT_KEY = "rate-limit:auth:login:" + CLIENT_IP;

    @Mock
    private AuthService authService;

    @Mock
    private PasswordResetService passwordResetService;

    @Mock
    private RateLimitService rateLimitService;

    @Mock
    private HttpServletRequest request;

    private AuthController controller;

    @BeforeEach
    void setUp() {
        controller = new AuthController(authService, passwordResetService, rateLimitService);
        when(request.getRemoteAddr()).thenReturn(CLIENT_IP);
    }

    @Test
    void allowedLoginChecksRedisLimitThenAuthenticates() {
        LoginRequest loginRequest = new LoginRequest();
        when(rateLimitService.isAllowed(RATE_LIMIT_KEY, 5, Duration.ofMinutes(1)))
                .thenReturn(true);
        when(authService.verify(loginRequest)).thenReturn("test-jwt");

        String token = controller.login(loginRequest, request);

        assertThat(token).isEqualTo("test-jwt");
        verify(rateLimitService).isAllowed(RATE_LIMIT_KEY, 5, Duration.ofMinutes(1));
        verify(authService).verify(loginRequest);
    }

    @Test
    void blockedLoginReturns429WithoutCallingAuthenticationService() {
        LoginRequest loginRequest = new LoginRequest();
        when(rateLimitService.isAllowed(RATE_LIMIT_KEY, 5, Duration.ofMinutes(1)))
                .thenReturn(false);

        assertThatThrownBy(() -> controller.login(loginRequest, request))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode().value()).isEqualTo(429));

        verify(rateLimitService).isAllowed(RATE_LIMIT_KEY, 5, Duration.ofMinutes(1));
        verifyNoInteractions(authService);
    }
}