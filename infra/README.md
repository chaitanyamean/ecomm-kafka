# Order Saga — EKS Deployment

Deploys the order-saga microservices (order-service, inventory-service, payment-service)
to AWS EKS using Terraform for infrastructure and kubectl for Kubernetes manifests.

---

## Folder structure

```
infra/
├── deploy.sh                  ← one-shot deploy script
├── terraform/
│   ├── main.tf                ← root: wires VPC + EKS + ECR modules
│   ├── variables.tf
│   ├── outputs.tf
│   └── modules/
│       ├── vpc/               ← VPC, subnets, NAT gateways, route tables
│       ├── eks/               ← EKS cluster, node groups, OIDC, ALB IAM role
│       └── ecr/               ← ECR repos for the 3 services
└── k8s/
    ├── 00-namespace.yaml      ← order-saga namespace
    ├── 01-postgres.yaml       ← Postgres pod + PVC + Service
    ├── 02-secrets.yaml        ← postgres credentials (base64)
    ├── 03-kafka.yaml          ← Kafka single-node KRaft pod + Service
    ├── 04-order-service.yaml  ← order-service Deployment + Service
    ├── 05-inventory-service.yaml
    ├── 06-payment-service.yaml
    ├── 07-ingress.yaml        ← ALB controller SA + Ingress for order-service
    └── alb-controller-values.yaml  ← Helm values for ALB controller
```

---

## AWS resources created

| Resource | Details | Cost note |
|---|---|---|
| VPC | 2 AZs, public + private subnets | Free |
| NAT Gateways | 2 × NAT gateway | ~$0.045/hr each |
| EKS Cluster | Kubernetes 1.32 | ~$0.10/hr |
| Node Group | 2 × t3.small | Free tier 750hr/mo |
| ECR | 3 repos, 5-image lifecycle | 500MB free |
| ALB | 1 internet-facing ALB (via ingress) | ~$0.008/hr |

**Estimated cost:** ~$0.21/hr while running. Destroy when not in use.

---

## Prerequisites

```bash
# Check all tools are installed
aws --version
terraform --version
kubectl version --client
helm version
docker --version
```

Also make sure your AWS CLI is configured:
```bash
aws configure        # enter Access Key, Secret Key, region: ap-south-1
aws sts get-caller-identity   # should print your account ID
```

---

## Deploy (automated)

```bash
chmod +x infra/deploy.sh
./infra/deploy.sh
```

This runs all 6 steps:
1. `terraform apply` — provisions VPC, EKS cluster, ECR repos
2. Updates kubeconfig
3. Builds Docker images and pushes to ECR
4. Patches `ACCOUNT_ID` placeholders in k8s manifests
5. Installs AWS Load Balancer Controller via Helm
6. Applies all k8s manifests in order, seeds inventory, waits for readiness

---

## Deploy (step by step)

If you prefer to run steps manually:

### 1. Terraform
```bash
cd infra/terraform
terraform init
terraform apply
```

Note the outputs:
```bash
terraform output aws_account_id
terraform output ecr_repository_urls
terraform output kubeconfig_command
```

### 2. Update kubeconfig
```bash
aws eks update-kubeconfig --region ap-south-1 --name order-saga
kubectl get nodes    # should show 2 nodes
```

### 3. Build and push images
```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
REGION=ap-south-1

aws ecr get-login-password --region $REGION \
  | docker login --username AWS --password-stdin $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com

# Build each service (--platform linux/amd64 for Mac M1/M2 compatibility)
docker build --platform linux/amd64 -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/order-service:latest ./order-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/order-service:latest

docker build --platform linux/amd64 -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/inventory-service:latest ./inventory-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/inventory-service:latest

docker build --platform linux/amd64 -t $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/payment-service:latest ./payment-service
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/order-saga/payment-service:latest
```

### 4. Patch ACCOUNT_ID in manifests
```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" infra/k8s/04-order-service.yaml
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" infra/k8s/05-inventory-service.yaml
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" infra/k8s/06-payment-service.yaml
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" infra/k8s/07-ingress.yaml
```

### 5. Install AWS Load Balancer Controller
```bash
helm repo add eks https://aws.github.io/eks-charts && helm repo update

helm upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller \
  -n kube-system \
  -f infra/k8s/alb-controller-values.yaml \
  --wait
```

### 6. Apply manifests
```bash
kubectl apply -f infra/k8s/00-namespace.yaml
kubectl apply -f infra/k8s/02-secrets.yaml
kubectl apply -f infra/k8s/01-postgres.yaml
kubectl apply -f infra/k8s/03-kafka.yaml

# Wait for postgres, then seed inventory
kubectl rollout status deployment/postgres -n order-saga
POSTGRES_POD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d inventory -c \
  "INSERT INTO inventory (product_id, product_name, quantity) VALUES
   (1,'Wireless Mouse',10),(2,'Mechanical Keyboard',5),(3,'USB-C Hub',8)
   ON CONFLICT DO NOTHING;"

kubectl apply -f infra/k8s/04-order-service.yaml
kubectl apply -f infra/k8s/05-inventory-service.yaml
kubectl apply -f infra/k8s/06-payment-service.yaml
kubectl apply -f infra/k8s/07-ingress.yaml
```

---

## Test

Get the ALB hostname:
```bash
kubectl get ingress order-saga-ingress -n order-saga
```

Then test the saga paths:
```bash
ALB=<your-alb-hostname>

# Happy path
curl -X POST http://$ALB/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":3,"productName":"USB-C Hub","quantity":1}'

# Out of stock
curl -X POST http://$ALB/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":2,"productName":"Mechanical Keyboard","quantity":999}'

# Payment declined
curl -X POST http://$ALB/orders \
  -H "Content-Type: application/json" \
  -d '{"productId":1,"productName":"FAIL Me","quantity":1}'
```

Check DB state:
```bash
POSTGRES_POD=$(kubectl get pod -n order-saga -l app=postgres -o jsonpath="{.items[0].metadata.name}")

kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d orders     -c "SELECT * FROM orders;"
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d inventory  -c "SELECT * FROM inventory;"
kubectl exec -n order-saga $POSTGRES_POD -- psql -U postgres -d payment_db -c "SELECT * FROM payments;"
```

---

## KubeOpsPilot (local)

After deploy, point KubeOpsPilot at the EKS cluster:

```bash
# kubeconfig is already updated by deploy.sh
kubectl config current-context    # should show EKS ARN

cd /Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot
source .venv/bin/activate
uvicorn server:app --host 127.0.0.1 --port 9091
```

Open http://127.0.0.1:9091 and set namespace to `order-saga`.

---

## Useful kubectl commands

```bash
# Watch all pods
kubectl get pods -n order-saga -w

# Logs
kubectl logs -n order-saga deployment/order-service -f
kubectl logs -n order-saga deployment/kafka -f

# Describe a pod (events, resource usage)
kubectl describe pod -n order-saga -l app=order-service

# Check ALB controller is running
kubectl get pods -n kube-system | grep aws-load-balancer
```

---

## Teardown (avoid unnecessary charges)

```bash
# Delete k8s resources first (removes ALB)
kubectl delete -f infra/k8s/ --ignore-not-found

# Wait ~2 min for ALB to be deprovisioned, then destroy infra
cd infra/terraform
terraform destroy -auto-approve
```

> Always destroy when done. The EKS cluster alone costs ~$0.10/hr even with no workloads.
