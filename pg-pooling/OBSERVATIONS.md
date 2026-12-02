# Observations: Postgres connection pooling in a monolith

These are the results of running [Monolith.java](src/main/java/demo/Monolith.java) on 2026-11-19, comparing **no pool** with a **pool of 5 connections** under read traffic.

## Setup

| | |
|---|---|
| Database | Postgres 17 in Docker on the same machine (WSL2), `max_connections = 20` |
| Data | `products` table, 100,000 rows, 50 categories, index on `category` ([SetupData.java](src/main/java/demo/SetupData.java)) |
| App | Java 21, pgjdbc 42.7.5, HikariCP 6.2.1 |
| Request | `SELECT id, name, price FROM products WHERE category = ? ORDER BY price DESC LIMIT 10` with a random category |
| Load | N users (threads) at the same time, each sending 200 requests one after another |

How each mode gets a connection:
- **No pool:** each request opens a brand-new connection (`DriverManager.getConnection`) and closes it afterwards.
- **Pool:** each request borrows one of 5 already-open connections (`pool.getConnection()`) and hands it back afterwards. If all 5 are busy, the request waits.

What was measured for each request ([SimulatedUser.java](src/main/java/demo/SimulatedUser.java)):
- the time to get a connection
- the time to run the query
- the time for the whole request

The number of connections opened comes from Postgres itself (`pg_stat_database.sessions`, read before and after the test).

## Results

### 15 users × 200 requests = 3,000 reads

| Metric | No pool | Pool of 5 | Difference |
|---|---|---|---|
| Total time for the test | 4.19 s | **0.76 s** | 5.5× faster |
| Throughput | 715 req/s | **3,942 req/s** | 5.5× more |
| Average request time | 20.7 ms | **3.3 ms** | 6× faster |
| Slowest 5% of requests (p95) | 32.9 ms | **10.3 ms** | 3× faster |
| Time to get a connection (avg) | 15.4 ms | 2.1 ms | |
| Time running the SELECT (avg) | 5.2 ms | **1.2 ms** | 4× faster |
| Share of request time spent getting a connection | 75% | 64% (waiting in line, not connecting) | |
| New connections Postgres opened | **3,000** | **5** | |
| Failed requests | 0 | 0 | |

A second run gave nearly the same numbers: 4.35 s against 0.78 s, and 689 against 3,829 req/s.

### 30 users × 200 requests = 6,000 reads (more users than Postgres's limit of 20 connections)

| Metric | No pool | Pool of 5 |
|---|---|---|
| Total time | 5.63 s | **1.44 s** |
| Successful / failed requests | 3,665 / **2,335** | **6,000 / 0** |
| Error | `FATAL: sorry, too many clients already` | none |
| Throughput | 651 req/s | **4,170 req/s** |
| Average request time | 36.9 ms | **6.0 ms** |
| Time running the SELECT (avg) | 8.4 ms | 1.1 ms |
| New connections Postgres opened | 3,665 | 5 |

## What the numbers show

1. **Without a pool, most of each request is spent connecting.** Opening a connection took about 15 ms and the query about 5 ms, so 75% of the time went to the handshake, the login and Postgres starting a new process. Every request paid that cost again.

2. **Queries run slower on new connections.** The same SELECT took 5.2 ms on a fresh connection and 1.2 ms on a pooled one. Each Postgres connection is its own process with its own cache of table and index details and query plans. A new connection starts with that cache empty. The database CPU is also busy starting and stopping processes: 3,000 of them in about 4 seconds.

3. **With a pool, "getting a connection" means waiting your turn.** With 15 users and 5 connections, requests sometimes waited for a free one. The wait averaged 2 ms, much less than the 15 ms it takes to open a new connection. Five warm connections did more work than fifteen cold ones.

4. **Without a pool, more users eventually means errors.** Above `max_connections`, Postgres refuses new connections, and 39% of requests failed. With the pool, Postgres never saw more than 5 connections however many users there were. Extra users waited in line in the app instead.

5. **More users doesn't make a pool faster.** Going from 15 to 30 users barely changed the pool's throughput (3,942 → 4,170 req/s), and the average request time roughly doubled (3.3 → 6.0 ms) because twice as many requests share the same 5 connections. The pool sets a fixed capacity, and it behaves predictably when there are more users than connections.

6. **The pool has a one-time startup cost.** Opening its 5 connections took about 270 ms, once, when the app started. The worst single request in pool mode (about 170–480 ms) was one of the first, while the JVM was still warming up and all users started at the same moment.

## Why use a pool

- **Users get answers faster:** the average request dropped from about 21 ms to about 3 ms.
- **The same hardware handles more requests:** about 5.5× the throughput.
- **The database is protected:** it never has more connections than the number you chose, so a traffic spike makes requests wait instead of failing.
- **Response times are more predictable:** the slowest 5% of requests dropped from 33 ms to 10 ms.

---

# Experiment 2: What pool size is best?

Same query and data as above. Only the pool size changes, using the third argument: `Monolith pool <users> <poolSize>`.

## Results

### 15 users, pool sizes 1 to 15 (3 runs each, median shown)

| Pool size | Throughput (req/s) | Avg time to get a connection | Avg time running the SELECT | Avg request time |
|---|---|---|---|---|
| 1 | 600 | 16.7 ms | 1.6 ms | 18.4 ms |
| 2 | 1,841 | 5.3 ms | 1.0 ms | 6.4 ms |
| 3 | 2,754 | 3.5 ms | **1.0 ms** | 4.5 ms |
| 5 | 3,864 | 2.1 ms | 1.2 ms | 3.3 ms |
| 8 | **4,609** | 1.3 ms | 1.6 ms | **3.0 ms** |
| 10 | 4,308 | 1.0 ms | 2.1 ms | 3.1 ms |
| 15 | 3,804 | 0.0 ms | **3.7 ms** | 3.8 ms |

### 80 users, pool sizes 5 to 80 (`max_connections` temporarily raised to 150, 2 runs each, average shown)

| Pool size | Throughput (req/s) | Avg time running the SELECT | Avg request time | Worst request |
|---|---|---|---|---|
| 5 | ~3,900 | 1.2 ms | 16.7 ms | ~2,700 ms |
| 10 | ~5,300 | 1.8 ms | 13.7 ms | ~870 ms |
| 20 | ~5,800 | 3.3 ms | 12.5 ms | ~430 ms |
| 40 | ~5,800 | 6.6 ms | 12.7 ms | ~250 ms |
| 80 | ~6,000 | **11.4 ms** | 11.6 ms | ~210 ms |

The machine has 6 physical CPU cores (12 hardware threads), shared by Postgres **and** the Java app.

## What the numbers show

7. **A pool that's too small is the bottleneck.** With 1–3 connections, the database sits partly idle while requests queue in the app. Going from 1 to 5 connections made throughput 6.4× higher.

8. **Throughput stops rising once connections go well past the CPU cores.** With 80 users, throughput was about the same from 20 connections up to 80 (5,800–6,000 req/s; a re-run on 2026-11-21 gave 5,900–7,100 for both). Only as many processes can be running on the CPU at once as it has hardware threads.

   **Correction (re-run on 2026-11-21):** the 15-user result was *not* reliable. In the first session a pool of 15 was slower than 8 (3,804 against 4,609 req/s). Re-running 3 times each gave 5 → ~4,100, 8 → ~5,000 and 15 → 4,900–6,700 req/s, so 15 was as fast or faster. Fifteen connections is only just above the 12 hardware threads, so the result may depend on whatever else the machine is doing. Use the 80-user test to demonstrate the plateau. The finding that held in both sessions is the rising query time (observation 9).

9. **Past that point, the waiting moves into the database.** The clearest signal in both tables is the time the SELECT itself takes:
   - 15 users: 1.0 ms with 3 connections, 3.7 ms with 15
   - 80 users: 1.2 ms with 5 connections, 11.4 ms with 80

   That's the same query on the same data, up to 10× slower, because more Postgres processes compete for the same 6 cores (12 hardware threads). The user's total request time barely changes: waiting in the app's pool queue is simply replaced by waiting inside the database.

10. **A bigger pool costs resources without adding speed.** 80 connections did the same work as 20, but:
    - Postgres ran 4× as many processes, each using memory.
    - Every query took longer, so in a real app it would hold its row locks longer.
    - 80 connections were taken out of `max_connections` that other apps, app instances or admin tools may need.

11. **Very small pools can be unfair.** With a pool of 1, the average request time was 17 ms, yet 95% of requests finished in under 3 ms and the worst one waited **3 seconds**. HikariCP prefers to hand a just-returned connection back to the same thread, so a few requests starved. Larger pools made the worst case much smaller (2.7 s → 0.2 s with 80 users). Always look at the worst and p95 numbers, not only the average.

## So what is the ideal pool size?

There's no single magic number, but there is a method.

**1. Start from the database's CPU count.** A widely used rule of thumb, from the PostgreSQL wiki and the HikariCP "About Pool Sizing" page:

```
connections = (physical CPU cores × 2) + effective spindle count
```

The database can only run about one query per core at a time. The "× 2" leaves room for queries that are briefly waiting on disk or network instead of using the CPU. Hyperthreads don't count as cores here, and the effective spindle count is zero when the data in use is fully cached. For this machine that gives about 12, assuming this small table is fully cached (not checked). That's within the measured sweet spot of 8–20, with the app sharing the same 6 cores.

**2. Check it with Little's Law** (connections in use = requests per second × how long each request holds a connection):

```
4,000 req/s × 1.2 ms per query = about 5 connections busy at any moment
```

That's why a pool of 5 ran at full capacity and a pool of 8–10 gave a little headroom. Anything much beyond that only waits.

**3. Measure, then choose the smallest pool at the plateau.** Increase the pool size until throughput stops going up. Then stop: if query times inside the database start rising instead, the pool is too big.

**4. Keep the total in mind.** The rule of thumb is a budget for the **whole database**, not for each app. If 6 instances of an app each have a pool of 20, the database receives 120 connections. Divide the budget between the instances, or put PgBouncer in front ([Distributed.java](src/main/java/demo/Distributed.java)).

**5. Hold a connection only while talking to the database.** If your code holds a connection while it calls another web service or builds a page, that time counts in Little's Law too, and you'll think you need a bigger pool when you don't.

**Rule of thumb from this experiment:** a small pool, starting from the formula's answer, that keeps the database busy but not crowded, with requests waiting in the app's queue rather than inside the database.

---

# Experiment 3: Slow work while holding a connection

[HoldingConnection.java](src/main/java/demo/HoldingConnection.java): 15 users × 20 requests. Each request reads one product by id inside a transaction, then calls a fake "payment API" that takes 50 ms (`Thread.sleep(50)`). Run on 2026-11-21, twice each.

| Mode | Pool | Throughput | Avg request | Avg wait for a connection |
|---|---|---|---|---|
| API call **inside** the transaction | 5 | **88–91 req/s** | 165–171 ms | 73–75 ms |
| API call **outside** (connection returned first) | 5 | **286–288 req/s** | 52 ms | ~1 ms |
| API call inside, bigger pool | 15 | 283–285 req/s | 53 ms | ~0.1 ms |

During the `inside 5` run, `pg_stat_activity` showed **5 connections `idle in transaction`**: the whole pool was held by code that was only waiting on the API.

12. **Throughput is limited by how long each connection is held, not by how long the query takes.** Little's Law predicts it: 5 connections ÷ 0.051 s held ≈ 98 req/s maximum, and 88–91 was measured. Releasing the connection before the call means each one is held about 1 ms, so the same 5 connections could serve thousands of requests per second. The 286 req/s is then limited by the 15 users themselves, each waiting 50 ms per request.

13. **A bigger pool "fixes" it, but only by spending connections.** A pool of 15 matched the `outside` result, using 3× the connections. The needed pool size grows with traffic (users × hold time), so it breaks again as soon as traffic grows or more instances are deployed. Moving one line fixed it with 5 connections.

14. **In production this shows up as `idle in transaction`.** Typical causes: `@Transactional` service methods that call other services, send email or upload files, and Spring's `spring.jpa.open-in-view=true` (the default), which holds a connection for the whole web request.

## Caveats

- The database ran on the same machine as the app, in Docker. With a remote database and TLS, which managed cloud databases usually require, opening a connection often costs 20–100 ms, so the gap would be **larger** than measured here.
- `max_connections = 20` is set low on purpose so the limit is easy to hit. The default is 100.
- These are short, cheap read queries. For slow queries the time spent connecting matters less, but the connection limit still applies.
- In experiment 2, the app and the database share the same 6 physical cores (12 hardware threads), so the app's threads take CPU away from Postgres. A dedicated database server could have a different sweet spot (not tested).
- Results vary by about ±15% between runs on this machine. Treat differences smaller than that as noise.

## Open questions

- What changes when several app instances each have their own pool? See [Distributed.java](src/main/java/demo/Distributed.java) and PgBouncer.
- With write-heavy queries (`UPDATE`s on the same rows), a too-big pool should hurt more, because transactions wait on each other's locks. Not tested yet.

## How to reproduce

```
docker compose up -d
mvn -q compile
mvn -q exec:java -Dexec.mainClass=demo.SetupData
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="nopool 15"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 15"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="nopool 30"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 30"

# Experiment 3: holding a connection during a slow call
mvn -q exec:java -Dexec.mainClass=demo.HoldingConnection -Dexec.args="inside 5"
mvn -q exec:java -Dexec.mainClass=demo.HoldingConnection -Dexec.args="outside 5"
mvn -q exec:java -Dexec.mainClass=demo.HoldingConnection -Dexec.args="inside 15"

# Experiment 2: pool size sweep (third argument = pool size)
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 15 1"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 15 8"
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 15 15"

# Pools above 19 need a higher connection limit:
PG_MAX_CONNECTIONS=150 docker compose up -d postgres
mvn -q exec:java -Dexec.mainClass=demo.Monolith -Dexec.args="pool 80 80"
docker compose up -d postgres          # back to the default of 20
```
