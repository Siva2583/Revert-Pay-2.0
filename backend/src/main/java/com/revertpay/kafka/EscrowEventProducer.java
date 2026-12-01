package com.revertpay.kafka;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class EscrowEventProducer {

    public static final String TOPIC = "revertpay.escrow.events";

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public void publish(EscrowEvent event) {
        log.info("Publishing escrow event {} for escrowId={}", event.eventType(), event.escrowId());
        kafkaTemplate.send(TOPIC, event.escrowId().toString(), event);
    }
}
