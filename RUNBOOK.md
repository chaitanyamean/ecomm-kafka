# Local Development Runbook

How to start, test, and use everything locally.

---

## Prerequisites

```bash
# Check all tools are installed
docker ps                    # Docker Desktop must be running
minikube version             # v1.39+
kubectl version --client     # v1.34+
ollama --version             # for AI analysis
```

---

## Start Everything

### Step 1 — Start minikube (if not running)

```bash
minikube start --driver=docker --memory=4096 --cpus=2
```

### Step 2 — Deploy all pods (first time only)

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

# Apply all manifests in order
kubectl apply -f infra/k8s/00-namespace.yaml
kubectl apply -f infra/k8s/02-secrets.yaml
kubectl apply -f infra/k8s/local/01-postgres-local.yaml
kubectl apply -f infra/k8s/03-kafka.yaml

# Wait for postgres
kubectl rollout status deployment/postgres -n order-saga --timeout=120s

# Seed inventory (first time only)
POSTGRES_POD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d inventory -c \
  "INSERT INTO inventory (product_id, product_name, quantity) VALUES
   (1,'Wireless Mouse',10),(2,'Mechanical Keyboard',5),(3,'USB-C Hub',8)
   ON CONFLICT DO NOTHING;"

# Deploy services
kubectl apply -f infra/k8s/local/04-order-service-local.yaml
kubectl apply -f infra/k8s/local/05-inventory-service-local.yaml
kubectl apply -f infra/k8s/local/06-payment-service-local.yaml
kubectl apply -f infra/k8s/08-jaeger.yaml
```

### Step 3 — Rebuild and reload images (after code changes)

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

# Build
docker build -t order-service:local ./order-service
docker build -t inventory-service:local ./inventory-service
docker build -t payment-service:local ./payment-service

# Load into minikube
minikube image load order-service:local
minikube image load inventory-service:local
minikube image load payment-service:local

# Restart deployments
kubectl rollout restart deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga
kubectl rollout status deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga --timeout=180s
```

---

## Check Pod Status

```bash
kubectl get pods -n order-saga
```

Expected output (all 1/1 Running):
```
NAME                                 READY   STATUS
inventory-service-xxx                1/1     Running
jaeger-xxx                           1/1     Running
kafka-xxx                            1/1     Running
order-service-xxx                    1/1     Running
payment-service-xxx                  1/1     Running
postgres-xxx                         1/1     Running
```

---

## Open 3 Terminals

### Terminal 1 — Jaeger UI

```bash
kubectl port-forward -n order-saga svc/jaeger 16686:16686
```

Open: http://localhost:16686

### Terminal 2 — order-service API

```bash
kubectl port-forward -n order-saga svc/order-service 8080:80
```

### Terminal 3 — KubeOpsPilot

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot
source .venv/bin/activate
uvicorn server:app --host 127.0.0.1 --port 9091
```

Open: http://127.0.0.1:9091

### (Optional) Terminal 4 — Ollama for AI analysis

```bash
ollama serve
# In another tab if model not pulled:
ollama pull qwen2.5:14b
```

---

## Test the Saga

```bash
# Happy path
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":3,"productName":"USB-C Hub","quantity":1}'

# Out of stock
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":2,"productName":"Mechanical Keyboard","quantity":999}'

# Payment declined (FAIL in name triggers failure)
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":1,"productName":"FAIL Me","quantity":1}'

# Check DB state
POSTGRES_POD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d orders     -c "SELECT * FROM orders ORDER BY id;"
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d inventory  -c "SELECT * FROM inventory;"
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d payment_db -c "SELECT * FROM payments;"
```

---

## Trigger Error Scenarios

### Simulated DB timeout (even order IDs)

```bash
curl http://localhost:8080/orders/2
```

### Slow endpoint (5s delay)

```bash
curl http://localhost:8080/orders/slow
```

### Connection pool exhaustion (HikariCP pool size = 2)

```bash
# From inside the cluster — 3 concurrent requests, pool of 2
kubectl exec -n order-saga deployment/order-service -- sh -c \
  'for i in $(seq 1 3); do wget -q -O- http://localhost:8080/orders/slow-db & done; wait'
```

Watch logs:
```bash
kubectl logs -n order-saga deployment/order-service -f --since=1m | \
  grep -E "slow-db|HikariPool|Connection is not available|ERROR"
```

### Dead Kafka consumer (poison message — infinite retry)

```bash
# Step 1: Send poison message
curl http://localhost:8080/orders/poison-kafka

# Step 2: Watch inventory-service retry forever
kubectl logs -n order-saga deployment/inventory-service -f

# Step 3: Post valid order — it will stay PENDING (consumer stuck)
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":3,"productName":"USB-C Hub","quantity":1}'
```

### Startup ordering issue (Postgres not ready)

```bash
# Apply postgres without readiness probe
kubectl apply -f infra/k8s/local/01-postgres-no-probe.yaml

# Restart postgres then immediately restart services
kubectl rollout restart deployment/postgres -n order-saga
kubectl rollout restart deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga

# Watch CrashLoopBackOff
kubectl get pods -n order-saga -w

# Recover
kubectl apply -f infra/k8s/local/01-postgres-local.yaml
kubectl rollout restart deployment/postgres -n order-saga
kubectl rollout restart deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga
```

### inventory-service NPE

```bash
# Needs inventory-service port-forward
kubectl port-forward -n order-saga svc/inventory-service 8081:80
curl http://localhost:8081/inventory/status
```

---

## KubeOpsPilot Usage

1. Open http://127.0.0.1:9091
2. Click a service in the sidebar (order-service, inventory-service, etc.)
3. Set the time window (Last 5 min / 15 min / etc.)
4. Click buttons:
   - **🔴 Errors** — filtered error/exception lines
   - **📋 Logs** — recent logs
   - **📈 Metrics** — CPU/memory (kubectl top)
   - **⚡ Events** — K8s events
   - **🏃 Status** — pod status table
   - **🔍 Describe** — full pod describe
   - **🔗 Traces** — recent Jaeger traces table
   - **Grep** — search logs by pattern
5. Click a **traceId** in log output → see full distributed trace
6. Click **🤖 AI Analyze** → AI gets logs + trace + source code from GitHub

### AI Analysis badges

| Badge | Meaning |
|---|---|
| 🔗 Trace context used | Jaeger trace fetched and given to AI |
| 📄 N source file(s) from GitHub | Actual Java code fetched from GitHub |
| 📝 N recent commits | Last N Git commits shown to AI |

---

## Common Issues

### Port already in use

```bash
lsof -ti:8080 | xargs kill -9   # kill port-forward
lsof -ti:9091 | xargs kill -9   # kill KubeOpsPilot
lsof -ti:16686 | xargs kill -9  # kill Jaeger port-forward
```

### Kafka OOMKilled

```bash
kubectl patch deployment kafka -n order-saga --type=json -p='[
  {"op":"replace","path":"/spec/template/spec/containers/0/resources/limits/memory","value":"768Mi"}
]'
```

### Docker Desktop stopped → minikube dies

```bash
# Start Docker Desktop first, then:
minikube start
```

### Terraform state lock

```bash
aws dynamodb delete-item \
  --region ap-south-1 \
  --table-name terraform-eks-state-locks \
  --key '{"LockID": {"S": "demo-terraform-eks-state-bucket-527197124832/order-saga/terraform.tfstate"}}'
```

### Stale images in minikube

```bash
docker build -t <service>:local ./<service>
minikube image load <service>:local
kubectl rollout restart deployment/<service> -n order-saga
```

---

## Teardown

```bash
# Delete all K8s resources
kubectl delete namespace order-saga

# Stop minikube (keeps state)
minikube stop

# Delete minikube (wipes everything)
minikube delete

# AWS — destroy EKS (avoid charges)
cd infra/terraform
terraform destroy -auto-approve
```
