# Postgres: one PRIMARY (all writes) and one READ REPLICA (a live copy, read-only).
# The replica streams every change from the primary (streaming replication).

resource "docker_image" "postgres" {
  name         = "postgres:17"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image
}

resource "docker_container" "pg_primary" {
  name  = "pg-primary"
  image = docker_image.postgres.image_id

  env = [
    "POSTGRES_USER=lab",
    "POSTGRES_PASSWORD=${var.db_password}",
    "POSTGRES_DB=lab",
  ]

  # Runs once, when the database is created: makes the replication user, the table and its data.
  upload {
    file       = "/docker-entrypoint-initdb.d/01-init.sh"
    executable = true
    content = templatefile("${path.module}/templates/init-primary.sh.tftpl", {
      replication_password = var.replication_password
    })
  }

  ports {
    internal = 5432
    external = 5440 # so you can open psql from your laptop
  }

  networks_advanced {
    name = docker_network.lab.id
  }
}

resource "docker_container" "pg_replica" {
  name  = "pg-replica"
  image = docker_image.postgres.image_id

  env = [
    "PGPASSWORD=${var.replication_password}",
    "PGDATA=/var/lib/postgresql/data",
  ]

  # Instead of creating an empty database, copy the primary (pg_basebackup), then start as a
  # read-only standby that keeps streaming changes. "-R" writes the settings for that.
  entrypoint = ["bash", "-c", <<-EOT
    if [ ! -s "$PGDATA/PG_VERSION" ]; then
      until pg_basebackup -h pg-primary -U replicator -D "$PGDATA" -R -X stream; do
        echo "waiting for the primary..."; sleep 1
      done
    fi
    chown -R postgres:postgres "$PGDATA" && chmod 700 "$PGDATA"
    exec gosu postgres postgres
  EOT
  ]

  ports {
    internal = 5432
    external = 5441
  }

  networks_advanced {
    name = docker_network.lab.id
  }

  # The replica copies from the primary, so the primary must exist first.
  depends_on = [docker_container.pg_primary]
}
