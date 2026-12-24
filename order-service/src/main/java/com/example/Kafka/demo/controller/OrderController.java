package com.example.Kafka.demo.controller;

import com.example.Kafka.demo.entity.Order;
import com.example.Kafka.demo.repository.OrderRepository;
import com.example.Kafka.demo.service.OrderProducer;
import com.example.Kafka.demo.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
public class OrderController {

    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final OrderProducer orderProducer;

    public OrderController(OrderService orderService,
                           OrderRepository orderRepository,
                           OrderProducer orderProducer) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.orderProducer = orderProducer;
    }

    @PostMapping("/orders")
    public String createOrder(@RequestBody Order order) {
        return orderService.createOrder(order);
    }

    // ── Issue 1: GET /orders/{id} — throws 500 for even IDs ──────────────────
    // Simulates a flaky lookup that fails on certain IDs.
    // KubeOpsPilot "Errors" button will catch these in logs.
    @GetMapping("/orders/{id}")
    public ResponseEntity<Order> getOrder(@PathVariable Long id) {
        log.info("Fetching order with id: {}", id);
        if (id % 2 == 0) {
            log.error("ERROR: Failed to fetch order id={} — database connection timeout (simulated)", id);
            throw new RuntimeException("Database connection timeout while fetching order id=" + id);
        }
        return orderRepository.findById(id)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> {
                    log.error("ERROR: Order not found for id={}", id);
                    return new RuntimeException("Order not found: " + id);
                });
    }

    // ── Issue 2: GET /orders/slow — simulates a slow query (5s delay) ────────
    // Useful for demonstrating latency issues via KubeOpsPilot "Metrics" button.
    @GetMapping("/orders/slow")
    public String slowEndpoint() throws InterruptedException {
        log.warn("WARN: Slow query triggered — this will take 5 seconds");
        long start = System.currentTimeMillis();
        Thread.sleep(5000);
        long elapsed = System.currentTimeMillis() - start;
        log.error("ERROR: Slow query completed in {}ms — exceeded SLA threshold of 2000ms", elapsed);
        return "Slow response after " + elapsed + "ms";
    }

    // ── Issue 4: GET /orders/fail-kafka — publishes to non-existent topic ────
    // Causes a Kafka producer error — realistic misconfiguration issue.
    @GetMapping("/orders/fail-kafka")
    public String failKafka() {
        log.info("Attempting to publish to non-existent Kafka topic: order-dead-letters");
        try {
            Order fakeOrder = new Order();
            fakeOrder.setId(999L);
            fakeOrder.setProductName("Ghost Product");
            fakeOrder.setQuantity(1);
            fakeOrder.setStatus("BROKEN");
            // Send to a topic that has no consumers and wrong config — will log errors
            orderProducer.sendToDeadLetterTopic(fakeOrder);
            return "Published to dead-letter topic";
        } catch (Exception e) {
            log.error("EXCEPTION: Kafka producer failed to send to dead-letter topic — {}", e.getMessage(), e);
            throw new RuntimeException("Kafka publish failed: " + e.getMessage());
        }
    }
}
