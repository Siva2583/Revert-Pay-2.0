package com.revertpay.user;

import com.revertpay.common.RateLimitService;
import com.revertpay.dto.LoginRequest;
import com.revertpay.dto.RegisterRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final int LOGIN_MAX_REQUESTS = 5;
    private static final Duration LOGIN_WINDOW = Duration.ofMinutes(1);
    private static final String LOGIN_RATE_LIMIT_KEY_PREFIX =
            "rate-limit:auth:login:";

    private final PasswordResetService passwordResetService;
    private final AuthService authService;
    private final RateLimitService rateLimitService;

    public AuthController(
            AuthService authService,
            PasswordResetService passwordResetService,
            RateLimitService rateLimitService
    ) {
        this.authService = authService;
        this.passwordResetService = passwordResetService;
        this.rateLimitService = rateLimitService;
    }

    @PostMapping("/register")
    public String register(@RequestBody @Valid RegisterRequest request) {
        authService.register(request);
        return "User registered Successfully!!";
    }

    @PostMapping("/login")
    public String login(
            @RequestBody @Valid LoginRequest loginRequest,
            HttpServletRequest request
    ) {
        String clientIp = request.getHeader("X-Real-IP");

        if (clientIp == null || clientIp.isBlank()) {
            clientIp = request.getRemoteAddr();
        } else {
            clientIp = clientIp.split(",", 2)[0].trim();

            if (clientIp.isBlank()) {
                clientIp = request.getRemoteAddr();
            }
        }

        String rateLimitKey = LOGIN_RATE_LIMIT_KEY_PREFIX + clientIp;

        if (!rateLimitService.isAllowed(
                rateLimitKey,
                LOGIN_MAX_REQUESTS,
                LOGIN_WINDOW
        )) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Too many login attempts. Please try again in one minute."
            );
        }

        return authService.verify(loginRequest);
    }

    @PostMapping("/forgot-password")
    public String forgotPassword(@RequestBody Map<String, String> request) {
        String email = request.get("email");
        passwordResetService.requestPasswordReset(email);
        return "If an account exists with that email, password reset instructions will be sent.";
    }

    @PostMapping("/reset-password")
    public org.springframework.http.ResponseEntity<?> resetPassword(
            @RequestBody Map<String, String> request
    ) {
        try {
            passwordResetService.resetPassword(
                    request.get("token"),
                    request.get("newPassword")
            );

            return org.springframework.http.ResponseEntity.ok(
                    Map.of(
                            "message",
                            "Password reset successfully. You can now sign in."
                    )
            );
        } catch (IllegalArgumentException e) {
            return org.springframework.http.ResponseEntity.badRequest().body(
                    Map.of("message", e.getMessage())
            );
        }
    }
}