variable "repositories" {
  description = "List of ECR repository names to create"
  type        = list(string)
}

variable "cluster_name" {
  description = "Cluster name used for tagging"
  type        = string
}
