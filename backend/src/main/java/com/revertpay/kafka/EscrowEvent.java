// backend/src/main/java/com/revertpay/kafka/EscrowEvent.java
package com.revertpay.kafka;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record EscrowEvent(
        UUID eventId,
        int schemaVersion,
        Long escrowId,
        String eventType,
        Long buyerId,
        Long sellerId,
        BigDecimal amount,
        Instant occurredAt
) {
    public static EscrowEvent of(Long escrowId, String eventType,
                                 Long buyerId, Long sellerId, BigDecimal amount) {
        return new EscrowEvent(UUID.randomUUID(), 1, escrowId, eventType,
                buyerId, sellerId, amount, Instant.now());
    }
}