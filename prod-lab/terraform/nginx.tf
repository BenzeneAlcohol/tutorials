# nginx: the load balancer. It spreads requests over all app containers (round robin).
# Its config is GENERATED from the list of app containers, so when you change
# app_instances, Terraform rewrites the config and replaces nginx automatically.
resource "docker_image" "nginx" {
  name         = "nginx:1.27-alpine"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image
}

resource "docker_container" "nginx" {
  name  = "nginx"
  image = docker_image.nginx.image_id

  upload {
    file = "/etc/nginx/nginx.conf"
    content = templatefile("${path.module}/templates/nginx.conf.tftpl", {
      app_names = docker_container.app[*].name
    })
  }

  ports {
    internal = 80
    external = 8080
  }

  networks_advanced {
    name = docker_network.lab.id
  }
}
