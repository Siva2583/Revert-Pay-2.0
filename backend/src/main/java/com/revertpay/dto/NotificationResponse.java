package com.revertpay.dto;

import com.revertpay.escrow.EscrowStatus;

import java.time.Instant;

public record NotificationResponse(
        Long id,
        Long escrowId,
        String eventType,
        EscrowStatus fromStatus,
        EscrowStatus toStatus,
        String message,
        Instant createdAt,
        Instant readAt,
        boolean read
) {
}