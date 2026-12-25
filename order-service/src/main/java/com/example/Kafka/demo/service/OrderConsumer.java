package com.example.Kafka.demo.service;

import com.example.Kafka.demo.entity.Order;
import com.example.Kafka.demo.repository.OrderRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;

@Service
public class OrderConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderConsumer.class);

    @Autowired
    private OrderRepository repo;

    // Use ConsumerRecord so OTel agent reads traceparent headers for trace linking
    @KafkaListener(topics = "payment-processed", groupId = "order-group")
    public void handlePaymentSuccess(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        Order existing = repo.findById(order.getId())
                .orElseThrow(() -> new IllegalStateException("Order not found: " + order.getId()));
        existing.setStatus("COMPLETED");
        repo.save(existing);
        log.info("Order {} marked COMPLETED", order.getId());
    }

    @KafkaListener(topics = "payment-failed", groupId = "order-group")
    public void handlePaymentFailure(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        log.info("Handling payment-failed for order {}", order.getId());
        Order existing = repo.findById(order.getId())
                .orElseThrow(() -> new IllegalStateException("Order not found: " + order.getId()));
        existing.setStatus("CANCELLED");
        repo.save(existing);
    }

    @KafkaListener(topics = "inventory-failed", groupId = "order-group")
    public void handleInventoryFailure(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        log.info("Handling inventory-failed for order {}", order.getId());
        Order existing = repo.findById(order.getId())
                .orElseThrow(() -> new IllegalStateException("Order not found: " + order.getId()));
        existing.setStatus("CANCELLED");
        repo.save(existing);
    }
}
