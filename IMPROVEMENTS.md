# ecomm-kafka — Improvement Roadmap

> Analysis of the three-service choreography saga (order · inventory · payment)
> and a prioritised list of things to fix, add, and harden.

---

## Table of Contents

1. [Architecture Recap](#1-architecture-recap)
2. [Critical Bugs — Fix First](#2-critical-bugs--fix-first)
3. [Resilience & Reliability](#3-resilience--reliability)
4. [Observability](#4-observability)
5. [Data Model Improvements](#5-data-model-improvements)
6. [API & Contract Improvements](#6-api--contract-improvements)
7. [Security](#7-security)
8. [Infrastructure & Kubernetes](#8-infrastructure--kubernetes)
9. [Code Quality](#9-code-quality)
10. [Priority Order](#10-priority-order)

---

## 1. Architecture Recap

Three Spring Boot services communicate exclusively through Kafka topics using a
**choreography saga** (no central coordinator). Each service owns its own Postgres
database and its own local copy of the shared message schema.

```
POST /orders
      │
      ▼
┌─────────────────┐   order-created    ┌──────────────────┐
│  order-service  │ ─────────────────► │inventory-service │
│  (port 8080)    │ ◄────────────────  │  (port 8081)     │
└─────────────────┘  inventory-failed  └──────────┬───────┘
        ▲             inventory-released           │ inventory-reserved
        │                                          ▼
        │            payment-processed   ┌──────────────────┐
        └─────────────────────────────── │ payment-service  │
                     payment-failed      │  (port 8082)     │
                                         └──────────────────┘
```

**Topics in play**

| Topic | Producer | Consumer(s) |
|---|---|---|
| `order-created` | order-service | inventory-service |
| `inventory-reserved` | inventory-service | payment-service |
| `inventory-failed` | inventory-service | order-service |
| `inventory-released` | inventory-service | _(audit only)_ |
| `payment-processed` | payment-service | order-service |
| `payment-failed` | payment-service | order-service, inventory-service |

---

## 2. Critical Bugs — Fix First

### 2.1 Race condition → inventory overselling

**Where:** `InventoryService.reserveInventory`

**Problem:** Two concurrent orders for the same product both pass the
`quantity >= requested` check before either save completes. Both decrement
stock — quantity goes negative without any error.

**Fix A — optimistic locking (simplest)**

```java
// Inventory.java
@Version
private Long version;   // Hibernate retries on conflict with OptimisticLockingFailureException
```

Catch `OptimisticLockingFailureException` in the listener and publish
`inventory-failed` instead.

**Fix B — atomic SQL update (more explicit)**

```java
@Modifying
@Query("""
    UPDATE Inventory i
    SET i.quantity = i.quantity - :qty
    WHERE i.id = :id AND i.quantity >= :qty
    """)
int decrementIfAvailable(@Param("id") Long id, @Param("qty") int qty);
```

Check the return value: `0` → not enough stock → publish `inventory-failed`.

---

### 2.2 No Dead Letter Topic → consumer stuck forever

**Where:** all `@KafkaListener` methods across all three services

**Problem:** any unhandled exception causes Spring Kafka to retry the same
message indefinitely, blocking that partition. The `/orders/poison-kafka`
endpoint in `OrderController` demonstrates this explicitly — one bad message
bricks the inventory consumer and all subsequent valid orders pile up in
`PENDING`.

**Fix:** configure a `DefaultErrorHandler` with bounded retries and a DLT
recoverer in each service's Kafka config class:

```java
@Bean
public ConcurrentKafkaListenerContainerFactory<?, ?> kafkaListenerContainerFactory(
        ConsumerFactory<Object, Object> cf,
        KafkaTemplate<Object, Object> tpl) {

    var factory = new ConcurrentKafkaListenerContainerFactory<>();
    factory.setConsumerFactory(cf);
    factory.setCommonErrorHandler(
        new DefaultErrorHandler(
            new DeadLetterPublishingRecoverer(tpl),   // → <topic>.DLT
            new FixedBackOff(1000L, 3)                // 3 retries, 1 s apart
        )
    );
    return factory;
}
```

Add a monitoring alert on any `.DLT` topic receiving messages.

---

### 2.3 `releaseInventory` crashes on missing product

**Where:** `InventoryService.releaseInventory`

```java
// Current — throws NoSuchElementException if product was deleted
Inventory inventory = repo.findById(order.getProductId()).get();
```

**Fix:**

```java
Inventory inventory = repo.findById(order.getProductId())
    .orElseThrow(() -> new IllegalStateException(
        "Cannot release inventory: product not found for orderId=" + order.getId()));
```

---

### 2.4 Payment decision leaks test logic into production

**Where:** `PaymentService.processPayment`

```java
// Current
boolean paymentOk = !order.getProductName().toLowerCase().contains("fail");
```

This fails silently for any real product whose name contains the word "fail".

**Fix:** introduce a `PaymentGateway` interface with a stub and a real
implementation, selected via Spring profiles:

```java
public interface PaymentGateway {
    boolean charge(Order order);
}

@Component @Profile("!dev")
public class StripePaymentGateway implements PaymentGateway { ... }

@Component @Profile("dev")
public class StubPaymentGateway implements PaymentGateway {
    public boolean charge(Order order) {
        return !order.getProductName().toLowerCase().contains("fail");
    }
}
```

---

## 3. Resilience & Reliability

### 3.1 Idempotency — duplicate messages cause double-processing

Kafka delivers **at-least-once**. If a service crashes after writing to the DB
but before committing the offset, it re-processes the same message on restart.

**Current risk per service:**

| Service | Duplicate effect |
|---|---|
| inventory-service | Stock decremented twice → oversold |
| payment-service | Two `Payment` rows → customer charged twice |
| order-service | Status overwritten (benign but noisy) |

**Fix for payment-service (highest impact):**

```sql
ALTER TABLE payments ADD CONSTRAINT uq_payments_order_id UNIQUE (order_id);
```

```java
// PaymentService.processPayment
if (repo.existsByOrderId(order.getId())) {
    log.warn("Duplicate payment event for orderId={}, skipping", order.getId());
    return;
}
```

Apply the same guard to inventory (check if stock was already decremented for
this `orderId`).

---

### 3.2 Saga timeout — orders stuck in PENDING forever

If a Kafka message is dropped or a service is down long enough that the message
expires, an order stays in `PENDING` with no one to advance it.

**Fix:** a scheduled cleanup job in order-service:

```java
@Scheduled(fixedDelay = 60_000)
public void cancelStalePendingOrders() {
    Instant cutoff = Instant.now().minus(Duration.ofMinutes(10));
    List<Order> stale = repo.findByStatusAndCreatedAtBefore("PENDING", cutoff);
    stale.forEach(o -> {
        o.setStatus("CANCELLED");
        log.warn("Saga timeout: cancelling stale order {}", o.getId());
    });
    repo.saveAll(stale);
}
```

---

### 3.3 Kafka producer fire-and-forget

`OrderService.createOrder` calls `kafkaTemplate.send(...)` without handling
send failures. If Kafka is unavailable, the order is saved as `PENDING` in
the DB but no event is ever published — the saga never starts.

**Fix:**

```java
kafkaTemplate.send("order-created", order)
    .whenComplete((result, ex) -> {
        if (ex != null) {
            log.error("Failed to publish order-created for orderId={}", order.getId(), ex);
            // compensate: mark order CANCELLED or schedule a retry
        }
    });
```

---

### 3.4 HikariCP pool exhaustion

The `/orders/slow-db` endpoint demonstrates this: 10+ concurrent requests that
each hold a DB connection for 15 s exhaust the default pool of 10, causing all
other requests to block indefinitely.

**Fix:** tune Hikari settings in each service's `application.yaml`:

```yaml
spring:
  datasource:
    hikari:
      maximum-pool-size: 20
      connection-timeout: 5000      # fail fast after 5 s instead of hanging
      idle-timeout: 300000
      max-lifetime: 1200000
```

---

## 4. Observability

The codebase already uses `ConsumerRecord` on every listener to enable OTel
header propagation — the groundwork is there. These additions complete it.

### 4.1 Distributed tracing (OTel → Jaeger)

Add the OpenTelemetry Java agent to each service's `Dockerfile`:

```dockerfile
ADD https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/latest/download/opentelemetry-javaagent.jar \
    /app/otel-agent.jar

ENTRYPOINT ["java",
  "-javaagent:/app/otel-agent.jar",
  "-Dotel.service.name=order-service",
  "-Dotel.exporter.otlp.endpoint=http://jaeger:4317",
  "-jar", "app.jar"]
```

The Jaeger manifest is already in `infra/k8s/08-jaeger.yaml` — just wire up
the agent and a single trace will span all three services linked by
`traceparent` headers on Kafka messages.

---

### 4.2 Metrics (Micrometer → Prometheus → Grafana)

Add to each service's `pom.xml`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

Expose `/actuator/prometheus` and add a custom counter for business metrics:

```java
// OrderService.java
private final Counter ordersCreated;

public OrderService(..., MeterRegistry registry) {
    this.ordersCreated = Counter.builder("orders.created.total")
        .description("Total orders submitted")
        .register(registry);
}

public String createOrder(Order order) {
    // ...
    ordersCreated.increment();
}
```

**Key metrics to monitor:**

| Metric | What it tells you |
|---|---|
| `kafka_consumer_lag` | Backlog building up on a topic |
| `hikaricp_connections_active` | DB pool pressure |
| `http_server_requests_seconds` | API latency and error rate |
| `orders.created.total` / `orders.completed.total` | Business throughput |
| `.DLT` topic message count | Poison / unprocessable messages |

---

### 4.3 Structured logging

Replace plain string log calls with MDC-enriched JSON logs:

```java
MDC.put("orderId", String.valueOf(order.getId()));
MDC.put("productId", String.valueOf(order.getProductId()));
try {
    // ... business logic
} finally {
    MDC.clear();
}
```

Add `logstash-logback-encoder` to output JSON — makes logs searchable in
Loki, ELK, or CloudWatch Logs Insights.

---

## 5. Data Model Improvements

| Issue | Current | Fix |
|---|---|---|
| Order status is a free-form String | `"PENDING"`, `"COMPLETED"` | `enum OrderStatus { PENDING, COMPLETED, CANCELLED }` |
| `productId` is a primitive `long` | Can't be null, hides missing data | Change to `Long` |
| No timestamps on any entity | No audit trail | Add `@CreationTimestamp` and `@UpdateTimestamp` |
| No monetary amount | Payments have no value recorded | Add `BigDecimal amount` to `Order` and `Payment` |
| `Inventory.productId` is `@GeneratedValue` | Can't use known IDs | Separate surrogate `id` from natural `productId` |
| `Order.status` is set by string literals | Typo-prone | Use `OrderStatus` enum everywhere |

---

## 6. API & Contract Improvements

### 6.1 Input validation

`POST /orders` currently accepts any JSON — zero quantity, negative productId,
null productName — all pass silently into the saga.

```java
// Order.java (request DTO)
public class OrderRequest {
    @NotNull @Positive
    private Long productId;

    @NotBlank @Size(max = 255)
    private String productName;

    @Positive
    private int quantity;
}
```

Add `@Valid` to the controller:

```java
@PostMapping("/orders")
public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody OrderRequest request) { ... }
```

Add a `@ControllerAdvice` to return structured `400` responses for validation
failures.

---

### 6.2 Proper HTTP response from `POST /orders`

```java
// Current — returns a plain String
public String createOrder(@RequestBody Order order)
// → "Order saved with PENDING status"

// Fix — return 201 with orderId and status
public ResponseEntity<Map<String, Object>> createOrder(...) {
    Order saved = orderService.createOrder(request);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(Map.of("orderId", saved.getId(), "status", saved.getStatus()));
}
```

---

### 6.3 Versioned API prefix

Add `/api/v1/` before routes go to production. Retrofitting later is a
breaking change for all callers.

```java
@RequestMapping("/api/v1/orders")
```

---

### 6.4 Paginated order list

```java
@GetMapping("/api/v1/orders")
public Page<Order> listOrders(
        @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "20") int size) {
    return orderRepository.findAll(PageRequest.of(page, size, Sort.by("id").descending()));
}
```

---

## 7. Security

| Gap | Risk | Fix |
|---|---|---|
| Kafka uses `PLAINTEXT` for all listeners | Messages in transit readable | SASL/SCRAM + TLS between brokers and clients |
| Postgres password is `postgres` hardcoded | Credential exposure | Per-service DB users with least privilege; secrets from Vault / AWS Secrets Manager via External Secrets Operator |
| No auth on any HTTP endpoint | Anyone can create orders | Spring Security + JWT (or OAuth2 resource server) on order-service |
| `trusted.packages: "*"` on Kafka deserializer | Deserialization gadget attack | Narrow to `com.example.*` |
| K8s Secrets are base64 not encrypted | Secret leakage if etcd is exposed | Enable envelope encryption on etcd or use External Secrets Operator |

---

## 8. Infrastructure & Kubernetes

### 8.1 Resource limits on all deployments

No `resources.requests/limits` are set. An OOMKilled pod restarts mid-saga,
losing the in-flight Kafka offset commit.

```yaml
resources:
  requests:
    cpu: "250m"
    memory: "512Mi"
  limits:
    cpu: "500m"
    memory: "768Mi"
```

---

### 8.2 Liveness and readiness probes

Spring Boot Actuator exposes these out of the box once actuator is on the
classpath:

```yaml
livenessProbe:
  httpGet:
    path: /actuator/health/liveness
    port: 8080
  initialDelaySeconds: 30
  periodSeconds: 10

readinessProbe:
  httpGet:
    path: /actuator/health/readiness
    port: 8080
  initialDelaySeconds: 20
  periodSeconds: 5
```

---

### 8.3 Kafka partition key

All topics currently use 1 partition and no message key. Partition by `orderId`
so all events for the same order land on the same partition and are processed
in order:

```java
kafkaTemplate.send("order-created", String.valueOf(order.getId()), order);
```

---

### 8.4 Single-node Kafka

Fine for development. For production, use a managed broker (AWS MSK or
Confluent Cloud) with ≥ 3 brokers and replication factor 3.

---

### 8.5 Separate Postgres instances per service

The shared Postgres instance is a single point of failure and means one slow
query can starve all three services. For production, give each service its own
RDS/Aurora instance.

---

## 9. Code Quality

| Issue | Fix |
|---|---|
| Mix of `@Autowired` field injection and constructor injection | Standardise on constructor injection — easier to unit-test |
| `OrderController` calls `orderRepository` directly | Move all DB access through `OrderService` |
| Simulation endpoints (`/slow`, `/slow-db`, `/poison-kafka`) mixed with real endpoints | Move them to a `@Profile("dev")` or `@Profile("chaos")` controller |
| No tests | Add at least one integration test per saga path using `@EmbeddedKafka` |
| Package name `com.example.Kafka.demo` has mixed case | Rename to `com.example.order.service` |
| `Order.status` set by magic string literals scattered across three services | Use the `OrderStatus` enum and a shared events library or just consistent constants |

---

## 10. Priority Order

Work through these roughly in this sequence — each tier unblocks the next.

### Tier 1 — Must fix before any real traffic

1. **Dead Letter Topic + error handler** — prevents consumer threads from
   getting permanently stuck on a bad message
2. **Optimistic locking on inventory** — prevents silent overselling under
   concurrent load
3. **Idempotency on payments** — prevents duplicate charges on message replay

### Tier 2 — High value, low effort

4. **Input validation** — stop bad data before it enters the saga
5. **Finish distributed tracing** (OTel agent + Jaeger) — already half-wired,
   one Dockerfile change per service
6. **Proper HTTP response from `POST /orders`** — `201 Created` with `orderId`

### Tier 3 — Operational safety

7. **Saga timeout / stuck-order cleanup** — cancel orders stuck in `PENDING`
8. **Metrics + Prometheus + Grafana dashboards** — needed before load testing
9. **Resource limits + probes on K8s** — prevent cascading restarts mid-saga

### Tier 4 — Production hardening

10. **Security** — Kafka SASL/TLS, per-service DB credentials, JWT on API
11. **Separate Postgres per service** — eliminate shared-DB bottleneck
12. **Multi-node Kafka (MSK / Confluent)** — eliminate single broker SPOF
