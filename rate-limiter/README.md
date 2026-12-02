# Rate limiter across multiple servers

A rate limiter ("10 requests per minute per user") that works on one server and silently breaks on three. Then the fix, and the next two bugs hiding in the fix.

```
   Client  (sends requests round robin, like a load balancer)
     │
     ├──► Server :8081 ─┐
     ├──► Server :8082 ─┼──► Redis :6380   (only used in the redis modes)
     └──► Server :8083 ─┘
```

- [Server.java](src/main/java/demo/Server.java): one app server. `GET /api?user=alice` returns 200 or 429. The limiter mode is a startup argument.
- [Client.java](src/main/java/demo/Client.java): sends requests for one (new) user, spread over the servers in turn.
- [servers.sh](servers.sh): starts N copies of the server as separate Java processes (ports 8081, 8082, ...).

## Run it

```bash
docker compose up -d                        # Redis on 6380
run() { mvn -q exec:java -Dexec.mainClass=demo.Client -Dexec.args="$1"; }

# 1. One server, memory counter: works
./servers.sh start 1 memory && run "1 15 one-by-one"

# 2. Three servers, memory counter: limit becomes 30. Five servers: 50
./servers.sh start 3 memory && run "3 30 one-by-one"
./servers.sh start 5 memory && run "5 60 one-by-one"

# 3. Shared counter in Redis, but read-then-write: correct one by one, broken under concurrency
./servers.sh start 3 redis-naive && run "3 30 one-by-one"
./servers.sh start 3 redis-naive && run "3 30 together"

# 4. Atomic INCR: exactly 10, even all at once
./servers.sh start 3 redis && run "3 30 together"

# 5. Redis goes down: fail open (FAIL_OPEN = true in Server.java) or fail closed (false)
./servers.sh start 3 redis && docker compose stop redis && run "3 30 one-by-one"
docker compose start redis

./servers.sh stop
docker compose down
```

Server logs: `target/server-8081.log` and so on. Look at the counters in Redis:
```bash
docker compose exec redis redis-cli --scan --pattern 'ratelimit:*'
docker compose exec redis redis-cli GET <key>
docker compose exec redis redis-cli TTL <key>
```

Results and explanations: [OBSERVATIONS.md](OBSERVATIONS.md).
