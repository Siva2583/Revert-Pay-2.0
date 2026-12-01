package com.revertpay.kafka;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record EscrowEvent(
        UUID eventId,
        int schemaVersion,
        UUID escrowId,
        String eventType,
        UUID buyerId,
        UUID sellerId,
        BigDecimal amount,
        Instant occurredAt
) {
}
