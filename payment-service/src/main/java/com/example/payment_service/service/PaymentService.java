package com.example.payment_service.service;

import com.example.payment_service.dto.Order;
import com.example.payment_service.entity.Payment;
import com.example.payment_service.repository.PaymentRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository repo;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    public PaymentService(PaymentRepository repo, KafkaTemplate<String, Object> kafkaTemplate) {
        this.repo = repo;
        this.kafkaTemplate = kafkaTemplate;
    }

    // Use ConsumerRecord so OTel agent can read traceparent headers
    @KafkaListener(topics = "inventory-reserved", groupId = "payment-group")
    public void processPayment(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        log.info("Processing payment for order: {}, productName={}", order.getId(), order.getProductName());

        String name = order.getProductName() == null ? "" : order.getProductName().toLowerCase();
        boolean paymentOk = !name.contains("fail");

        Payment payment = new Payment();
        payment.setOrderId(order.getId());
        payment.setStatus(paymentOk ? "PROCESSED" : "FAILED");
        repo.save(payment);

        if (paymentOk) {
            kafkaTemplate.send("payment-processed", order);
            log.info("Payment processed for order: {}", order.getId());
        } else {
            kafkaTemplate.send("payment-failed", order);
            log.warn("Payment failed for order: {}", order.getId());
        }
    }
}
