# Observations: concurrent writes in Postgres

Two experiments on one product's stock:
1. **Lost updates:** many buyers changing the same value, first in one app and then in 2 app instances.
2. **Hot writes:** a flash sale where every buyer queues for the same row.

The runs were done on 2026-11-22.

## Setup

| | |
|---|---|
| Database | Postgres 17 in Docker on port 5434, default settings (`max_connections = 100`, `synchronous_commit = on`) |
| Machine | 6 physical CPU cores (12 hardware threads), WSL2. The app and the database share the same CPUs |
| App | Java 21 with the plain JDBC driver (`DriverManager`), no connection pool. Each buyer is a thread with its own connection, like a separate user of the app |
| Table | `products (id, name, stock)` with one row, `Headphones` |

---

# Experiment 1: Lost updates

[StockDemo.java](src/main/java/demo/StockDemo.java): stock starts at 100, and 20 buyers each make 5 purchases, so the stock should end at **0**. Every purchase does: **read** the stock → **subtract 1** → **write** it back.

[two-instances.sh](two-instances.sh) runs **2 copies** of the program at the same moment against the same database, like 2 servers of the same app: stock 200, 200 purchases. The script gives both copies the same start time, so they buy at the same moment regardless of how long Java takes to start.

## Results

| # | Version | App instances | Lost updates (runs) |
|---|---|---|---|
| 1 | No protection | 1 | **92, 89, 92** of 100 |
| 2 | Java `synchronized` around each statement separately | 1 | 30, 20 of 100 |
| 3 | Java `synchronized` around the whole read → subtract → write | 1 | **0, 0** |
| 4 | Same as #3 | **2** | **90, 90, 91** of 200 |
| 5 | `SELECT ... FOR UPDATE`, autocommit still on | 2 | **94, 98** of 200 |
| 6 | `SELECT ... FOR UPDATE` + `setAutoCommit(false)` + `commit()` | 2 | **0, 0** |
| 7 | Same as #6 with every `synchronized` removed | 2 | **0, 0** |

## What the numbers show

1. **Read-modify-write loses updates silently.** About 90% of purchases disappeared, with no error and no exception. The output shows why: several buyers read the same value and all wrote the same result.
   ```
   Buyer 20: read 97, wrote 96
   Buyer 17: read 97, wrote 96      ← three buyers read 97, all wrote 96: two sales lost
   Buyer 18: read 97, wrote 96
   ```
   In a shop, that means items are sold that don't exist.

2. **Locking each statement separately doesn't fix it.** With a lock only around the read and a separate lock around the write (#2), fewer updates were lost, but still 20–30%. The gap *between* the read and the write was still unprotected. Fewer were lost only because the locks happened to slow the buyers down.

3. **The lock must cover the whole read → subtract → write as one unit.** Then all 20 buyers take turns and the result is exactly right (#3).

4. **`synchronized` only works inside one process.** The same correct code lost 45% of purchases as soon as 2 instances ran (#4). Each JVM has its own `StockDemo.class` lock; the two servers never see each other's lock, so they overwrite each other's writes:
   ```
   [server 2] Buyer 16: read 166, wrote 165
   [server 1] Buyer 2:  read 166, wrote 165     ← both servers read 166
   ```
   Any production app runs more than one instance (scaling, rolling deploys), so a Java lock is never a fix for data in a shared database.

5. **`SELECT ... FOR UPDATE` does nothing under autocommit.** JDBC connections start in autocommit mode: **every statement is its own transaction**. A row lock is held until the transaction ends, so the lock was released the moment the `SELECT` finished, before the `UPDATE` ran (#5, as bad as no lock at all). It's the same mistake as #2 in different clothes: the lock didn't cover the whole read-modify-write.

6. **With one transaction around the purchase, the database lock works across servers.** With `setAutoCommit(false)`, the `SELECT ... FOR UPDATE` lock lasts until `commit()`. The other server's `SELECT ... FOR UPDATE` waits, then reads the *new* value (#6). Removing every Java lock changed nothing (#7): the database alone coordinated 40 buyers across 2 processes.

---

# Experiment 2: Hot writes (flash sale on one row)

[HotWrites.java](src/main/java/demo/HotWrites.java): many buyers keep buying the same product for 5 seconds. Every mode is **correct**: in every run, the stock went down by exactly the number of purchases. The modes differ only in **how long buyers wait for each other**.

| Mode | What one purchase does |
|---|---|
| `forupdate` | `SELECT ... FOR UPDATE` → `UPDATE` → `COMMIT`: the fix from Experiment 1, with 3 round trips while holding the lock |
| `atomic` | One statement: `UPDATE products SET stock = stock - 1 WHERE id = 1 AND stock > 0`, in autocommit. One round trip, and the database reads, subtracts and writes in one step |
| `buckets` | The stock is split over 10 rows of `stock_buckets`, and each purchase runs the same single `UPDATE` on a random bucket. The real stock is `SELECT sum(stock)` over the 10 rows |

A watcher thread asks `pg_stat_activity` twice a second how many sessions are waiting for a lock.

## Results (2 runs each)

| Mode | Buyers | Throughput | Avg time per purchase | Sessions waiting for the lock |
|---|---|---|---|---|
| `forupdate` | 5 | 1,024 / 1,072 per s | 4.8 ms | 4 of 5 |
| `forupdate` | 20 | 902 / 907 per s | 22 ms | 18–19 of 20 |
| `forupdate` | 40 | 724 / 739 per s | **55 ms** | 32–34 of 40 |
| `atomic` | 5 | 1,918 / 1,903 per s | 2.6 ms | 3 of 5 |
| `atomic` | 20 | 1,529 / 1,460 per s | 13 ms | 10–11 of 20 |
| `atomic` | 40 | 1,967 / 1,643 per s | 20–24 ms | 14–18 of 40 |
| `buckets` | 5 | 4,246 / 3,704 per s | 1.2–1.4 ms | 1 of 5 |
| `buckets` | 20 | 6,256 / 7,645 per s | 2.6–3.2 ms | 8–11 of 20 |
| `buckets` | 40 | **7,599 / 7,594 per s** | 5.3 ms | 26–27 of 40 |

### Extra test: what holds the lock?
`synchronous_commit` was switched **off** temporarily (so a commit no longer waits for its disk write), with 20 buyers:

| Mode | `synchronous_commit = on` (default) | `off` |
|---|---|---|
| `atomic` | ~1,500 per s | **~21,900 per s** (about 15×) |
| `forupdate` | ~905 per s | ~1,580 per s |

### What `pg_stat_activity` shows during `forupdate 20` ([watch-locks.sh](watch-locks.sh))
```
 pid  | state  | wait_event_type |  wait_event   | query
------+--------+-----------------+---------------+---------------------------------------------------
 1842 | active |                 |               | SELECT stock FROM products WHERE id = 1 FOR UPDATE
 1828 | active | IO              | WalSync       | COMMIT                     ← lock holder, writing its commit to disk
 1825 | active | Lock            | transactionid | SELECT ... FOR UPDATE      ← waiting for that transaction to end
 1826 | active | Lock            | tuple         | SELECT ... FOR UPDATE      ← next in line for the row itself
 ...  (about 16 more sessions waiting on Lock)
```

## What the numbers show

7. **One hot row is a hard ceiling, and more buyers make it worse.** With `forupdate`, going from 5 to 40 buyers *lowered* throughput (about 1,050 → 730 per s) and made each purchase 11× slower (4.8 → 55 ms). Only one transaction can hold the row lock at a time, so extra buyers just make the queue longer. The same applies to extra connections, a bigger pool or more app servers.

8. **`pg_stat_activity` shows the problem directly.** Almost every session was `wait_event_type = Lock`:
   - `transactionid` means "waiting for the transaction that holds the lock to finish".
   - `tuple` means "queued for this row".

   The one session doing work was often in `COMMIT` with `IO / WalSync`, which means it held the lock while writing its commit to disk.

9. **A single atomic `UPDATE` roughly doubles throughput.** It removes the network round trips while the lock is held: the database reads, subtracts and writes in one step. It's still one row, though, so throughput stays flat (about 1,500–1,900 per s) however many buyers are added.

10. **For a single `UPDATE`, the lock is held mainly while the commit is written to disk.** With that disk wait switched off, `atomic` went from about 1,500 to about 21,900 per s. Each commit waits for its disk write (about 0.6 ms here), and nobody else can touch the row in the meantime. `forupdate` barely improved (to about 1,580 per s), because its lock is held mainly during the network round trips between Java and Postgres.

11. **Splitting the row into buckets is the only fix here that grows with more buyers.** 10 rows mean 10 independent locks, so up to 10 purchases happen at once: about 7,600 per s, about 8× `forupdate`. It's not a full 10× because buyers still pick the same bucket at the same moment; with 40 buyers and 10 buckets, about 4 share each bucket.

## Production tradeoffs

| Option | Gain | Cost / risk |
|---|---|---|
| `SELECT ... FOR UPDATE` in a transaction | Correct; lets the app run any logic between read and write | Slowest on a hot row. If the code fails before `commit()` without `rollback()`, the transaction stays open **and keeps the lock**, so every other buyer waits (shows as `idle in transaction`) |
| Atomic `UPDATE ... SET stock = stock - 1 WHERE stock > 0` | Correct, about 2× faster, one statement, `WHERE stock > 0` prevents overselling | Only works when the change can be written in SQL. Still one row |
| Buckets (a "sharded counter") | Grows with more buyers (about 8× here) | A bucket can run empty while others still have stock, so code must try another bucket; reading the stock means adding up N rows; "sold out" gets fuzzy; no simple `CHECK (stock >= 0)` on the total |
| `synchronous_commit = off` | Huge (about 15× here) | If the database crashes, the last fraction of a second of **confirmed** commits can disappear (the data stays consistent, but those commits are lost). OK for view counts or likes, **not** for stock or payments. It can be set per transaction, not just globally |
| Java `synchronized` | Works in a single-process test | **Breaks as soon as 2 instances run.** Never use it to protect data in a shared database |

**What to monitor:**
- `pg_stat_activity`: sessions with `wait_event_type = Lock`, and sessions `idle in transaction`.
- Rising purchase latency while throughput stays flat: that's the signature of a hot row.

## Takeaway
- Protect read-modify-write **in the database**, inside one transaction, or better still in one atomic `UPDATE`.
- A hot row can't be fixed by adding app servers or connections. Shorten the time the lock is held (one statement, nothing else in the transaction), or split the row so there are more locks.

## Caveats
- The app and Postgres share the same 6 physical cores (12 hardware threads), and the database is on the same machine, so a network round trip is only about 0.3 ms. With a real network (about 1 ms or more), `forupdate` would be even slower compared with `atomic`.
- Commit speed depends on the disk. Cloud disks often take longer per flush than this laptop, which lowers the hot-row ceiling further.
- The stock is very large (1,000,000) so the sale never sells out during a test; the "empty bucket" case isn't exercised.
- Runs vary by about ±15% (for example `buckets` with 20 buyers: 6,256 and 7,645). Treat smaller differences as noise.

## Open questions
- Redis `DECR` for the hot counter: how does it compare with buckets, and what happens to the count if Redis crashes?
- Hot reads: how many product-page reads does the primary handle, and what does a read replica or a cache change?
- What happens to `atomic` throughput when the purchase also inserts an `orders` row in the same transaction?

## How to reproduce
```bash
cd pg-concurrency
docker compose up -d                       # Postgres on port 5434
mvn -q compile

# Experiment 1
mvn -q exec:java -Dexec.mainClass=demo.StockDemo      # 1 instance
./two-instances.sh                                    # 2 instances at the same moment

# Experiment 2 (optional: ./watch-locks.sh in a second terminal)
mvn -q exec:java -Dexec.mainClass=demo.HotWrites -Dexec.args="forupdate 20"
mvn -q exec:java -Dexec.mainClass=demo.HotWrites -Dexec.args="atomic 20"
mvn -q exec:java -Dexec.mainClass=demo.HotWrites -Dexec.args="buckets 20"

# Extra test: commit without waiting for the disk (restore afterwards!)
docker compose exec postgres psql -U demo -d demo -c "ALTER SYSTEM SET synchronous_commit = off" -c "SELECT pg_reload_conf()"
mvn -q exec:java -Dexec.mainClass=demo.HotWrites -Dexec.args="atomic 20"
docker compose exec postgres psql -U demo -d demo -c "ALTER SYSTEM RESET synchronous_commit" -c "SELECT pg_reload_conf()"
```

The table of results for Experiment 1 comes from versions of `StockDemo.java` edited by hand between runs. The file currently contains version #6, `FOR UPDATE` with a transaction, with the `synchronized` blocks still in place; they're harmless, as shown by #7.
