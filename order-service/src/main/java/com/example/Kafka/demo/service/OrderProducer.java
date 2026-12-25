package com.example.Kafka.demo.service;

import com.example.Kafka.demo.entity.Order;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
public class OrderProducer {

    private static final Logger log = LoggerFactory.getLogger(OrderProducer.class);

    private final KafkaTemplate<String, Object> kafkaTemplate;

    public OrderProducer(KafkaTemplate<String, Object> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public String sendOrderObjectEvent(Order order) {
        log.info("Sending order event for orderId={}", order.getId());
        kafkaTemplate.send("order-created", order);
        return "Order Object sent to Kafka: " + order.getId();
    }

    // ── Issue 4: publishes to a non-existent / misconfigured topic ────────────
    // This will cause Kafka producer errors visible in logs.
    public void sendToDeadLetterTopic(Order order) {
        log.warn("WARN: Sending to dead-letter topic — this topic has no registered consumers");
        kafkaTemplate.send("order-dead-letters", order)
            .whenComplete((result, ex) -> {
                if (ex != null) {
                    log.error("EXCEPTION: Failed to deliver message to order-dead-letters topic. " +
                              "orderId={}, error={}", order.getId(), ex.getMessage(), ex);
                } else {
                    log.warn("WARN: Message delivered to order-dead-letters but no consumer exists. " +
                             "orderId={} offset={}", order.getId(),
                             result.getRecordMetadata().offset());
                }
            });
    }

    // ── Issue B: publishes a poison message to order-created ─────────────────
    // inventory-service has no DLT — it will retry this message forever,
    // blocking that consumer partition and causing all subsequent orders to
    // pile up in PENDING status.
    public void sendPoisonMessage(Order order) {
        log.warn("WARN: Sending poison message to order-created topic. orderId={}", order.getId());
        kafkaTemplate.send("order-created", order)
            .whenComplete((result, ex) -> {
                if (ex != null) {
                    log.error("EXCEPTION: Failed to send poison message: {}", ex.getMessage(), ex);
                } else {
                    log.error("ERROR: Poison message delivered to order-created at offset={}. " +
                              "inventory-service will now retry it indefinitely.",
                              result.getRecordMetadata().offset());
                }
            });
    }
}
