# Knobs you can change without editing any other file.
# Example: terraform apply -var="app_instances=5"

variable "app_instances" {
  description = "How many copies of the web app run behind the load balancer"
  type        = number
  default     = 3
}

variable "worker_instances" {
  description = "How many Kafka consumers process the orders"
  type        = number
  default     = 2
}

variable "db_password" {
  description = "Password of the app's database user"
  type        = string
  default     = "lab"
  sensitive   = true # Terraform won't print it in plan/apply output
}

variable "replication_password" {
  description = "Password the replica uses to copy data from the primary"
  type        = string
  default     = "replica"
  sensitive   = true
}
