package com.revertpay.kafka;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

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

    @Test
    void consumePersistsAuditLogOnceAndSkipsDuplicateEvent() {
        UUID eventId = UUID.randomUUID();
        EscrowEvent event = new EscrowEvent(
                eventId,
                1,
                UUID.randomUUID(),
                "ESCROW_RELEASED",
                UUID.randomUUID(),
                UUID.randomUUID(),
                BigDecimal.TEN,
                Instant.now()
        );

        when(processedEventRepository.existsById(eventId)).thenReturn(false).thenReturn(true);

        consumer.consume(event);
        consumer.consume(event);

        verify(auditLogRepository).save(any(AuditLog.class));
        verify(processedEventRepository).save(any(ProcessedEvent.class));
    }

    @Test
    void consumeSkipsWhenAlreadyProcessed() {
        UUID eventId = UUID.randomUUID();
        EscrowEvent event = new EscrowEvent(
                eventId,
                1,
                UUID.randomUUID(),
                "ESCROW_FUNDED",
                UUID.randomUUID(),
                UUID.randomUUID(),
                BigDecimal.ONE,
                Instant.now()
        );

        when(processedEventRepository.existsById(eventId)).thenReturn(true);

        consumer.consume(event);

        verify(auditLogRepository, never()).save(any());
        verify(processedEventRepository, never()).save(any());
    }
}
