output "repository_urls" {
  description = "Map of service name to ECR repository URL"
  value = {
    for name, repo in aws_ecr_repository.services : name => repo.repository_url
  }
}

output "aws_account_id" {
  description = "AWS account ID (used to construct ECR login command)"
  value       = data.aws_caller_identity.current.account_id
}
