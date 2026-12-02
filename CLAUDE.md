# Tutorials: learning distributed systems, databases and queues by experiment

Each tutorial is a small, runnable project that investigates one question with real measurements. It becomes a post in `blog/`.

## Goal: understand the concept well enough to use it in production

- **The purpose is understanding, not completeness.** Make the concept clear and show the tradeoffs that matter in production: what to configure, what goes wrong, how to notice it, and what it costs.
- **A few experiments, explored deeply.** Pick 3–5 that each show one clear, surprising result. Don't test every edge case or sweep large ranges. Use the smallest load that shows the behaviour; go higher only to find where the system saturates.
- **Keep the code small and readable.** Leave out retries, configuration frameworks, logging setup and error handling unless the experiment needs them. If the post is about a mechanism (such as a lease, retry or idempotency key), implement it correctly.
- **Each post answers one main question.** There's no target length. If it needs a second main question, split it.

## How every tutorial is built

- **One folder per tutorial** (for example `pg-pooling/`), each self-contained.
- **Java 21 + Maven.** Infrastructure (Postgres, Redis, Kafka, ...) runs in Docker via `docker-compose.yml`. Ports must not clash with other tutorials. Ports in use: `pg-pooling` 5433 (Postgres) and 6432 (PgBouncer); `pg-concurrency` 5434; `cron-every-server` 5435; `rate-limiter` 6380 (Redis) and 8081–8085 (app servers); `stale-cache` 5436 (Postgres) and 6381 (Redis); `pg-cdc` 5437 (Postgres with `wal_level=logical`); `pg-queue` 5438; `shipping-1-monolith` 5442 (Postgres), 8111 (app) and 8119 (fake warehouse); `blog` 4321 (Astro dev/preview; see `blog/README.md`, needs `~/.local/opt/node22`); `prod-lab` (not used any more, but its ports may still be taken) 8080, 5440/5441, 6390, 9094, 8474.
- **Simple, readable code, so the reader can focus on the concept:** plain classes, records for immutable data, `for` loops, `if/else`, `ArrayList`, `try/catch/finally`, and threads that extend `Thread`. No lambdas, streams, method references, `var` or clever tricks. Comment *why*, in plain words.
- **Show the problem, then the fix.** Each demo takes a mode argument (for example `nopool` / `pool`) so you can run both and compare.
- **Measure, don't claim.** Print only the few metrics that make the point, from this set: total time, requests per second, average / p95 / p99 / worst latency, failures with an example error, queue age, replication or consumer lag, wait events, event timelines, and counts taken from the system itself (for example `pg_stat_database`). Run each case at least three times and report the range. Don't claim a difference if the ranges overlap or it's within about 15%.
- **Run every demo before writing it up**, and report what actually happened, even when it contradicts what was expected.
- **Write it up.** Each tutorial gets a `README.md` with how to run it, raw output saved in `results/`, and an `OBSERVATIONS.md`. This is the evidence file behind the post, and contains:
  - the setup
  - the predictions made before running
  - the results tables
  - numbered observations explaining *why*
  - a table linking each key claim to its code, saved output or source
  - the production tradeoffs: what to configure, what can go wrong, what to monitor
  - the practical takeaway
  - caveats
  - open questions
  - the commands to reproduce

## Audience and blog format (all new posts)

Posts are for **SDE2 and SDE3 engineers at FAANG-size companies**. Assume they know SQL, transactions and HTTP, but not database, cache or broker internals. Skip beginner definitions and explain the internals properly.

Use these posts in `blog/src/content/posts/` as references for voice and flow, **not formatting or facts**: `capture-data-change-using-postgres-wal.mdx`, `lost-updates-and-hot-rows.mdx`, `postgres-connection-pooling.mdx` and `stale-cache-after-update.mdx`. New posts should go deeper.

Write in a natural, narrative voice, using connected paragraphs and little bold text. Explain what was built and why before giving results. Never invent my experiences or reactions; ask me for them.

Follow these steps, adapting them to the topic:

1. **Question:** the real problem, and why the answer isn't obvious.
2. **Setup and why this tech:** the architecture, versions, important settings, and why teams use the technology.
3. **Normal behaviour:** show the simplest version working, usually on one server.
4. **Failure:** trigger it, ideally with one command, and show what happens step by step. If useful, show why the obvious fix falls short. Add instances or services only when they introduce a new problem.
5. **Diagnosis:** follow the metrics, logs or queries an on-call engineer would use to find the cause.
6. **Fix and its cost:** test the fix, then cover its tradeoffs, what it doesn't solve, how real systems handle the problem, and when to choose another design.

End with caveats and takeaways.

## Depth

- **Define correctness first:** state what must always be true and which failures are in scope.
- **Predict, then measure:** record the expected result and why before running the experiment. Investigate any mismatch.
- **Go below the API:** explain what the database, broker, protocol or OS is doing.
- **Isolate the cause:** change one thing at a time. If the cause isn't isolated, call it a hypothesis.
- **Try to break the fix:** test it against at least one other relevant failure.
- **Explain what changes at scale:** cover the likely bottleneck and when another design makes sense. Label unmeasured numbers as estimates.

## Accuracy

- **Support every technical claim.** If the demo can show a behaviour, back it with code and results. For internals and other companies' systems, use primary sources: official docs, source code, papers or the company's own engineering posts. Match docs and source code to the version tested. Label inferences, and leave out anything unsupported.
- **Don't generalise from one demo.** State the conditions. Use "always", "never" or "any" only when a source supports it.
- **Match the code that ran.** Label simplified snippets as simplified or pseudocode, without a source filename.
- **Check results independently.** Use evidence outside the code being tested, such as database state or a fake provider's own records.
- **Describe the load.** Say whether clients wait for each response (closed loop) or requests arrive on a schedule (open loop). For claims about latency or backlog under independent traffic, use open loop and measure latency from each request's scheduled send time.
- **Check before publishing.** Rerun the README from a clean setup and compare the results with the post. Explain any mismatch, and update the post if needed. Then give each post to its own reviewer subagent. It must list every technical claim, including those in the intro, summary, code snippets and text describing the code. It must mark each one as supported, contradicted or unsupported, with evidence. Verify its findings before changing the post.

## Standalone, lightweight apps (every tutorial, including sections 3–8)

**Every topic is its own new folder with its own small Java apps.** Don't build on `prod-lab/`: it's an earlier experiment, left as it is and no longer used. The goal is the smallest setup that shows the concept, not a realistic deployment.

- **"Multiple servers" = several copies of one small Java program on different ports**, each a separate process, started with a small `servers.sh start <count> <mode>` script. No containers for the app itself.
- **The client acts as the load balancer:** it sends request *i* to server *i mod N* (round robin), with a comment saying so. No nginx.
- **No frameworks:** the JDK's built-in `HttpServer` and `HttpClient`, plus only the client library the dependency needs (for example Jedis or the Postgres driver).
- **Docker only for the one or two dependencies the topic needs** (for example just Redis), in a small `docker-compose.yml`.
- **Trigger failures with the simplest tool that works:** `docker compose stop <service>`, a `Thread.sleep`, or a mode argument. Use `kill -9` for process crashes and `kill -STOP`/`-CONT` for freezes, on a separate process; an exception or closed connection isn't a substitute for either. Reach for Toxiproxy only if nothing simpler shows the point.
- **Example:** [rate-limiter/](rate-limiter/) has `Server.java` (about 150 lines), `Client.java` (about 90 lines), `servers.sh` and Redis in Docker.

## Roadmap

Recommended order: top to bottom. ⭐ = top picks for an SDE2/SDE3 audience: most likely to have happened at their company, and each produces a strong demo.

### 1. Connection pooling
- [x] **Pool vs. no pool, and pool sizing** (`pg-pooling/`): cost of connecting, `max_connections`, Little's Law, why a bigger pool isn't faster.
- [x] **Slow API call while holding a connection** (`pg-pooling/HoldingConnection.java`): a 50 ms "HTTP call" made while holding a DB connection collapses throughput, and a bigger pool *looks* like the fix. The real fix is releasing the connection before the call.
- [ ] **Connection leak:** a forgotten `conn.close()` works fine at first, then every request hangs and times out. Use HikariCP's leak detection to find the line.

### 2. Database concurrency (needs only Postgres)
- [x] **Lost update** (`pg-concurrency/StockDemo.java`, `two-instances.sh`): 100 threads read a balance, subtract 1 and write it back, and the final balance is silently wrong. Fixes: `SET x = x - 1`, `SELECT ... FOR UPDATE`, a version column (optimistic locking), `SERIALIZABLE` with retries.
- [ ] **Deadlock:** transfers A→B and B→A at the same time make Postgres kill one transaction. Fix: always lock rows in the same order.
- [x] **Hot row** (`pg-concurrency/HotWrites.java`): 50 workers decrementing one product's stock. Throughput stays at roughly one row's worth, however many connections you add.
- [ ] **Long transaction:** a session left `idle in transaction` stops vacuum from cleaning up, so the table bloats and queries slow down. Find it in `pg_stat_activity`.

### 3. Load balancer and app servers
- [x] ⭐ **Rate limiter in memory** (`rate-limiter/`): protect the API with 100 requests/min per user. With 3 servers each counting on its own, the real limit is 300; autoscale to 10 and it's 1,000. Fix: one shared counter in Redis (atomic `INCR` with an expiry).
- [x] ⭐ **Cron job on every server** (`cron-every-server/`): a daily "send invoices" job inside the app (`@Scheduled`) runs on all 3 instances, so customers get 3 emails. Fix: a DB lock or ShedLock, leader election, or one separate scheduler.
- [ ] ⭐ **Health check that checks the database:** the load balancer removes unhealthy servers. A 5-second DB blip makes *every* app fail its health check at once, the LB removes them all, and you have a full outage. Fix: keep dependencies out of liveness checks; separate liveness (is the process alive?) from readiness.
- [ ] **Sessions stored in app memory:** scale out to 3 servers. A user logs in on app-1, the next request lands on app-2, and they're logged out at random. Fix: a shared session store (Redis) or stateless tokens; show why sticky sessions only hide the problem.
- [ ] **Deploy drops requests:** rolling deploys are meant to avoid downtime, but stopping a container kills in-flight requests, so users get 502s on every deploy. Fix: graceful shutdown (stop accepting, finish in-flight work, then exit) plus readiness checks.

### 4. Caching
- [x] ⭐ **Stale cache after an update** (`stale-cache/`): cache-aside in Redis takes load off the DB, but every way of handling the cache on a write can leave it stale. A write path that skips the cache stays stale until the TTL ends (forever without one). Under concurrent traffic, deleting before the DB update was stale in 20 of 20 rounds; deleting after it in 15–17, because a slow reader writes the old value back *after* the delete; updating the cache in 1–5, because two writers finish out of order (and forever without a TTL). A delayed second delete brought it to 0. Updating the cache also served twice the reads of deleting, so update vs. delete is a tradeoff (idempotent, self-healing deletes vs. no misses), not a rule. Fix: write the DB, then delete, delete again after the slowest read, always set a TTL. Versioned writes and CDC invalidation are described but not yet measured.
- [ ] **Cache stampede:** a popular key expires and 100 requests hit the database at the same moment. Fix: a per-key lock or early refresh.
- [ ] **Each server caches config locally:** an in-process cache is faster than Redis, but when an admin changes a setting only 1 of 3 servers sees it, so behaviour depends on which server you hit. Fix: a short TTL, or invalidation via Redis pub/sub.
- [ ] **Redis goes down:** every request falls through to Postgres, which can't handle the full load, so both go down. Fix: treat the cache as optional, with timeouts on cache calls, a circuit breaker and a limit on DB fallback.

### 5. Queues and messaging
- [x] **Postgres as a job queue** (`pg-queue/QueueDemo.java`): 10 workers, 200 jobs. With no lock, every run sent 62–182 duplicate emails while the `jobs` table showed all 200 done. `FOR UPDATE` was correct, but 10 workers ran like 1: 9 of 10 waited on a lock, 44 jobs/s, and 3–5 workers never got a job. `FOR UPDATE SKIP LOCKED` was correct and about 9× faster (around 390 jobs/s, 20 jobs per worker).
- [x] ⭐ **Poison message** (`pg-queue/PoisonDemo.java`): one job with payload `ORD-3` crashes the worker. Even with `SKIP LOCKED` and 3 workers, it stopped the whole queue (3 of 99 jobs done in 15 s, 45 crashes), because each crash rolls back and puts it straight back at the front. Counting attempts inside the job's transaction doesn't help: the crash rolls the counter back too (attempts was still 0 after 45 crashes). Fix: count the attempt when the job is claimed, in its own commit, with a lease; after 3 attempts move it to a dead letter queue and alert (all good jobs done in 2.2 s). Retrying immediately hides the problem: the queue drains, but the bad job fails about 280 times a second, forever.
- [ ] **At-least-once delivery:** a worker crashes after doing the work but before acknowledging it, so the email is sent twice. Fix: an idempotency key enforced by a unique constraint.
- [ ] **Dual write and the outbox pattern:** save an order, publish an event, and crash in between, leaving the two inconsistent. Fix: an outbox table written in the same transaction. Needs RabbitMQ or Kafka.
- [ ] **Backpressure:** a producer 3× faster than its consumers makes the queue, latency and memory grow without limit. Fix: bounded queues and rejecting excess work.
- [ ] **Kafka partitions:** 3 partitions and 5 consumers leaves 2 consumers idle, and ordering holds only within a partition. Shows how the partition key decides ordering. Needs Kafka.
- [ ] **Kafka rebalance storm:** a consumer group spreads work over workers. One slow batch exceeds `max.poll.interval.ms`, the consumer is kicked out, a rebalance pauses *all* consumers and the batch is reprocessed, again and again. Fix: smaller batches, processing separated from polling, tuned timeouts.
- [ ] **Retries break ordering:** a retry queue for failed messages lets "order cancelled" be processed before "order created". Fix: partition by order id and retry in place, or check a version number.
- [ ] **Lag nobody noticed:** workers keep up most of the day, then a spike causes 2 hours of lag and emails arrive late. Adding workers beyond the partition count does nothing. Fix: alert on consumer lag; size partitions up front.

### 6. Data consistency across services
- [ ] ⭐ **Retry causes a double charge:** the client retries after a timeout, but the first request had actually succeeded and only the response was lost, so the customer is charged twice. Fix: an `Idempotency-Key` header stored together with the result (the way Stripe does it).
- [ ] **Saga with partial failure:** order, inventory and payment are separate services, so there's no single DB transaction. Stock is reserved, the payment fails, and the stock stays reserved forever. Fix: a saga with compensating steps (release the stock); orchestration vs. choreography.
- [ ] **Read replica lag:** write to the primary, read from the replica, and your own change is missing. Covers fixes for read-your-own-writes. Needs a primary and a replica.
- [ ] **Clock skew:** servers stamp events with their own clock and "last write wins". One clock is 3 s behind, so newer updates are discarded as "older". Fix: database-generated versions or sequence numbers; never order events across servers by wall-clock time.
- [ ] **Distributed lock gone wrong:** a lock with a timeout plus a long pause (like a GC pause) gives two holders at once. Fix: fencing tokens.

### 7. Database operations on a live system (Postgres only, easy to demo)
- [ ] ⭐ **Migration lock pile-up:** a routine `ALTER TABLE` during business hours waits behind one long `SELECT`, and **every new query queues behind the `ALTER`**. A 1-second migration causes a full outage. Fix: `SET lock_timeout = '2s'` and retry.
- [ ] **Index creation blocks writes:** adding an index to fix a slow query; `CREATE INDEX` on a big table blocks all inserts and updates for minutes. Fix: `CREATE INDEX CONCURRENTLY` (and its caveats).
- [ ] **Column rename during a rolling deploy:** old and new app versions run at the same time. New code renames a column and the old instances still running start throwing errors. Fix: expand/contract migration (add the new column, write to both, migrate, then remove the old one).

### 8. Resilience and observability
- [ ] ⭐ **No timeout configured:** many HTTP clients wait forever by default. The dependency hangs, every thread waits, and the service is dead without a single error logged. Fix: connect and read timeouts on every call; pass deadlines along. Use Toxiproxy.
- [ ] **Retry storm:** a brief slowdown plus immediate retries from 50 clients turns into an outage. Fix: exponential backoff with jitter.
- [ ] **Circuit breaker and bulkhead:** a slow downstream service ties up every thread, so unrelated endpoints die too. Fail fast with a circuit breaker and isolate dependencies with a bulkhead.
- [ ] **Overload and load shedding:** the server accepts every request; under overload the queue grows, every request times out *after* doing the work, and useful throughput drops to 0. Fix: reject early with 503, bounded queues.
- [ ] **Finding the slow service:** a request passes through 3 services, p99 latency jumps and every team says "not us". Fix: distributed tracing (OpenTelemetry + Jaeger) showing the request's timeline.

When a tutorial is finished, tick it off here.

## Personal instructions and memory (copies for cloud sessions)

Cloud sessions can't see `~/.claude/CLAUDE.md` or local memory, so copies live in `personal/`.
@personal/CLAUDE.md
@personal/memory/MEMORY.md
In a cloud session, save new memories in `personal/memory/` and commit them.
