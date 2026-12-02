# Observations: building the production lab with Terraform

What Terraform did while building and changing [the lab](README.md), all measured on 2026-11-22:
- Terraform 1.17.2 with the `kreuzwerker/docker` provider 3.x
- Docker on a 12-core laptop (WSL2)

## Setup
- 11 containers: nginx, 3 apps, 2 workers, Postgres primary and replica, Redis, Kafka, Toxiproxy.
- Plus 1 network and 6 images: **18 resources** in total, defined in about 10 small `.tf` files in [terraform/](terraform/).

## What Terraform is, in one paragraph
You write down **what should exist** (the desired state), not the commands to create it. Terraform compares that with **what exists now**, using its *state file* and by asking Docker. It shows you the difference (`plan`), then makes reality match (`apply`). The same code, run again, changes nothing. A *provider* is the plugin that knows one platform's API. Here that's Docker; in a company it's usually AWS, GCP or Azure, and every command and idea below stays the same.

## Results

| # | Action | What Terraform did | Time |
|---|---|---|---|
| 1 | First `terraform apply` | Created 18 resources, independent ones **in parallel**, dependent ones in order (network → databases → apps → nginx) | 2 min 3 s (mostly pulling images and building the app image) |
| 2 | `terraform plan` with no changes | `No changes. Your infrastructure matches the configuration.` | — |
| 3 | `apply -var="app_instances=5"` | **3 to add, 1 to destroy**: created app-4 and app-5, regenerated the nginx config and replaced nginx | 4.9 s |
| 4 | Deleted `app-2` by hand (`docker rm -f`) | The next `plan` noticed and showed `app[1] will be created`; `apply` recreated it | — |
| 5 | `terraform destroy` | Removed all 18 resources | 6.9 s |
| 6 | `terraform apply` again | Rebuilt the whole lab from code, 18 resources | **6.5 s** |

Every part was checked working after creation and again after the rebuild:
- **Load balancer:** round robin app-1 → app-2 → app-3.
- **Replication:** `pg_stat_replication` shows `streaming / async`, and `pg_is_in_recovery()` is true on the replica.
- **Cache:** the first `/product` read came from the replica, the next from Redis.
- **Purchases:** went through the primary and appeared on the replica.
- **Kafka:** order events reached a worker.

## What the numbers show

1. **`plan` is the safety net.** Before anything changes, you see exactly what will be created, changed or destroyed, *and why*. For the scale-up, the plan showed the nginx config diff (app-4 and app-5 added) and marked the change `# forces replacement`. In a company, this plan is what reviewers approve in a pull request.

2. **Running the same code twice is safe.** With nothing changed, `plan` reported no changes. You can re-run `apply` at any time, and it only does what's missing. Hand-run commands like `docker run ...` don't have this property: running them twice either fails or creates duplicates.

3. **One variable changes the architecture consistently.** `app_instances=5` didn't just add 2 containers. Terraform also **regenerated the load balancer config** from the list of apps (`docker_container.app[*].name` in [nginx.tf](terraform/nginx.tf)). Done by hand, forgetting to update the load balancer is exactly the kind of mistake that happens.

4. **Terraform detects drift, a gap between the code and reality.** A container deleted by hand was spotted on the next `plan` and recreated by `apply`. The code stays the source of truth, which is why teams say "don't click in the console". Terraform only checks when you run it, though: between runs, nothing watches.

5. **The whole environment can be rebuilt from code in seconds.** Destroying and recreating everything took about 13 seconds once the images were downloaded. That's what makes per-developer environments, test environments and disaster recovery practical.

6. **Terraform understands dependencies.** Because `app.tf` references the database containers and `nginx.tf` references the app containers, Terraform built them in the right order and in parallel where possible. In this code, only the replica needed an explicit `depends_on`.

7. **Replacing a resource can cause a short outage.** To scale, Terraform *destroyed nginx first*, then created the new one, so the load balancer was down for about a second. Two containers can't share the name `nginx` or port 8080, so `create_before_destroy` can't fix it here. In the cloud, adding servers to a load balancer is usually an in-place update with no replacement, but **always read `must be replaced` in a plan carefully.**

8. **Terraform manages infrastructure, not data.** After destroy and rebuild, the stock was back to 1,000: every purchase was gone, because the databases had no persistent volumes. In production:
   - Databases are usually managed services (RDS, Cloud SQL) or use persistent volumes.
   - They're protected with `lifecycle { prevent_destroy = true }`, which makes Terraform refuse to delete them.

9. **Watch what `destroy` removes outside your project.** By default the Docker provider also **deletes the images** on destroy. Images like `postgres:17` are shared with other projects on this machine. The first destroy stopped with an error, leaving 1 resource in the state, so the next apply created 17 instead of 18. Setting `keep_locally = true` on every image fixed it, and destroy then removed exactly the 18 resources it created.

10. **Two production lessons came for free:**
    - **Passive health checks:** with app-2 deleted, every request still returned 200, because nginx retried on another instance. After app-2 came back, nginx kept it out of rotation for about 10 seconds: its defaults `max_fails=1 fail_timeout=10s`.
    - **Kafka keys decide partitions:** every order uses the key `product-1`, so all events went to **partition 0** and worker-2 sat idle. More workers don't help if every message has the same key.

11. **Toxiproxy latency applies per round trip.** Adding 1 s of latency to the primary made a purchase take about **2.05 s** instead of 0.006 s, because one purchase makes 2 round trips to the database. Latency added between services multiplies by the number of calls each request makes.

## Production tradeoffs

| Topic | What to know |
|---|---|
| **State file** (`terraform.tfstate`) | Terraform's memory of what it created. It can contain **passwords**: here `db_password` is marked sensitive in output, but stored in plain text in the state. Teams keep state in a shared, locked, encrypted backend (S3 + DynamoDB, Terraform Cloud, GCS), never on a laptop or in git. See [.gitignore](terraform/.gitignore) |
| **Locking** | Two people running `apply` at once can corrupt the state. Remote backends lock it during runs |
| **Replacements** | Some changes destroy and recreate a resource (`must be replaced`). For a database, that means **data loss**. Use `prevent_destroy` and review plans |
| **Drift** | Terraform only notices drift when it runs. Teams run `plan` on a schedule, or restrict console access |
| **Secrets** | Pass them via environment variables or a secret manager (Vault, AWS Secrets Manager), not as defaults in `variables.tf` like this lab does |
| **Scope** | Terraform is good at *creating infrastructure*. Running applications and rolling deploys are usually handled by an orchestrator (Kubernetes, ECS) that Terraform sets up |
| **Terraform vs. docker-compose** | Both are declarative for containers. Terraform adds `plan`, state, drift detection and providers for every cloud and SaaS (DNS, monitoring, IAM), so the same workflow covers the whole company's infrastructure |

## Takeaway
Infrastructure as code means you **review changes before they happen** (`plan`), can **re-run safely**, can **rebuild everything from the code**, and keep **one source of truth** for what exists. Its main risks are replacements that destroy things or data, and a state file that holds secrets.

## Caveats
- Everything runs on one machine, so there are no real network latencies or failures between servers. Toxiproxy is how we'll simulate them.
- No persistent volumes: data is reset whenever the database containers are recreated.
- Passwords are defaults in `variables.tf` for convenience. Not acceptable in production.
- The replica uses asynchronous replication, so it can lag behind the primary. That's intended for the replica-lag episodes.

## Open questions
- If a recreated app gets a **new** IP address, does open-source nginx keep sending traffic to the old one? It resolves names only at startup.
- How long does a rolling replacement of all app containers (`terraform apply` after a code change) interrupt traffic?

## How to reproduce
```bash
cd prod-lab/terraform
terraform init
time terraform apply -auto-approve                      # 1: create everything
terraform plan                                          # 2: no changes
terraform apply -var="app_instances=5"                  # 3: scale up; read the plan first
docker rm -f app-2 && terraform plan -var="app_instances=5"   # 4: drift
time terraform destroy -auto-approve                    # 5
time terraform apply -auto-approve                      # 6: rebuild from code
```
