# Video script: Postgres connection pooling (about 20 minutes)

Every command below was run and checked on 2026-11-21. The "you'll see" numbers come from those runs: a 12-core laptop with Postgres in Docker. Your numbers will differ a little, but the pattern stays the same.

---

## Before recording

### 1. Start everything and load the data (once)
```bash
cd pg-pooling
docker compose up -d                                  # Postgres on 5433, PgBouncer on 6432
mvn -q compile
mvn -q exec:java -Dexec.mainClass=demo.SetupData       # creates 100,000 products
```
`docker compose down` deletes the containers **and the data**. If you run it, run `SetupData` again afterwards.

### 2. Add a short helper so commands on screen stay readable
In the **left terminal** (where you run demos):
```bash
run() { mvn -q exec:java -Dexec.mainClass=demo.$1 -Dexec.args="$2"; }
```
Now `run Monolith "pool 15"` runs `demo.Monolith` with arguments `pool 15`.

### 3. Screen layout
```
┌───────────────────────────────┬───────────────────────────────┐
│ LEFT: run the demos           │ RIGHT: live view of Postgres  │
│   run Monolith "pool 15"      │   ./live.sh processes         │
│                               │   or ./live.sh states         │
├───────────────────────────────┴───────────────────────────────┤
│ EDITOR: the Java file being explained                         │
└───────────────────────────────────────────────────────────────┘
```
`live.sh processes` shows one line per Postgres connection process. `live.sh states` shows the connections grouped by what they're doing. Press `Ctrl+C` to stop either one.

Every snapshot is also saved, with a timestamp, to `logs/<view>-<time>.log`. This is handy for editing: find the exact frame you want to show (for example `grep -A20 "SELECT" logs/processes-*.log`) instead of hoping to pause the screen at the right moment.

### 4. Dry run
Run every demo once before recording. The first Maven run is slower.

---

## Part 0: Hook (0:00–1:30)

**Goal:** show a production-style failure in the first minute.

**Say:**
> "Same app, same database, same 30 users. The only change is one setting. Watch what happens."

**Do:**
```bash
run Monolith "nopool 30"
```
**You'll see:**
```
Successful requests : 3669
Failed requests     : 2331
   example error: FATAL: sorry, too many clients already
Throughput          : 576 requests per second
```
```bash
run Monolith "pool 30"
```
**You'll see:**
```
Successful requests : 6000
Failed requests     : 0
Throughput          : 4623 requests per second
```

**Say:**
> "Almost 40% of requests failed, and the version that works is 8 times faster. The difference is a connection pool. By the end of this video you'll know exactly why, how to size one, and the mistake that breaks pools in production."

---

## Part 1: What a connection really is (1:30–4:30)

**Goal:** a connection isn't a cheap object; it's a whole process on the database server.

**Do:**

1. In the **right terminal**, start the process view:
   ```bash
   ./live.sh processes
   ```
   It's empty: no app is connected yet.

2. In a **third terminal**, open a database session by hand:
   ```bash
   docker compose exec postgres psql -U demo -d demo
   ```
   **You'll see:** a new line appears on the right:
   ```
   postgres  1234  ...  postgres: demo demo [local] idle
   ```

3. In that psql session, ask Postgres which process is serving you:
   ```sql
   SELECT pg_backend_pid();
   ```
   **You'll see:** the same number as the PID in the right terminal.

   **Say:**
   > "Every connection gets its own operating system process on the database server: its own memory, its own CPU scheduling. Postgres starts a new process for every connection."

4. Open a **second** psql session the same way. A **second process** appears on the right.

5. Type `\q` in both. Both processes **disappear**.

   **Say:**
   > "Connect: a process is started. Disconnect: the process exits. So what does that cost?"

6. In the **left terminal**:
   ```bash
   run ConnectionCost
   ```
   **You'll see:**
   ```
   new connection per query :   6.78 ms/query
   reused connection        :   0.33 ms/query
   => connecting costs ~21x the query itself
   ```

7. Show [ConnectionCost.java](src/main/java/demo/ConnectionCost.java) in the editor. It runs two loops with the same `SELECT 1`. The first loop connects every time; the second connects once.

**Explain:**
- Connecting involves a TCP handshake, the password check (SCRAM), Postgres starting a process, and that process setting itself up.
- That's about **7 ms here**, on the same machine with no encryption. With a cloud database and TLS, it's often **20–100 ms**.
- The query itself took **0.3 ms**. Without a pool, you pay the 7 ms on every request.

**Transition:**
> "So let's not do that 3,000 times. Let's see a pool."

---

## Part 2: How a pool works (4:30–9:00)

**Goal:** show the code, then show the difference in numbers.

**Do: code walkthrough** (editor)

1. [Monolith.java:118-126](src/main/java/demo/Monolith.java#L118-L126), `getConnection()`:
   - `DriverManager.getConnection(...)` opens a **brand-new** connection: handshake, login, new process.
   - `pool.getConnection()` **borrows** a connection that's already open. If all of them are busy, it **waits**.

2. [Monolith.java:128-145](src/main/java/demo/Monolith.java#L128-L145), `createPool()`:
   - `setMaximumPoolSize(5)`: never more than 5 connections.
   - The pool opens its connections **once, when the app starts**.

3. [SimulatedUser.java:37-55](src/main/java/demo/SimulatedUser.java#L37-L55), one request: get a connection, run the query, call `close()`.
   **Key point:** on a pooled connection, `close()` doesn't close anything. It hands the connection **back** to the pool. The code looks identical in both modes, and that's exactly why people forget what's happening underneath.

**Do: run it**

1. Right terminal: `./live.sh processes`
2. Left terminal:
   ```bash
   run Monolith "nopool 15"
   ```
   **On the right:** the process IDs keep changing while it runs. Processes are being started and killed all the time.

   **You'll see:**
   ```
   Total time for the whole test   : 4.25 seconds
   Throughput                      : 705 requests per second
                                        average    slowest 5%    worst
     getting a connection                15.56        25.98      79.47
     running the SELECT query             5.34        10.04      39.05
     whole request (what user feels)     20.99        32.93      94.61
   Share of request time spent just getting a connection: 74%
   New connections Postgres had to open: 3000
   ```

3. ```bash
   run Monolith "pool 15"
   ```
   **You'll see:**
   ```
   Total time for the whole test   : 0.67 seconds
   Throughput                      : 4461 requests per second
     getting a connection                 1.74          3.56     198.64
     running the SELECT query             1.02          1.40       9.48
     whole request (what user feels)      2.79          5.01     199.49
   New connections Postgres had to open: 5
   ```
   This run finishes in under a second, which is too quick to watch on the right. The last line is your proof: **5 connections served 3,000 requests**.

**Explain (put this table on screen):**

| | No pool | Pool of 5 |
|---|---|---|
| Throughput | 705 req/s | **4,461 req/s** (6×) |
| Average request | 21 ms | **2.8 ms** |
| Connections opened | 3,000 | **5** |

Three points:
1. **74% of each request was spent connecting**, not querying.
2. **The query itself got 5× faster** (5.3 → 1.0 ms). This is the surprise. Each Postgres process builds a cache of table details and query plans, and a brand-new process starts with that cache empty. A pooled connection is warm. On top of that, the database CPU is no longer busy starting processes.
3. With the pool, "getting a connection" means **waiting your turn** (15 users share 5 connections). That wait, about 1.7 ms, is still far cheaper than connecting.

**Transition:**
> "15 users, 5 connections, 6 times faster. So should we use 50 connections and be 60 times faster? No."

---

## Part 3: Bigger isn't better: sizing the pool (9:00–13:00)

**Goal:** show that too small hurts, too big doesn't help, and how to choose.

**Do:**

1. **Too small:**
   ```bash
   run Monolith "pool 15 1"
   ```
   **You'll see:**
   ```
   Throughput : 942 requests per second
                                        average    slowest 5%    worst
     whole request (what user feels)     13.04          1.63   2289.44
   ```
   **Say:**
   > "Look at this. 95% of requests took under 2 ms, but one took **2.3 seconds**. With one connection, HikariCP keeps handing the connection back to the same thread, so other requests starve. The average hides this. Always look at the worst case."

2. **Too big.** This needs more than 20 connections, so raise the limit temporarily:
   ```bash
   PG_MAX_CONNECTIONS=150 docker compose up -d postgres
   run Monolith "pool 80 20"
   run Monolith "pool 80 80"
   docker compose up -d postgres          # back to 20 afterwards
   ```
   **You'll see (80 users):**

   | Pool size | Throughput | Time running the SELECT | Average request |
   |---|---|---|---|
   | 20 | ~5,900–7,100 req/s | ~3 ms | ~11 ms |
   | 80 | ~6,800–7,000 req/s | **~9.9 ms** | ~10 ms |

   **Say:**
   > "Four times more connections, and throughput didn't change. But look at the query: the same SELECT is now **3 times slower**. The waiting didn't go away; it moved from the app's queue into the database, where 80 processes fight over 12 CPU cores."

**Explain:**
- A database runs about **one query per CPU core** at a time. Beyond that, extra connections just take turns.
- A bigger pool costs memory (each process uses several MB), uses up `max_connections`, and makes every query slower. A slower query also holds its locks longer.

**Show on screen: how to size a pool:**
```
Starting point:  connections ≈ CPU cores × 2       (the database's cores)
Check it:        busy connections = requests per second × seconds each request holds a connection
                 4,000 req/s × 0.0012 s ≈ 5 connections
Then measure:    increase the pool until throughput stops rising, and stop there.
```

**Transition:**
> "So far every request held its connection for about 1 millisecond. In real apps, that's where things go wrong."

---

## Part 4: The production mistake: holding a connection too long (13:00–16:00)

**Goal:** the most common real-world pool problem, and why a bigger pool is the wrong fix.

**Do: code walkthrough**

[HoldingConnection.java:74-88](src/main/java/demo/HoldingConnection.java#L74-L88): each request reads a product, then calls a "payment API" that takes 50 ms.
- `inside`: the API call happens **while the transaction is open**. This is what `@Transactional` around a service method does.
- `outside`: commit, give the connection back, **then** call the API.

**Do: run it**

1. Right terminal:
   ```bash
   ./live.sh states
   ```
2. Left terminal:
   ```bash
   run HoldingConnection "inside 5"
   ```
   **On the right, while it runs:**
   ```
          state        | count
   ---------------------+-------
    idle in transaction |     5
   ```
   **Say:**
   > "All 5 connections are 'idle in transaction'. They're doing *nothing*, just waiting for the payment API, yet no other request can use them."

   **You'll see:**
   ```
   API call INSIDE the transaction, pool of 5
     Throughput                       : 88 requests/s
     Avg time per request             : 170.7 ms
     Avg time waiting for a connection: 75.3 ms
   ```

3. ```bash
   run HoldingConnection "outside 5"
   ```
   **You'll see:**
   ```
   API call OUTSIDE the transaction, pool of 5
     Throughput                       : 286 requests/s
     Avg time per request             : 52.5 ms
     Avg time waiting for a connection: 1.0 ms
   ```

4. The "fix" people try first:
   ```bash
   run HoldingConnection "inside 15"
   ```
   **You'll see:** about 283 req/s, the same as `outside 5`.

**Explain with Little's Law (on screen):**
```
inside:   each request holds a connection ~51 ms → 5 connections ÷ 0.051 s ≈  98 requests/s max   (measured: 88)
outside:  each request holds a connection  ~1 ms → 5 connections ÷ 0.001 s ≈ 5000 requests/s max
```
**Say:**
> "The bigger pool 'worked', with three times the connections. But it only works until traffic grows: double the users and you need double the connections, and you hit `max_connections` again. Moving one line of code fixed it with 5 connections."

**Where this happens in real code:**
- `@Transactional` methods that call other services, send emails or upload files.
- Spring's `spring.jpa.open-in-view=true` (on by default), which holds a connection for the **whole web request**.
- Find it in production: connections stuck in `idle in transaction` in `pg_stat_activity`.

---

## Part 5: Many app instances: why PgBouncer exists (16:00–18:30)

**Goal:** each instance's pool is fine on its own, but together they overwhelm the database.

**Explain first (on screen):**
```
Total connections to Postgres = number of app instances × pool size per instance
6 pods × 5 = 30   >   max_connections (20)
Autoscaling adds pods; a rolling deploy briefly runs old AND new pods together.
```

**Do:**
```bash
run Distributed direct
```
This starts 6 "replicas", each with its own pool of 5, half a second apart, like pods coming up during a deploy.

**You'll see:**
```
  replica-0  ok= 30  failed=  0
  replica-1  ok= 30  failed=  0
  replica-2  ok= 30  failed=  0
  replica-3  ok= 30  failed=  0
  replica-4  ok=  0  failed= 30 [FATAL: sorry, too many clients already]
  replica-5  ok=  0  failed= 30 [FATAL: sorry, too many clients already]
mode=direct  app-side conns=30  peak REAL postgres conns=19
```
**Say:**
> "The pods that started last got **nothing**. That's what happens when you scale up for a traffic spike: the new pods can't reach the database, so scaling made it worse."

Wait about 6 seconds (so PgBouncer releases its idle connections), then run:
```bash
run Distributed bouncer
```
**You'll see:**
```
  replica-0 ... replica-5  ok= 30  failed=  0
mode=bouncer  app-side conns=30  peak REAL postgres conns=10
```

**Explain:**
- PgBouncer sits between the apps and Postgres. Apps open as many cheap connections to it as they like, and it uses only **10 real connections** to Postgres, lending one out per transaction.
- Keep the app's own pool too. The app pool avoids reconnecting; PgBouncer protects the database from the total.
- **Tradeoffs:**
  - It's one more component to run, and if it isn't redundant, it's a single point of failure.
  - It adds a small extra network hop.
  - In transaction mode, session state doesn't carry between transactions: `SET`, advisory locks, `LISTEN/NOTIFY` and temporary tables break.
- Managed alternatives exist, such as AWS RDS Proxy.

Show [docker-compose.yml](docker-compose.yml): `POOL_MODE: transaction` and `DEFAULT_POOL_SIZE: "10"`.

---

## Part 6: Production checklist (18:30–20:00)

Put this on screen as a single slide:

| Setting / decision | Rule |
|---|---|
| Pool size | Start near the DB's CPU cores × 2, check with Little's Law, and use the smallest size where throughput stops rising |
| Total connections | instances × pool size, plus deploy headroom, must stay below `max_connections`; otherwise use PgBouncer |
| Hold time | Hold a connection only for database work. No API calls inside transactions; turn off `open-in-view` |
| Wait timeout (`connectionTimeout`) | Below your HTTP timeout. Long waits mean the pool is full |
| `maxLifetime` | Shorter than any firewall, NAT or load balancer idle timeout |
| Leaks | Always close (`finally` / try-with-resources); turn on `leakDetectionThreshold` |
| Monitor | Pool: active / idle / **waiting**. Database: `pg_stat_activity`, especially `idle in transaction` |

**Closing line:**
> "A pool isn't a performance trick. It's a fixed budget of database work. Keep the budget small, keep each connection busy only with database work, and count the budget across every instance you run."

---

## If something goes wrong while recording

| Problem | Fix |
|---|---|
| `relation "products" does not exist` | The data is gone (after `docker compose down`). Run `SetupData` again. |
| `too many clients` in a demo that should pass | A previous run is still holding connections. Wait about 6 seconds and try again. |
| The pool-size demo fails at 80 users | `max_connections` is still 20. Run `PG_MAX_CONNECTIONS=150 docker compose up -d postgres` first. |
| Later demos behave strangely after Part 3 | Restore the limit with `docker compose up -d postgres`. |
| Numbers vary between takes | That's normal, about ±15%. The pattern matters, not the exact number. |
