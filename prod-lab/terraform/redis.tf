# Redis: an in-memory store, used here as a cache in front of the database.
resource "docker_image" "redis" {
  name         = "redis:7.4"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image
}

resource "docker_container" "redis" {
  name  = "redis"
  image = docker_image.redis.image_id

  ports {
    internal = 6379
    external = 6390
  }

  networks_advanced {
    name = docker_network.lab.id
  }
}
