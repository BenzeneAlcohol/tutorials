# The web app and the workers. Both use the same image, built from ../app.

resource "docker_image" "app" {
  name         = "prod-lab-app:latest"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image

  build {
    context = "${path.module}/../app"
  }

  # Rebuild the image whenever the app's code, pom.xml or Dockerfile changes.
  triggers = {
    code = sha1(join("", [
      for f in concat(tolist(fileset("${path.module}/../app", "src/**")), ["pom.xml", "Dockerfile"]) :
      filesha1("${path.module}/../app/${f}")
    ]))
  }
}

# "count" makes N identical containers: app-1, app-2, app-3 ...
resource "docker_container" "app" {
  count   = var.app_instances
  name    = "app-${count.index + 1}"
  image   = docker_image.app.image_id
  restart = "unless-stopped" # if it starts before Postgres is ready, Docker simply restarts it

  env = [
    "INSTANCE_NAME=app-${count.index + 1}",
    # The apps talk to Postgres and Redis THROUGH toxiproxy, so failures can be injected later.
    "DB_PRIMARY_URL=jdbc:postgresql://toxiproxy:15432/lab",
    "DB_REPLICA_URL=jdbc:postgresql://toxiproxy:15433/lab",
    "DB_USER=lab",
    "DB_PASSWORD=${var.db_password}",
    "REDIS_HOST=toxiproxy",
    "REDIS_PORT=16379",
    "KAFKA_BOOTSTRAP=kafka:9092",
  ]

  networks_advanced {
    name = docker_network.lab.id
  }

  depends_on = [
    docker_container.toxiproxy,
    docker_container.pg_primary,
    docker_container.pg_replica,
    docker_container.redis,
    docker_container.kafka,
  ]
}

resource "docker_container" "worker" {
  count   = var.worker_instances
  name    = "worker-${count.index + 1}"
  image   = docker_image.app.image_id
  command = ["java", "-cp", "/app.jar", "lab.Worker"]
  restart = "unless-stopped"

  env = [
    "INSTANCE_NAME=worker-${count.index + 1}",
    "KAFKA_BOOTSTRAP=kafka:9092",
  ]

  networks_advanced {
    name = docker_network.lab.id
  }

  depends_on = [docker_container.kafka]
}
