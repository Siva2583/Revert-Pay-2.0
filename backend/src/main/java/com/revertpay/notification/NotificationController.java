package com.revertpay.notification;

import com.revertpay.dto.NotificationResponse;
import com.revertpay.dto.UnreadNotificationCountResponse;
import com.revertpay.security.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class NotificationController {

    private final NotificationService notificationService;
    private final JwtService jwtService;

    @GetMapping
    public List<NotificationResponse> list(HttpServletRequest request) {
        return notificationService.listForRecipient(authenticatedUserId(request));
    }

    @GetMapping("/unread-count")
    public UnreadNotificationCountResponse unreadCount(HttpServletRequest request) {
        return new UnreadNotificationCountResponse(
                notificationService.unreadCount(authenticatedUserId(request)));
    }

    @PatchMapping("/{notificationId}/read")
    public NotificationResponse markAsRead(
            @PathVariable Long notificationId,
            HttpServletRequest request) {
        return notificationService.markAsRead(
                notificationId, authenticatedUserId(request));
    }

    private Long authenticatedUserId(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Missing Authorization header");
        }

        String token = authorization.substring(7);
        if (!jwtService.isTokenValid(token)) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Invalid or expired token");
        }
        return jwtService.extractUserId(token);
    }
}