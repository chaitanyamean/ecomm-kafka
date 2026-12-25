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

    // ── Issue 1 (existing): GET /orders/{id} — throws 500 for even IDs ───────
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

    // ── Issue 2 (existing): GET /orders/slow — 5s delay ─────────────────────
    @GetMapping("/orders/slow")
    public String slowEndpoint() throws InterruptedException {
        log.warn("WARN: Slow query triggered — this will take 5 seconds");
        long start = System.currentTimeMillis();
        Thread.sleep(5000);
        long elapsed = System.currentTimeMillis() - start;
        log.error("ERROR: Slow query completed in {}ms — exceeded SLA threshold of 2000ms", elapsed);
        return "Slow response after " + elapsed + "ms";
    }

    // ── Issue 3 (existing): GET /orders/fail-kafka — dead-letter topic ───────
    @GetMapping("/orders/fail-kafka")
    public String failKafka() {
        log.info("Attempting to publish to non-existent Kafka topic: order-dead-letters");
        try {
            Order fakeOrder = new Order();
            fakeOrder.setId(999L);
            fakeOrder.setProductName("Ghost Product");
            fakeOrder.setQuantity(1);
            fakeOrder.setStatus("BROKEN");
            orderProducer.sendToDeadLetterTopic(fakeOrder);
            return "Published to dead-letter topic";
        } catch (Exception e) {
            log.error("EXCEPTION: Kafka producer failed to send to dead-letter topic — {}", e.getMessage(), e);
            throw new RuntimeException("Kafka publish failed: " + e.getMessage());
        }
    }

    // ── NEW Issue A: GET /orders/slow-db — holds a DB connection for 15s ─────
    // Simulates connection pool exhaustion.
    // HikariCP default pool = 10. Fire 11+ concurrent requests and pool exhausts.
    // Trigger: for i in {1..12}; do curl -s http://localhost:8080/orders/slow-db & done; wait
    @GetMapping("/orders/slow-db")
    @org.springframework.transaction.annotation.Transactional
    public String slowDbEndpoint() throws InterruptedException {
        log.warn("WARN: slow-db endpoint called — holding DB connection for 15 seconds");
        log.warn("WARN: If 10+ concurrent calls are active, HikariCP pool will exhaust");

        // Execute a real query to actually acquire a connection from the pool
        long count = orderRepository.count();
        log.info("INFO: Acquired DB connection. orders count={}. Holding for 15s...", count);

        // Hold the connection open — simulates a slow/hanging DB query
        Thread.sleep(15000);

        log.error("ERROR: slow-db completed after 15s — connection held too long, pool pressure created");
        return "Held DB connection for 15s. Total orders: " + count;
    }

    // ── NEW Issue B: GET /orders/poison-kafka — publishes a poison message ────
    // Publishes an order with productId=null to order-created topic.
    // inventory-service does repo.findById(null) → IllegalArgumentException
    // Without a Dead Letter Topic (DLT) configured, Spring Kafka retries FOREVER.
    // The consumer thread is blocked — new valid orders on that partition back up.
    //
    // Trigger: curl http://localhost:8080/orders/poison-kafka
    // Observe: kubectl logs -n order-saga deployment/inventory-service -f
    //          → infinite "Kafka listener failed; retrying..." loop
    // Then:    post a valid order → it stays PENDING (consumer is stuck)
    @GetMapping("/orders/poison-kafka")
    public String poisonKafka() {
        log.warn("WARN: Publishing poison message to order-created topic (productId=null)");
        log.warn("WARN: inventory-service has no DLT configured — this will cause infinite retry loop");

        // Create an order with null productId — will cause NPE/IllegalArgumentException
        // in inventory-service when it calls repo.findById(null)
        Order poisonOrder = new Order();
        poisonOrder.setId(-1L);               // sentinel ID to identify poison message
        poisonOrder.setProductName("POISON-MESSAGE");
        poisonOrder.setQuantity(1);
        poisonOrder.setStatus("POISON");
        // productId intentionally left as 0 (default long) — will cause
        // "identifier id cannot be null" in inventory-service if 0 not found

        orderProducer.sendPoisonMessage(poisonOrder);

        log.error("ERROR: Poison message sent to order-created. " +
                  "inventory-service consumer will now retry indefinitely. " +
                  "New orders will be blocked on that partition.");
        return "Poison message published. Watch inventory-service logs for infinite retry loop.";
    }
}
