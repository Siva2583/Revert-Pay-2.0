package com.revertpay.kafka;

import com.revertpay.escrow.EscrowStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record EscrowEvent(
        UUID eventId,
        int schemaVersion,
        Long escrowId,
        String eventType,
        Long actorId,
        Long buyerId,
        Long sellerId,
        BigDecimal amount,
        EscrowStatus fromStatus,
        EscrowStatus toStatus,
        Instant occurredAt
) {
    public static EscrowEvent of(Long escrowId,
                                 String eventType,
                                 Long buyerId,
                                 Long sellerId,
                                 BigDecimal amount) {
        return new EscrowEvent(
                UUID.randomUUID(),
                2,
                escrowId,
                eventType,
                buyerId,
                buyerId,
                sellerId,
                amount,
                null,
                EscrowStatus.PAYMENT_INITIATED,
                Instant.now()
        );
    }

    public static EscrowEvent transition(Long escrowId,
                                         Long actorId,
                                         Long buyerId,
                                         Long sellerId,
                                         BigDecimal amount,
                                         EscrowStatus fromStatus,
                                         EscrowStatus toStatus) {
        return new EscrowEvent(
                UUID.randomUUID(),
                2,
                escrowId,
                "ESCROW_" + toStatus.name(),
                actorId,
                buyerId,
                sellerId,
                amount,
                fromStatus,
                toStatus,
                Instant.now()
        );
    }
}