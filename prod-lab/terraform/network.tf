# One private network for every container. Inside it, containers reach each other by name
# (for example "pg-primary:5432"), like servers in the same VPC in the cloud.
resource "docker_network" "lab" {
  name = "prod-lab"
}
