#!/usr/bin/env bash
# =============================================================================
# deploy.sh — full deploy of order-saga to EKS
#
# Usage:
#   chmod +x infra/deploy.sh
#   ./infra/deploy.sh
#
# Prerequisites:
#   - aws cli configured (aws configure)
#   - terraform installed
#   - kubectl installed
#   - helm installed
#   - docker installed and running
# =============================================================================

set -euo pipefail

REGION="ap-south-1"
CLUSTER_NAME="order-saga"
NAMESPACE="order-saga"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

echo ""
echo "============================================="
echo " Order Saga — EKS Deploy"
echo "============================================="
echo ""

# ── Step 1: Terraform — provision VPC, EKS, ECR ──────────────────────────────
echo "[1/6] Running Terraform..."
cd "$SCRIPT_DIR/terraform"
terraform init
terraform apply -auto-approve

# Grab outputs
ACCOUNT_ID=$(terraform output -raw aws_account_id)
ECR_ORDER=$(terraform output -json ecr_repository_urls | python3 -c "import sys,json; print(json.load(sys.stdin)['order-service'])")
ECR_INVENTORY=$(terraform output -json ecr_repository_urls | python3 -c "import sys,json; print(json.load(sys.stdin)['inventory-service'])")
ECR_PAYMENT=$(terraform output -json ecr_repository_urls | python3 -c "import sys,json; print(json.load(sys.stdin)['payment-service'])")

echo "  Account ID : $ACCOUNT_ID"
echo "  ECR order  : $ECR_ORDER"
echo ""

# ── Step 2: Update kubeconfig ─────────────────────────────────────────────────
echo "[2/6] Updating kubeconfig..."
aws eks update-kubeconfig --region "$REGION" --name "$CLUSTER_NAME"
kubectl config current-context

# ── Step 3: Build and push Docker images ─────────────────────────────────────
echo "[3/6] Logging in to ECR..."
aws ecr get-login-password --region "$REGION" \
  | docker login --username AWS --password-stdin "$ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com"

echo "  Building order-service..."
cd "$PROJECT_ROOT/order-service"
docker build --platform linux/amd64 -t "$ECR_ORDER:latest" .
docker push "$ECR_ORDER:latest"

echo "  Building inventory-service..."
cd "$PROJECT_ROOT/inventory-service"
docker build --platform linux/amd64 -t "$ECR_INVENTORY:latest" .
docker push "$ECR_INVENTORY:latest"

echo "  Building payment-service..."
cd "$PROJECT_ROOT/payment-service"
docker build --platform linux/amd64 -t "$ECR_PAYMENT:latest" .
docker push "$ECR_PAYMENT:latest"

# ── Step 4: Patch image placeholders in k8s manifests ────────────────────────
echo "[4/6] Patching ACCOUNT_ID in k8s manifests..."
K8S_DIR="$SCRIPT_DIR/k8s"

# Replace ACCOUNT_ID placeholder with real account id (in a temp copy)
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" "$K8S_DIR/04-order-service.yaml"
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" "$K8S_DIR/05-inventory-service.yaml"
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" "$K8S_DIR/06-payment-service.yaml"
sed -i.bak "s/ACCOUNT_ID/$ACCOUNT_ID/g" "$K8S_DIR/07-ingress.yaml"

# ── Step 5: Install AWS Load Balancer Controller via Helm ─────────────────────
echo "[5/6] Installing AWS Load Balancer Controller..."
helm repo add eks https://aws.github.io/eks-charts 2>/dev/null || true
helm repo update

# Apply the ServiceAccount first (it has the IRSA annotation)
kubectl apply -f "$K8S_DIR/07-ingress.yaml" --dry-run=client -o yaml \
  | grep -A5 "kind: ServiceAccount" || true
kubectl apply -f - <<EOF
apiVersion: v1
kind: ServiceAccount
metadata:
  name: aws-load-balancer-controller
  namespace: kube-system
  annotations:
    eks.amazonaws.com/role-arn: arn:aws:iam::${ACCOUNT_ID}:role/${CLUSTER_NAME}-alb-controller-role
EOF

helm upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller \
  -n kube-system \
  -f "$K8S_DIR/alb-controller-values.yaml" \
  --wait --timeout 3m

# ── Step 6: Apply Kubernetes manifests ───────────────────────────────────────
echo "[6/6] Applying Kubernetes manifests..."
kubectl apply -f "$K8S_DIR/00-namespace.yaml"
kubectl apply -f "$K8S_DIR/02-secrets.yaml"
kubectl apply -f "$K8S_DIR/01-postgres.yaml"
kubectl apply -f "$K8S_DIR/03-kafka.yaml"

echo "  Waiting for postgres to be ready..."
kubectl rollout status deployment/postgres -n "$NAMESPACE" --timeout=120s

echo "  Waiting for kafka to be ready..."
kubectl rollout status deployment/kafka -n "$NAMESPACE" --timeout=180s

echo "  Seeding inventory..."
POSTGRES_POD=$(kubectl get pod -n "$NAMESPACE" -l app=postgres -o jsonpath="{.items[0].metadata.name}")
kubectl exec -n "$NAMESPACE" "$POSTGRES_POD" -- psql -U postgres -d inventory -c \
  "INSERT INTO inventory (product_id, product_name, quantity) VALUES
   (1, 'Wireless Mouse', 10),
   (2, 'Mechanical Keyboard', 5),
   (3, 'USB-C Hub', 8)
   ON CONFLICT DO NOTHING;"

kubectl apply -f "$K8S_DIR/04-order-service.yaml"
kubectl apply -f "$K8S_DIR/05-inventory-service.yaml"
kubectl apply -f "$K8S_DIR/06-payment-service.yaml"
kubectl apply -f "$K8S_DIR/07-ingress.yaml"

echo ""
echo "  Waiting for services to be ready..."
kubectl rollout status deployment/order-service    -n "$NAMESPACE" --timeout=180s
kubectl rollout status deployment/inventory-service -n "$NAMESPACE" --timeout=180s
kubectl rollout status deployment/payment-service   -n "$NAMESPACE" --timeout=180s

# ── Done — print the ALB endpoint ────────────────────────────────────────────
echo ""
echo "============================================="
echo " Deploy complete!"
echo "============================================="
echo ""
echo "Waiting for ALB DNS to be assigned (may take ~2 min)..."
sleep 30

ALB_HOST=$(kubectl get ingress order-saga-ingress -n "$NAMESPACE" \
  -o jsonpath="{.status.loadBalancer.ingress[0].hostname}" 2>/dev/null || echo "pending...")

echo ""
echo "ALB endpoint : $ALB_HOST"
echo ""
echo "Test with:"
echo "  curl -X POST http://$ALB_HOST/orders \\"
echo "    -H 'Content-Type: application/json' \\"
echo "    -d '{\"productId\":3,\"productName\":\"USB-C Hub\",\"quantity\":1}'"
echo ""
echo "KubeOpsPilot (run locally):"
echo "  cd /Users/Krishna.Vulchi/Documents/GitHub/devops-rcaagent-demo/kubeopspilot"
echo "  source .venv/bin/activate"
echo "  uvicorn server:app --host 127.0.0.1 --port 9091"
echo "  # Open http://127.0.0.1:9091 — set namespace to: $NAMESPACE"
echo ""
