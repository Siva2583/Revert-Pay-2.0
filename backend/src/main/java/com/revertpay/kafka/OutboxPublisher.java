// backend/src/main/java/com/revertpay/kafka/OutboxPublisher.java
package com.revertpay.kafka;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxPublisher {

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;

    /**
     * NOT @Transactional on purpose. Holding FOR UPDATE SKIP LOCKED rows open across a
     * blocking network round-trip to Kafka pins a DB connection and blocks other
     * publishers. Claim the rows, commit, then send.
     */
    @Scheduled(fixedDelay = 2000)
    public void publishPendingEvents() {
        List<OutboxEvent> pending = outboxEventRepository.findPendingForUpdateSkipLocked();
        if (pending.isEmpty()) {
            return;
        }
        log.info("Publishing {} pending outbox event(s)", pending.size());

        for (OutboxEvent row : pending) {
            try {
                EscrowEvent event = objectMapper.readValue(row.getPayload(), EscrowEvent.class);
                kafkaTemplate.send(EscrowEventProducer.TOPIC, row.getAggregateId(), event).get();

                row.setStatus("PUBLISHED");
                row.setPublishedAt(Instant.now());
                outboxEventRepository.save(row);

                log.info("Published outbox event {} ({}) for aggregate {}",
                        row.getId(), row.getEventType(), row.getAggregateId());
            } catch (Exception e) {
                log.error("Failed to publish outbox event {}: {}", row.getId(), e.getMessage());
            }
        }
    }
}