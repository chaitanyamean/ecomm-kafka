# KubeOpsPilot — Session Progress Log

## What we built in this session

---

## 1. ecomm-kafka — Order Saga Microservices

A 3-service Spring Boot choreography saga connected by Kafka.

| Service | Port | DB | Role |
|---|---|---|---|
| order-service | 8080 | orders | HTTP entry, publishes order-created |
| inventory-service | 8081 | inventory | Reserves/releases stock |
| payment-service | 8082 | payment_db | Charges customer |

**Saga paths:**
- Happy path: order → COMPLETED, inventory decremented, payment PROCESSED
- Out of stock: order → CANCELLED, inventory unchanged
- Payment declined: order → CANCELLED, inventory reserved then released (compensation)

---

## 2. Kubernetes Infrastructure

### Local (minikube)
- 4GB RAM, 2 CPU minikube cluster
- Namespace: `order-saga`
- Pods: order-service, inventory-service, payment-service, kafka, postgres, jaeger

### AWS EKS (Terraform)
- VPC: 2 AZs, public + private subnets, NAT gateways
- EKS: Kubernetes 1.32, 2 × t3.small nodes
- ECR: 3 repos (order-service, inventory-service, payment-service)
- State: S3 bucket `demo-terraform-eks-state-bucket-527197124832`, key `order-saga/terraform.tfstate`

**Files:**
```
infra/terraform/           ← Terraform modules (vpc, eks, ecr)
infra/k8s/                 ← EKS Kubernetes manifests
infra/k8s/local/           ← minikube-specific manifests
infra/deploy.sh            ← one-shot EKS deploy script
infra/README.md            ← step-by-step deployment guide
```

---

## 3. OpenTelemetry Distributed Tracing

**Stack:** `spring-boot-starter-opentelemetry` + Jaeger all-in-one

**How it works:**
- Each service has `spring.kafka.listener.observation-enabled: true` and `spring.kafka.template.observation-enabled: true`
- The same `traceId` propagates from HTTP POST through Kafka through all 3 services
- Example: `traceId=6bd6e5b251a6a048f89448ce9561dd33` appeared in order-service, inventory-service, and payment-service for the same order
- 7 spans in one trace: `http post /orders → order-created send → order-created process → inventory-reserved send → inventory-reserved process → payment-processed send → payment-processed process`

**Key config (application.yaml):**
```yaml
spring:
  kafka:
    listener:
      observation-enabled: true
    template:
      observation-enabled: true

management:
  tracing:
    sampling:
      probability: 1.0
    propagation:
      type: W3C
  opentelemetry:
    tracing:
      export:
        otlp:
          endpoint: http://localhost:4318/v1/traces
  otlp:
    metrics:
      export:
        enabled: false   # Jaeger doesn't accept metrics
```

**K8s env var override:**
```yaml
- name: MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT
  value: "http://jaeger:4318/v1/traces"
- name: MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED
  value: "false"
```

**Log pattern with traceId/spanId:**
```
2026-12-25 03:37:00 INFO OrderProducer [traceId=6bd6e5b251a6a048 spanId=b3caed78] - Sending order event
```

---

## 4. Injected Error Scenarios

| Endpoint | Error | Purpose |
|---|---|---|
| `GET /orders/{even-id}` | 500 RuntimeException | Simulated DB timeout |
| `GET /orders/slow` | 5s delay + ERROR log | Latency simulation |
| `GET /orders/fail-kafka` | Publishes to dead-letter topic | Kafka producer error |
| `GET /orders/slow-db` | Holds DB connection 15s | Connection pool exhaustion |
| `GET /orders/poison-kafka` | Publishes null productId | Infinite Kafka retry (no DLT) |
| `GET /inventory/status` | NullPointerException | Broken health endpoint |
| `GET /inventory/{id}/reserve` | 500 if product not found | Missing product error |

**Connection pool settings (intentionally tiny for demo):**
```yaml
spring:
  datasource:
    hikari:
      maximum-pool-size: 2
      connection-timeout: 5000
```

**How to trigger pool exhaustion:**
```bash
kubectl exec -n order-saga deployment/order-service -- sh -c \
  'for i in $(seq 1 3); do wget -q -O- http://localhost:8080/orders/slow-db & done; wait'
```

---

## 5. KubeOpsPilot — AI Diagnostic Tool

A FastAPI + Vanilla JS tool that diagnoses Kubernetes issues using AI.

**Location:** `/Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot`

**Features built:**

### Signal Collection
- kubectl logs with `--since` time filter (5m / 15m / 30m / 1h / 3h / 24h)
- kubectl events, describe, top (metrics)
- Deployment restart

### Jaeger Integration
- `/api/jaeger/services` — list services reporting traces
- `/api/jaeger/trace/{traceId}` — fetch full distributed trace
- `/api/jaeger/recent/{service}` — recent traces for a service
- TraceIds in log output are clickable blue links → opens full trace
- **Traces** button in toolbar shows recent traces table

### Source Code from GitHub (Phase 1) ✅
- Stack trace parser extracts `com.example.*` frames
- Keyword inference maps log keywords → controller methods
- GitHub API fetches ±10 lines around the error line
- Code injected into AI prompt with `→` arrow on error line
- AI sees real code, not just error message

### AI Analysis
- Uses Ollama `qwen2.5:14b` (self-hosted)
- Rich prompt with: service context, known issues, distributed trace, source code, recent commits
- Output: summary, root cause (referencing actual code), error classification, saga impact, recommended action
- Badges show what context was used: 🔗 Trace / 📄 Source code / 📝 Commits

### Service Registry (server.py)
```python
SERVICES = {
    "order-service":     {"label": "order-service",     "lang": "java", "port": 8080, "jaeger_name": "Kafka-demo"},
    "inventory-service": {"label": "inventory-service", "lang": "java", "port": 8081, "jaeger_name": "inventory-service"},
    "payment-service":   {"label": "payment-service",   "lang": "java", "port": 8082, "jaeger_name": "payment-service"},
    "kafka":             {"label": "kafka",              "lang": "jvm",  "port": 9092, "jaeger_name": None},
    "postgres":          {"label": "postgres",           "lang": "postgres", "port": 5432, "jaeger_name": None},
}
```

### GitHub Config (server.py)
```python
GITHUB_REPOS = {
    "order-service":     ("chaitanyamean", "ecomm-kafka", "main"),
    "inventory-service": ("chaitanyamean", "ecomm-kafka", "main"),
    "payment-service":   ("chaitanyamean", "ecomm-kafka", "main"),
}
PACKAGE_TO_MODULE = {
    "com.example.Kafka.demo":        "order-service/src/main/java",
    "com.example.inventory_service": "inventory-service/src/main/java",
    "com.example.payment_service":   "payment-service/src/main/java",
}
```

---

## 6. What's Next — Phase 2+

| Phase | What | Status |
|---|---|---|
| Phase 0 | Signals, OTel, Jaeger, error injection | ✅ Done |
| Phase 1 | Source code from GitHub | ✅ Done |
| Phase 2 | RAG with ChromaDB — incident memory | 🔜 Next |
| Phase 3 | Git commit blame — find the regression commit | 🔜 |
| Phase 4 | Agentic multi-step diagnosis | 🔜 |
| Phase 5 | Structured JSON output + API + Slack | 🔜 |
| Phase 6 | Multi-cluster, multi-repo | 🔜 |

---

## 7. Git Commits

| Commit | What |
|---|---|
| `d64a50a` | Initial ecomm-kafka (order-saga tutorial) |
| `ad49a58` | EKS infra (Terraform + K8s manifests + deploy script) |
| Latest | OTel tracing, error injection, KubeOpsPilot updates |

Repo: https://github.com/chaitanyamean/ecomm-kafka
