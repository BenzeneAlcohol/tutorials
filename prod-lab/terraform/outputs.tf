# Printed after "terraform apply" (and anytime with "terraform output").
output "load_balancer_url" {
  value = "http://localhost:8080"
}

output "app_containers" {
  value = docker_container.app[*].name
}

output "worker_containers" {
  value = docker_container.worker[*].name
}

output "connect_from_laptop" {
  value = {
    postgres_primary = "psql -h localhost -p 5440 -U lab lab"
    postgres_replica = "psql -h localhost -p 5441 -U lab lab"
    redis            = "localhost:6390"
    kafka            = "localhost:9094"
    toxiproxy_api    = "http://localhost:8474/proxies"
  }
}
