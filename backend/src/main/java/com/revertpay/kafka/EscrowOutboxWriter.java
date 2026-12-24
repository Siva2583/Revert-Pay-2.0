// backend/src/main/java/com/revertpay/kafka/EscrowOutboxWriter.java
package com.revertpay.kafka;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Service
@RequiredArgsConstructor
public class EscrowOutboxWriter {

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(EscrowEvent event) {
        OutboxEvent row = new OutboxEvent();
        row.setAggregateId(event.escrowId().toString());
        row.setEventType(event.eventType());
        row.setPayload(objectMapper.writeValueAsString(event));
        outboxEventRepository.save(row);


        log.info("Outbox event recorded: {} for escrow {} (eventId={})",
                event.eventType(), event.escrowId(), event.eventId());
    }
}