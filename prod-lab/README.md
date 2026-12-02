# Production lab (built with Terraform)

A small copy of a real production setup, running in Docker on your laptop. The whole thing is described as code in [terraform/](terraform/) and created with one command.

```
                    ┌──────────────┐
   you (curl) ────► │ nginx :8080  │  load balancer: sends each request to ANY app (round robin)
                    └──────┬───────┘
            ┌──────────────┼──────────────┐
         ┌──▼──┐        ┌──▼──┐        ┌──▼──┐
         │app-1│        │app-2│        │app-3│   3 IDENTICAL copies of the same service (app/)
         └──┬──┘        └──┬──┘        └──┬──┘
            └──────────────┼──────────────┘
                           │  every app has the SAME connections:
              ┌────────────┴─────────────┐
              │ writes, reads, cache     │ "order" events
              ▼                          ▼
       ┌─────────────┐              ┌─────────┐      ┌──────────┐
       │  toxiproxy  │ (failure     │  Kafka  │ ───► │ worker-1 │
       └──┬───┬───┬──┘  injection)  │ 3 parts │      │ worker-2 │
          │   │   │                 └─────────┘      └──────────┘
          ▼   ▼   ▼
 ┌──────────┐ ┌──────────┐ ┌───────┐
 │pg-primary│→│pg-replica│ │ Redis │
 │ (writes) │ │ (reads)  │ │(cache)│
 └──────────┘ └──────────┘ └───────┘
   streaming replication
```

| Component | Why it's there | Reach it from your laptop |
|---|---|---|
| nginx | Spreads requests over the app instances | http://localhost:8080 |
| app-1..3 | The web app ([App.java](app/src/main/java/lab/App.java)) | via nginx |
| pg-primary | Handles every write | `psql -h localhost -p 5440 -U lab lab` (password `lab`) |
| pg-replica | Live read-only copy; handles reads | `psql -h localhost -p 5441 -U lab lab` |
| Redis | Cache in front of the replica (5-second TTL) | `localhost:6390` |
| Kafka | Order events, topic `orders`, 3 partitions | `localhost:9094` |
| worker-1..2 | Consume order events ([Worker.java](app/src/main/java/lab/Worker.java)) | `docker logs -f worker-1` |
| Toxiproxy | Sits between the apps and Postgres/Redis, so failures can be injected | http://localhost:8474/proxies |

## The app's endpoints
```bash
curl localhost:8080/            # which instance answered
curl localhost:8080/product     # stock: from Redis, or from the replica on a cache miss
curl -X POST localhost:8080/buy # buy one: primary → clear cache → Kafka event → a worker logs it
```

## Run it
Requires Docker and Terraform (installed in `~/.local/bin`).
```bash
cd prod-lab/terraform
terraform init       # once: downloads the Docker provider plugin
terraform plan       # preview what will be created / changed / destroyed
terraform apply      # create or update everything (first run ~2 min, later ~7 s)
terraform destroy    # remove everything
```

Change the setup with variables, without editing any file:
```bash
terraform apply -var="app_instances=5"      # 5 app containers; nginx config regenerated
terraform apply -var="worker_instances=3"
```

## How the Terraform code is organised
| File | What it defines |
|---|---|
| [versions.tf](terraform/versions.tf) | Terraform version and the Docker provider (plugin) |
| [variables.tf](terraform/variables.tf) | The knobs: instance counts, passwords |
| [network.tf](terraform/network.tf) | The private network all containers share |
| [postgres.tf](terraform/postgres.tf) | Primary + replica, including the replication setup |
| [redis.tf](terraform/redis.tf), [kafka.tf](terraform/kafka.tf), [toxiproxy.tf](terraform/toxiproxy.tf) | One component each |
| [app.tf](terraform/app.tf) | Builds the app image, runs N apps and M workers (`count`) |
| [nginx.tf](terraform/nginx.tf) | Load balancer; config generated from the list of apps |
| [outputs.tf](terraform/outputs.tf) | What `terraform output` prints |
| [templates/](terraform/templates/) | Config files Terraform fills in and copies into containers |

What Terraform does here, and what was observed while building it: [OBSERVATIONS.md](OBSERVATIONS.md).

## Inject a failure (Toxiproxy)
```bash
# Add 1 second of latency to every response from the primary
curl -s -X POST localhost:8474/proxies/pg-primary/toxics \
     -d '{"name":"slow","type":"latency","attributes":{"latency":1000}}'
curl -X POST localhost:8080/buy                          # now takes ~2 s (measured: 1 s per round trip to the primary)
curl -s -X DELETE localhost:8474/proxies/pg-primary/toxics/slow
```
