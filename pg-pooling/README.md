# Postgres connection pooling — mini demo (Java)

Postgres runs with `max_connections=20` on purpose, so you can see the limit being hit.

```
docker compose up -d                 # Postgres :5433, PgBouncer :6432
mvn -q compile

# 1. Why pool? Cost of connecting vs. querying
mvn -q exec:java -Dexec.mainClass=demo.ConnectionCost

# 2. Monolith: one app, N users sending read requests at the same time
mvn -q exec:java -Dexec.mainClass=demo.SetupData                       # once: 100k products
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="nopool 15"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 15"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="nopool 30" # past the 20-connection limit

# Slow API call while holding a connection (inside vs. outside the transaction)
mvn -q exec:java -Dexec.mainClass=demo.HoldingConnection -Dexec.args="inside 5"
mvn -q exec:java -Dexec.mainClass=demo.HoldingConnection -Dexec.args="outside 5"

# 3. Distributed: 6 replicas, each with its own pool of 5
mvn -q exec:java -Dexec.mainClass=demo.Distributed -Dexec.args=direct
mvn -q exec:java -Dexec.mainClass=demo.Distributed -Dexec.args=bouncer

docker compose down
```

Watch the real connections live while a demo runs: `./live.sh processes` or `./live.sh states`. Each snapshot is also saved to `logs/`.
The video walkthrough is in [script.md](script.md). Or by hand:

```
watch -n0.5 'docker compose exec -T postgres psql -U demo -c \
  "select backend_type, state, count(*) from pg_stat_activity where datname=\x27demo\x27 group by 1,2"'
```

Things to try:
- Change the pool size with a third argument, e.g. `-Dexec.args="pool 15 8"`. See [OBSERVATIONS.md](OBSERVATIONS.md).
- In `docker-compose.yml`, set `DEFAULT_POOL_SIZE` to 3. The bouncer run gets slower, but nothing fails.
