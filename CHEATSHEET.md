# Order Saga + KubeOpsPilot — Command Cheat Sheet

> Run these in order top-to-bottom on a fresh machine. Skip sections you've already done.

---

## 0 — Prerequisites check

```bash
docker ps                          # Docker Desktop must be running
minikube version                   # v1.39+
kubectl version --client           # v1.34+
helm version                       # v3+
terraform version                  # v1.5+
aws --version                      # v2+
ollama --version                   # for AI analysis
```

---

## 1 — Docker (build images)

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

# Build all 3 services
docker build -t order-service:local ./order-service
docker build -t inventory-service:local ./inventory-service
docker build -t payment-service:local ./payment-service

# Verify images exist
docker images | grep local
```

---

## 2 — Minikube (local Kubernetes)

```bash
# Start cluster
minikube start --driver=docker --memory=4096 --cpus=2

# Check status
minikube status

# Load images into minikube
minikube image load order-service:local
minikube image load inventory-service:local
minikube image load payment-service:local
minikube image load jaegertracing/all-in-one:latest

# Verify images inside minikube
minikube image ls | grep -E "local|jaeger"

# Stop / delete
minikube stop
minikube delete
```

---

## 3 — kubectl (deploy to minikube)

### 3.1 — First-time setup

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

# Create namespace + secrets
kubectl apply -f infra/k8s/00-namespace.yaml
kubectl apply -f infra/k8s/02-secrets.yaml

# Deploy infrastructure pods
kubectl apply -f infra/k8s/local/01-postgres-local.yaml
kubectl apply -f infra/k8s/03-kafka.yaml

# Wait for postgres to be ready
kubectl rollout status deployment/postgres -n order-saga --timeout=120s

# Seed inventory (run once after postgres is up)
PGPOD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")
kubectl exec -n order-saga $PGPOD -- psql -U postgres -d inventory -c \
  "INSERT INTO inventory (product_id, product_name, quantity) VALUES
   (1,'Wireless Mouse',10),(2,'Mechanical Keyboard',5),(3,'USB-C Hub',8)
   ON CONFLICT DO NOTHING;"

# Deploy services + Jaeger
kubectl apply -f infra/k8s/local/04-order-service-local.yaml
kubectl apply -f infra/k8s/local/05-inventory-service-local.yaml
kubectl apply -f infra/k8s/local/06-payment-service-local.yaml
kubectl apply -f infra/k8s/08-jaeger.yaml

# Wait for all services
kubectl rollout status deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga --timeout=180s
```

### 3.2 — After every code change (rebuild + redeploy)

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

docker build -t order-service:local ./order-service
minikube image load order-service:local
kubectl rollout restart deployment/order-service -n order-saga
kubectl rollout status deployment/order-service -n order-saga --timeout=120s

# Same for other services:
docker build -t inventory-service:local ./inventory-service
minikube image load inventory-service:local
kubectl rollout restart deployment/inventory-service -n order-saga

docker build -t payment-service:local ./payment-service
minikube image load payment-service:local
kubectl rollout restart deployment/payment-service -n order-saga
```

### 3.3 — Status checks

```bash
# Check all pods
kubectl get pods -n order-saga

# Watch pods live
kubectl get pods -n order-saga -w

# Check all services
kubectl get svc -n order-saga

# Describe a pod (events, restarts, resource usage)
kubectl describe pod -n order-saga -l app=order-service

# CPU/memory
kubectl top pods -n order-saga
```

### 3.4 — Logs

```bash
# Tail logs (live)
kubectl logs -n order-saga deployment/order-service -f

# Last 1 minute
kubectl logs -n order-saga deployment/order-service --since=1m

# Filter for errors only
kubectl logs -n order-saga deployment/order-service --since=5m | \
  grep -E "ERROR|EXCEPTION|FATAL"

# Same for other services
kubectl logs -n order-saga deployment/inventory-service --since=5m
kubectl logs -n order-saga deployment/payment-service --since=5m
kubectl logs -n order-saga deployment/kafka --since=5m
kubectl logs -n order-saga deployment/postgres --since=5m
```

### 3.5 — Port forwards (keep these terminals open)

```bash
# Terminal 1 — order-service API
kubectl port-forward -n order-saga svc/order-service 8080:80

# Terminal 2 — Jaeger UI
kubectl port-forward -n order-saga svc/jaeger 16686:16686

# Terminal 3 — inventory-service (for NPE demo)
kubectl port-forward -n order-saga svc/inventory-service 8081:80
```

### 3.6 — Database queries

```bash
PGPOD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")

kubectl exec -n order-saga $PGPOD -- psql -U postgres -d orders     -c "SELECT * FROM orders ORDER BY id;"
kubectl exec -n order-saga $PGPOD -- psql -U postgres -d inventory  -c "SELECT * FROM inventory;"
kubectl exec -n order-saga $PGPOD -- psql -U postgres -d payment_db -c "SELECT * FROM payments;"
```

### 3.7 — Exec into a pod

```bash
# Run a command inside a pod
kubectl exec -n order-saga deployment/order-service -- sh -c "wget -q -O- http://localhost:8080/orders/slow-db"

# Interactive shell
kubectl exec -it -n order-saga deployment/order-service -- sh
```

### 3.8 — Restart / patch / delete

```bash
# Restart a deployment
kubectl rollout restart deployment/order-service -n order-saga

# Restart all services
kubectl rollout restart deployment/order-service deployment/inventory-service deployment/payment-service -n order-saga

# Patch kafka memory limit
kubectl patch deployment kafka -n order-saga --type=json -p='[
  {"op":"replace","path":"/spec/template/spec/containers/0/resources/limits/memory","value":"768Mi"}
]'

# Delete and recreate a pod (K8s will recreate it)
kubectl delete pod -n order-saga -l app=postgres

# Delete everything
kubectl delete namespace order-saga
```

---

## 4 — curl (test the saga)

```bash
# Happy path
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":3,"productName":"USB-C Hub","quantity":1}'

# Out of stock
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":2,"productName":"Mechanical Keyboard","quantity":999}'

# Payment declined (FAIL in name)
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":1,"productName":"FAIL Me","quantity":1}'

# Error scenarios
curl http://localhost:8080/orders/2            # 500 — simulated DB timeout (even IDs)
curl http://localhost:8080/orders/1            # 200 — returns order if exists
curl http://localhost:8080/orders/slow         # 5s delay
curl http://localhost:8080/orders/fail-kafka   # Kafka dead-letter
curl http://localhost:8080/orders/poison-kafka # Infinite retry (no DLT)
curl http://localhost:8081/inventory/status    # NPE (needs port-forward on 8081)

# Connection pool exhaustion (run from inside the cluster)
kubectl exec -n order-saga deployment/order-service -- sh -c \
  'for i in $(seq 1 3); do wget -q -O- http://localhost:8080/orders/slow-db & done; wait'
```

---

## 5 — Terraform (AWS EKS)

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka/infra/terraform

# Init (first time or after module changes)
terraform init

# Plan (see what will be created)
terraform plan

# Apply (creates VPC, EKS, ECR — takes ~15 min)
terraform apply -auto-approve

# View outputs
terraform output

# Update kubeconfig after EKS is up
aws eks update-kubeconfig --region ap-south-1 --name order-saga

# Verify EKS nodes
kubectl get nodes

# Destroy everything (avoid charges)
terraform destroy -auto-approve
```

### Fix stale Terraform lock

```bash
aws dynamodb delete-item \
  --region ap-south-1 \
  --table-name terraform-eks-state-locks \
  --key '{"LockID": {"S": "demo-terraform-eks-state-bucket-527197124832/order-saga/terraform.tfstate"}}'
```

---

## 6 — AWS / ECR (push images to EKS)

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
REGION=ap-south-1

# ECR login
aws ecr get-login-password --region $REGION | \
  docker login --username AWS --password-stdin $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com

# Build + push (use linux/arm64 for Mac M1/M2)
docker build -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/order-service:latest ./order-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/order-service:latest

docker build -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/inventory-service:latest ./inventory-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/inventory-service:latest

docker build -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/payment-service:latest ./payment-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/payment-service:latest

# Verify images in ECR
aws ecr list-images --region $REGION --repository-name order-saga/order-service
```

---

## 7 — KubeOpsPilot

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot

# Setup venv (first time)
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# Start
source .venv/bin/activate
uvicorn server:app --host 127.0.0.1 --port 9091

# Kill if port in use
lsof -ti:9091 | xargs kill -9
```

Open: http://127.0.0.1:9091

---

## 8 — Ollama (AI analysis)

```bash
# Start Ollama server
ollama serve

# Pull model (first time, ~8GB download)
ollama pull qwen2.5:14b

# List models
ollama list

# Test model
ollama run qwen2.5:14b "explain HikariCP connection pool exhaustion in 2 sentences"
```

---

## 9 — Git

```bash
cd /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka

# Check status
git log --oneline -10
git status

# Add and commit
git add -p                     # stage changes interactively
git commit -m "your message"

# Push
git push origin main

# If push fails (large file)
git reset --soft HEAD~1        # undo last commit, keep changes staged
# fix the issue, then recommit

# Check what's being pushed
git diff HEAD~1 HEAD --stat
```

---

## 10 — Kill all port-forwards

```bash
lsof -ti:8080 | xargs kill -9 2>/dev/null
lsof -ti:8081 | xargs kill -9 2>/dev/null
lsof -ti:9091 | xargs kill -9 2>/dev/null
lsof -ti:16686 | xargs kill -9 2>/dev/null
```

---

## Quick Start Summary (coming back after a break)

```bash
# 1. Start Docker Desktop (from Applications)

# 2. Start minikube
minikube start

# 3. Check pods are running
kubectl get pods -n order-saga

# 4. If pods not running, redeploy
kubectl apply -f /Users/Krishna.Vulchi/Documents/GitHub/ecomm-kafka/infra/k8s/local/

# 5. Open port-forwards (3 terminals)
kubectl port-forward -n order-saga svc/order-service 8080:80
kubectl port-forward -n order-saga svc/jaeger 16686:16686

# 6. Start KubeOpsPilot
cd /Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot
source .venv/bin/activate && uvicorn server:app --host 127.0.0.1 --port 9091

# 7. Start Ollama (for AI)
ollama serve

# 8. Test
curl -X POST http://localhost:8080/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":3,"productName":"USB-C Hub","quantity":1}'
```
