# Toxiproxy: a proxy that sits between the apps and Postgres/Redis.
# Normally it just passes traffic through. Through its API (port 8474) you can add
# "toxics" on command: extra latency, dropped connections, or a full outage.
resource "docker_image" "toxiproxy" {
  name         = "ghcr.io/shopify/toxiproxy:2.12.0"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image
}

resource "docker_container" "toxiproxy" {
  name    = "toxiproxy"
  image   = docker_image.toxiproxy.image_id
  command = ["-host=0.0.0.0", "-config=/config/toxiproxy.json"]

  upload {
    file    = "/config/toxiproxy.json"
    content = file("${path.module}/templates/toxiproxy.json")
  }

  ports {
    internal = 8474
    external = 8474
  }

  networks_advanced {
    name = docker_network.lab.id
  }
}
