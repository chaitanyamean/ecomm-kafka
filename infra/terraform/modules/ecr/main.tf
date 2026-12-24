data "aws_caller_identity" "current" {}

# ── ECR repositories — one per service ───────────────────────────────────────
resource "aws_ecr_repository" "services" {
  for_each = toset(var.repositories)

  name                 = "${var.cluster_name}/${each.value}"
  image_tag_mutability = "MUTABLE" # allows overwriting :latest tag during development

  image_scanning_configuration {
    scan_on_push = true # free basic scanning, catches known CVEs
  }

  tags = {
    Name    = each.value
    Cluster = var.cluster_name
  }
}

# ── Lifecycle policy — keep only last 5 images to save storage ───────────────
resource "aws_ecr_lifecycle_policy" "services" {
  for_each   = aws_ecr_repository.services
  repository = each.value.name

  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "Keep last 5 images"
      selection = {
        tagStatus   = "any"
        countType   = "imageCountMoreThan"
        countNumber = 5
      }
      action = { type = "expire" }
    }]
  })
}
