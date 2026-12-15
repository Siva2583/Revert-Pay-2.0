// backend/src/test/java/com/revertpay/kafka/EscrowEventConsumerTest.java
package com.revertpay.kafka;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EscrowEventConsumerTest {

    @Mock
    private ProcessedEventRepository processedEventRepository;

    @Mock
    private AuditLogRepository auditLogRepository;

    private EscrowEventConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new EscrowEventConsumer(processedEventRepository, auditLogRepository);
    }

    private static EscrowEvent event(UUID eventId, String type, BigDecimal amount) {
        long n = ThreadLocalRandom.current().nextLong(1, 1_000_000);
        return new EscrowEvent(eventId, 1, n, type, n + 1, n + 2, amount, Instant.now());
    }

    @Test
    void consumePersistsAuditLogOnceAndSkipsDuplicateEvent() {
        UUID eventId = UUID.randomUUID();
        EscrowEvent event = event(eventId, "ESCROW_RELEASED", BigDecimal.TEN);

        when(processedEventRepository.existsById(eventId)).thenReturn(false).thenReturn(true);

        consumer.consume(event);
        consumer.consume(event);

        verify(auditLogRepository).save(any(AuditLog.class));
        verify(processedEventRepository).save(any(ProcessedEvent.class));
    }

    @Test
    void consumeSkipsWhenAlreadyProcessed() {
        UUID eventId = UUID.randomUUID();
        EscrowEvent event = event(eventId, "ESCROW_FUNDED", BigDecimal.ONE);

        when(processedEventRepository.existsById(eventId)).thenReturn(true);

        consumer.consume(event);

        verify(auditLogRepository, never()).save(any());
        verify(processedEventRepository, never()).save(any());
    }
}