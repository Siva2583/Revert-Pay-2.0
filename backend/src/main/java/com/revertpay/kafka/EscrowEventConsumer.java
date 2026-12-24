package com.revertpay.kafka;

import com.revertpay.notification.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor
public class EscrowEventConsumer {

    private final ProcessedEventRepository processedEventRepository;
    private final AuditLogRepository auditLogRepository;
    private final NotificationService notificationService;

    @KafkaListener(topics = EscrowEventProducer.TOPIC, groupId = "revertpay-group")
    @Transactional
    public void consume(EscrowEvent event) {
        if (event.eventId() != null
                && processedEventRepository.existsById(event.eventId())) {
            log.debug("Skipping duplicate event {}", event.eventId());
            return;
        }

        AuditLog auditLog = new AuditLog();
        auditLog.setEventId(event.eventId());
        auditLog.setEventType(event.eventType());
        auditLog.setAggregateId(event.escrowId().toString());
        auditLogRepository.save(auditLog);

        notificationService.createForEvent(event);

        if (event.eventId() != null) {
            processedEventRepository.save(
                    new ProcessedEvent(event.eventId(), Instant.now()));
        }
    }
}