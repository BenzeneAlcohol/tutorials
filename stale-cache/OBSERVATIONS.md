# Observations: stale cache after an update

Run on 2026-11-25. Postgres 17 and Redis 7 in Docker, Java 21, Jedis 5.2.

## 1. The setup

There is one product, a coffee mug. Its price lives in two places:

| Where | What | Role |
|---|---|---|
| **Postgres** | `products` table, row `id = 1` | The **truth**. Every price change goes here first. |
| **Redis** | key `product:1:price` | A **copy**, kept so reads don't have to hit the database. It expires after 60 s (the TTL). |

The query that reads the price takes **50 ms** (`pg_sleep(0.05)`, standing in for a heavy query with joins). Reading from Redis takes about **0.3 ms**. That difference is the whole reason to cache.

### Who writes into Redis?

This is the key to every bug below.

**Readers write into Redis.** The read path ([`Shop.getPrice`](src/main/java/demo/Shop.java)) is called **cache-aside**:

```
getPrice():
  1. GET product:1:price from Redis
  2. found?   → return it                                    (cache hit, 0.3 ms)
  3. missing? → SELECT price FROM products   (50 ms)         (cache miss)
              → SET product:1:price = <that price>          ← the READER fills the cache
              → return it
```

**Writers may or may not write into Redis.** That depends on the strategy ([`Shop.updatePrice`](src/main/java/demo/Shop.java)):

| Strategy | Step 1 | Step 2 | Does the writer put the new price in Redis? |
|---|---|---|---|
| `update-cache` | `UPDATE` in Postgres | `SET` the new price in Redis | **Yes.** The writer overwrites the cached value. |
| `write-through` | `UPDATE` in Postgres | `SET` the new price in Redis, **with no TTL** | **Yes.** Same steps as `update-cache`, but the cached price never expires, so readers always find it in Redis and never go to Postgres. |
| `delete-before` | `DEL` the key from Redis | `UPDATE` in Postgres | **No.** It only empties the cache. |
| `delete-after` | `UPDATE` in Postgres | `DEL` the key from Redis | **No.** It only empties the cache. |
| `delete-twice` | `UPDATE` in Postgres | `DEL`, wait 100 ms, `DEL` again | **No.** It only empties the cache, twice. |

With the three **delete** strategies, the writer never puts the new price into Redis. It throws the old copy away, and **the next reader that misses puts the new price there**, by reading Postgres. Deleting is lazy: you don't compute the new cached value until someone actually asks for it.

So with the delete strategies there are **two different actors writing to Redis**: the writer (`DEL`) and readers (`SET` after a miss). The bugs happen when they do it in the wrong order.

With `update-cache` and `write-through`, the writer keeps the cache filled, so readers (almost) never miss, and **only writers write to Redis**.

### One realistic detail: a pause between a write's two steps

Between step 1 and step 2 of every write there is a random **0–20 ms pause** (`Shop.smallDelay`), the same for every strategy. In real systems there is always *some* gap between "saved to the database" and "touched the cache": a network round trip to Redis, a GC pause, other work in the same request. The pause makes that gap visible.

## 2. Why cache at all (`BasicDemo normal`)

```
1st read (cache is empty)    price=100    55.55 ms   from DATABASE    ← miss: reader reads Postgres, SETs Redis
2nd read                     price=100     0.26 ms   from CACHE       ← hit
3rd read                     price=100     0.30 ms   from CACHE
-- the app changes the price to 120 (write database, then delete the cache entry)
read after update            price=120    52.17 ms   from DATABASE    ← cache was deleted → miss → reader SETs 120
next read                    price=120     0.20 ms   from CACHE
```

A hit was **about 200× faster** than the query, and the database did no work. The price you pay is that there are now two copies of the price, and every write has to keep them in sync.

## 3. Demo: a write that doesn't touch the cache at all (`BasicDemo forgotten`)

The app reads the price (100), so 100 is now cached. Then a batch job runs plain SQL, `UPDATE products SET price = 80`, which touches **only Postgres**. Redis still says 100, and nothing tells it otherwise. After that, the demo reads the price once per second.

| Cache TTL | What customers saw |
|---|---|
| 10 s | **100** (wrong) for 9 checks, then 80 from the 10th second on, once the cached copy expired and a reader refilled it from Postgres |
| none | **100** (wrong) in all 12 checks. Redis reports TTL `-1`: the wrong price would stay **forever** |

There is no race here, just a code path that doesn't know about the cache. This is the most common stale cache in real systems.

## 4. The race test (`RaceDemo`), explained

### What it simulates

A busy product page whose price is also being changed often, for example during a flash sale or by a pricing job:

- **10 readers:** customers loading the page. Each one calls `getPrice()` in a loop, as fast as it can. Most calls are cache hits (0.3 ms). After the cache has been emptied, a reader misses, runs the 50 ms query, and `SET`s Redis.
- **2 writers:** admins or a pricing job. Each one calls `updatePrice(newPrice, strategy)`, sleeps 5–30 ms, and repeats. Every new price is one higher than the last (101, 102, 103, ...), so every price is unique. If the cache ends up holding 155, you know exactly which write it came from.

All 12 are threads in one Java process. On separate servers the race would be the same, because it happens between Postgres and Redis, which every server shares.

### One round

```
 0 ms                                     300 ms                         500 ms
  |-------- readers + writers -------------|------ readers only ------------|-> CHECK
  reset: price = 100 in Postgres           writers stop                      compare Redis
         AND 100 in Redis                  (their last write finishes)       with Postgres
```

1. **Reset.** The price is set to 100 in Postgres **and** in Redis: the normal steady state, with the right price already cached.
2. **300 ms of mixed traffic.** Readers and writers run at the same time, so roughly 20 price changes happen.
3. **Writers stop; readers keep going for 200 ms.** Real traffic doesn't stop when price changes stop. If the cache is right, readers keep getting the right price. If it's wrong, readers keep *hitting the wrong price*. A hit never goes back to Postgres, so nothing corrects it.
4. **Check.** Read the Redis key and the Postgres row directly.
   - Same value, or no value → `ok`.
   - Different value → `STALE`. No more writes are coming, so this wrong price stays until the TTL expires: **customers see it for up to 60 seconds**.

There are **20 rounds per run**, and the result is "rounds that ended STALE out of 20". The demo also times every read and every write, and counts how often the slow query ran.

### Why "stale at the end of the round" is the right measure

*While* writes are happening, the cache is always briefly behind for a few milliseconds, whatever you do. That's normal. The real problem is a cache that **stays wrong after the writes stop**, because nothing will ever fix it except the TTL. That's what each round measures.

## 5. Results

### Correctness: stale rounds out of 20

Two runs per strategy (run 1 / run 2):

| Strategy | Stale rounds | How long the wrong price stays |
|---|---|---|
| `write-through` | 1 / 3 | **forever**: no TTL, so only the next price change fixes it |
| `update-cache` | 5 / 1 | until the TTL ends (60 s) |
| `delete-before` | **20 / 20** | until the TTL ends (60 s) |
| `delete-after` | 17 / 15 | until the TTL ends (60 s) |
| `delete-twice` | **0 / 0** | n/a |

Earlier runs, where each round started with an *empty* cache and Redis had only 8 connections (see observation 7), gave the same picture: `update-cache` 2–11, `delete-before` 20 every time, `delete-after` 9–15, `delete-twice` 0.

**Is the artificial 0–20 ms pause causing this?** No. In one of those earlier runs, with the pause removed (so a write is just its single `UPDATE` plus the cache step), `delete-before` was still stale in **20 and 20** of 20 and `delete-after` in **12 and 14**.

### Speed: what each strategy costs readers and writers

The same runs. Each run has 20 rounds × 500 ms of reading = 10 s of reader time, with 10 readers.

| Strategy | Reads per second | Reads that ran the 50 ms query | Average read | p99 read | Query runs per price change | Average write* |
|---|---|---|---|---|---|---|
| `write-through` | **25,426 / 23,564** | **0** | 0.41 / 0.43 ms | 1.30 / 1.42 ms | 0 | 12.0 / 12.9 ms |
| `update-cache` | 25,318 / 24,134 | 0 | 0.40 / 0.43 ms | 1.29 / 1.39 ms | 0 | 12.8 / 13.3 ms |
| `delete-before` | 12,813 / 10,199 | 1,010 / 990 (0.8–1.0%) | 0.79 / 0.99 ms | 1.69 / 7.00 ms | 2.5 | 11.9 / 12.5 ms |
| `delete-after` | 12,127 / 11,711 | 990 / 984 (0.8%) | 0.84 / 0.87 ms | 3.05 / 2.97 ms | 2.4 | 12.4 / 12.0 ms |
| `delete-twice` | 17,198 / 16,163 | 850 / 820 (0.5%) | 0.71 / 0.73 ms | 2.19 / 2.30 ms | 7.1 | 115 / 114 ms** |

\* About 10 ms of every write is the artificial 0–20 ms pause. The real work (one `UPDATE` plus one Redis command) is a few milliseconds and the same for every strategy.
\*\* Includes the 100 ms wait before the second delete, which this demo does inside the write. A real app would do it in the background.

**Reading the speed table:**

- **With `write-through` and `update-cache`, no read ever went to Postgres.** The writer puts the new price into Redis itself, so the key is never missing, and every read is a 0.4 ms cache hit.
- **With the delete strategies, fewer than 1% of reads went to Postgres, but they cut read throughput in half.** Every price change empties the cache, and the readers that arrive next (2.4 on average) miss *at the same time* and each run the 50 ms query. About 1,000 misses × 50 ms ≈ **50 seconds of the readers' 100 reader-seconds** were spent waiting on Postgres. That's why the delete strategies served ~12,000 reads per second against ~24,500.
- **The p99 hides this.** Fewer than 1% of reads were slow, so the 99th percentile stays at a few milliseconds. Reads per second, and the count of slow reads, show it.
- **`delete-twice` ran the query 7.1 times per price change**, because each change empties the cache twice. Its higher reads per second than the other delete strategies is an artifact: its writers spend 100 ms waiting inside each write, so they made only ~115 price changes per run instead of ~400.
- **Writes cost the same for every strategy here**, because the writer already knows the new price, so `SET` costs the same as `DEL`. If the cached value were the *result of the slow query* (a whole product page, say), `write-through` would make every write run that query.

What the program prints for a run (here `delete-after`):
```
round  1: ok     cache=117  database=117
round  2: ok     cache=139  database=139
round  3: STALE  cache=155  database=158  (wrong for the next 60 s)
round  4: STALE  cache=177  database=178  (wrong for the next 60 s)
round  5: STALE  cache=196  database=199  (wrong for the next 60 s)
round  6: ok     cache=220  database=220
```

## 6. How each strategy goes wrong, step by step

In each timeline, time runs downward. The right-hand columns show what Redis and Postgres hold after each step.

### `delete-before`: stale in 20 of 20 rounds

A real run of [TraceDemo](src/main/java/demo/TraceDemo.java) in slow motion: one reader asking for the price non-stop, and one writer changing it from 100 to 101. The writer's transaction does 10 ms of other work before it commits, as a real `@Transactional` method would (validation, other queries, an audit row):

```
   22.3 ms  writer  DEL cache                                          ← cache is now empty
   23.0 ms  writer  transaction busy for 10 ms (other queries), not committed yet
   24.8 ms  reader  84 cache hits, all returned price 100              ← before the DEL: correct
   25.1 ms  reader  GET -> cache MISS                                  ← the DEL caused this miss
   25.2 ms  reader  SELECT price ... (slow query starts)               ← Postgres still says 100: the update isn't committed
   34.9 ms  writer  UPDATE price = 101, committed                      ← too late for this reader
   77.0 ms  reader  SELECT finished, Postgres returned 100
   77.9 ms  reader  SET cache = 100                                    ← the OLD price goes back into the cache
  120.3 ms  reader  168 cache hits, all returned price 100             ← every customer now sees 100

Finally: Redis = 100, Postgres = 101   STALE for the next 60 s
```

Step by step:

1. **The writer deletes the cache first.** From this moment, the next read is a miss.
2. **The new price isn't visible yet.** Until the writer's transaction **commits**, every other connection still sees 100 in Postgres. Uncommitted changes are invisible to others.
3. **A reader misses, reads Postgres, and gets 100**, because the commit hasn't happened yet.
4. **The writer commits 101**, but its cache step is already done; it deleted *before*. Nothing is left in the writer's code that touches the cache.
5. **The reader writes 100 into the cache.** Every later request is a cache hit on 100, and no hit ever goes back to Postgres. Only the TTL, or the next price change, removes it.

**The gap between "DEL" and "COMMIT" is a window.** Any reader that misses inside it caches the old price. How likely that is depends on two things:

- **How long the window is**, meaning how long the write takes:
  - With one reader and a write that was just a single `UPDATE` (a gap of about 2 ms), the trace was **not stale in any of 3 runs**: the reader happened to start its query just after the commit.
  - With 10 ms of transaction work, it was **stale in 3 of 3 runs**.
- **How busy the key is.** In the race test, 10 readers ask non-stop, so even the ~2 ms window catches one. Without the 0–20 ms pause, `delete-before` was still **stale in 20 of 20 rounds, in both runs**.

So a popular key combined with any non-trivial write transaction means `delete-before` goes stale almost every time.

### `update-cache` and `write-through`: stale in 1–5 of 20 rounds

Here only the writers write into Redis; readers never miss, so they never write. The problem is **two writers finishing out of order**:

```
                                                                    Redis      Postgres
1. Writer A: UPDATE price = 157, commit                             156        157
2.           (writer A is paused: GC, network, ...)
3. Writer B: UPDATE price = 158, commit                             156        158
4. Writer B: SET product:1:price = 158                              158        158
5. Writer A: SET product:1:price = 157                              157 ✗      158
```

Postgres processed the updates in order A, B, so it holds 158. Redis received the `SET`s in order B, A, so it holds 157. Nothing compares the two, and the older price wins in the cache.

With `write-through` there is no TTL, so this wrong price **never expires**:
```
round  1: STALE  cache=114  database=115  (wrong FOREVER (no TTL))
```
Only the next price change overwrites it. For a real product, that could be days away.

### `delete-after` (the usual advice): stale in 15–17 of 20 rounds (9–15 in earlier runs)

The writer does everything in the "right" order. The problem is a **slow reader**:

```
                                                                    Redis      Postgres
1. Reader: GET → miss                                               (empty)    100
2. Reader: SELECT price ... starts; Postgres hands back 100         (empty)    100
           (the query keeps running for 50 ms)
3. Writer: UPDATE price = 101, commit                               (empty)    101
4. Writer: DEL product:1:price   (nothing there to delete)          (empty)    101
5. Reader: query finishes → SET product:1:price = 100               100 ✗      101
```

The reader read the price at the **start** of its 50 ms query. Postgres gives a query the data as it was when the query began. By the time the reader writes that price into Redis, it's out of date, and the writer's `DEL` has already happened. **The writer cleaned the cache too early, while a slow reader was still carrying the old price.**

The real trace (`TraceDemo delete-after cold 0`: the cache starts empty, so the reader is already mid-query when the price changes). Stale in **3 of 3** runs:

```
    0.8 ms  reader  GET -> cache MISS
    1.4 ms  reader  SELECT price ... (slow query starts)              ← Postgres hands back 100
   22.4 ms  writer  UPDATE price = 101, committed
   23.0 ms  writer  DEL cache                                          ← nothing to delete yet
   53.5 ms  reader  SELECT finished, Postgres returned 100
   54.4 ms  reader  SET cache = 100                                    ← old price written AFTER the delete
  122.5 ms  reader  291 cache hits, all returned price 100

Finally: Redis = 100, Postgres = 101   STALE for the next 60 s
```

When the reader was *not* mid-query at the moment of the write (`TraceDemo delete-after warm 0`), `delete-after` worked: the `DEL` caused a fresh miss *after* the commit, and that reader cached 101.

### `delete-twice`: stale in 0 of 20 rounds

Steps 1–5 are the same as `delete-after`, plus:

```
                                                                    Redis      Postgres
5. Reader: SET product:1:price = 100                                100 ✗      101
6. Writer (100 ms after its first DEL): DEL product:1:price         (empty)    101
7. Next reader: GET → miss → SELECT (sees 101) → SET 101            101 ✓      101
```

The second delete comes **after the slowest reader has finished** (100 ms is longer than the 50 ms query), so it removes whatever a slow reader put back. The next reader then refills the cache from Postgres, which now holds the new price.

## 7. What this shows

1. **The most common stale cache has no race: a write path that doesn't know about the cache** (section 3). Batch jobs, admin SQL, migrations, another service writing to the same table. With a TTL it heals itself; without one it's wrong forever.

2. **With the delete strategies, readers fill the cache, and a reader can be holding an old price.** Every reader that missed is carrying a price it read up to 50 ms ago. If the cache is emptied while that reader is still busy, the reader puts the old price back. `delete-before` empties it at the worst moment (before the update, 20 of 20). `delete-after` empties it at a better moment, but still too early for a reader that was already mid-query (9–15 of 20).

3. **With `update-cache` and `write-through`, the writers race each other.** The order of the cache writes isn't the order of the database commits (1–5 of 20, and 2–11 in earlier runs).

4. **How often `delete-after` fails depends on how slow reads are and how often one key changes.** This test is extreme: one product changed every ~15 ms, and 50 ms reads. In a typical app a key changes every few minutes, so for any one key it's rare. Across millions of keys and busy hours, it still happens every day.

5. **Deleting again after the slowest read fixed every case seen.** It only covers reads **shorter than the delay**: a reader stuck in a 2-second GC pause would still put an old price back after the second delete.

6. **The TTL limited every stale case.** Whatever the cause, the TTL is the upper bound on how long customers see a wrong price. It's the only protection that also covers causes you don't know about.

7. **A connection-pool limit in my own demo first hid the slow-reader race.** The first version of `getPrice` borrowed a Redis connection from Jedis's pool (default size **8**) and kept it *during* the 50 ms database query. With 10 readers the pool ran out, so writers waited for a free Redis connection, and their `DEL` was delayed until *after* the readers had written their old prices. That accidentally fixed the race: `delete-after` showed 0 of 20 with 10 readers, but 9–15 with 2–5 readers. Since then, each Redis command borrows a connection and returns it immediately, and every reader count behaves the same. The pool then caused a second effect: with `write-through` and `update-cache`, readers never leave Redis, so the 8 connections were always busy and writes measured **16 ms instead of 12**, just from waiting for a free connection. The pool now has 20 connections, one per thread, and writes cost the same for every strategy. Pool sizes and hold times change timing, so they can hide a bug in a test or make one appear in production. It's the same lesson as the `pg-pooling` tutorial.

8. **`write-through` gives the fastest reads and takes all read load off the database.** In this test it served **twice the reads per second** of the delete strategies, and the slow query never ran. Readers never write to Redis, so the reader races (`delete-before`, `delete-after`) can't happen.

9. **But `write-through` keeps the writer race, and without a TTL the result is permanent.** Writers finishing out of order left a wrong price in 1–3 of 20 rounds, and Redis reported it would **never** expire. A write path that skips the cache (section 3, no TTL) does the same. With cache-aside plus a TTL, every mistake heals itself; with `write-through`, mistakes stay until someone writes again.

10. **"Always read from the cache" only works if the cache has every key.** Here each round started with the price already cached. In production keys go missing: Redis restarts without persistence, `maxmemory` eviction, a newly created product, a `SET` that failed after the database commit. Then the read either fails, or falls back to Postgres. A fallback that also fills the cache *is* cache-aside again, with the reader races measured above.

## 8. Production tradeoffs

| Topic | What to know |
|---|---|
| **Always set a TTL** | It's the one protection that covers every cause. A shorter TTL means less staleness but more cache misses and more database load. Choose it based on **how long a wrong value is acceptable**: seconds for prices and stock, minutes for a product description. |
| **Delete or update?** | It's a tradeoff, not a rule. **Delete** (cache-aside): readers rebuild the value, so the write path doesn't need to know how; a delete is safe to retry; and with a TTL every mistake heals itself. But each write causes a burst of slow misses: half the read throughput here. **Update / write-through**: no misses, the fastest reads and no read load on the database. But writers race each other, every write must be able to build the cached value, and without a TTL mistakes never heal. |
| **When write-through fits** | Small data that is read constantly and must always be fast: configuration, feature flags, sessions, counters, leaderboards. Or a key so hot that a burst of misses after each write would hurt the database. Add a version check so an older value can't overwrite a newer one, keep a TTL (even a long one) as a safety net, and have a fallback for missing keys. |
| **Order: write the DB first, then delete** | Deleting first was the worst strategy measured (20 of 20). |
| **Delayed double delete** | It fixed every case here. Run the second delete in the background (a scheduled task or a delay queue), with a delay longer than your slowest normal read (p99). It costs one extra `DEL` per write and a background component to maintain. |
| **Every write path must invalidate** | Batch jobs, admin SQL and other services won't call your delete code. Options: put all writes behind one service, or **change data capture** (for example Debezium reading the Postgres WAL), which deletes cache keys for *every* change, however it was made. |
| **Versions** | Store a version (or `updated_at`) together with the cached value, and only write to the cache if your version is newer than what's there (a small Lua script). This stops an older price from overwriting a newer one, in all the races above, but adds a column and more code. |
| **Don't make decisions from the cache** | Show the cached price on the product page, but read the price from Postgres inside the checkout transaction. A stale *display* is acceptable; a stale *charge* is not. |
| **Monitor** | Track the cache hit rate. Also run a small background check that samples cache keys and compares them with the database; it's the only way to know how often you're really serving stale data. |

## 9. Takeaway

A cache is a second copy of your data, and with cache-aside, **readers write that copy too**. No ordering of "write DB" and "touch cache" is race-free on its own.
- **Cache-aside:** write the DB first, then delete the cache entry, delete it again a little later, and always set a TTL to bound whatever still slips through. You pay with a burst of slow reads after every write.
- **Write-through:** every read is fast and the database sees no reads, but writers can still leave an old value behind, and without a TTL it never heals.

Never use cached values for decisions that must be correct.

## 10. Caveats

- The write rate on one key (every ~15 ms) and the read time (50 ms) are set deliberately high so the races show up within seconds. They show *which* strategies can go wrong, not how often they would in your system.
- The 0–20 ms pause between a write's two steps is artificial, but it's the same for every strategy.
- Readers and writers are threads in one process. On separate servers the race is the same, because it happens between Postgres and Redis, which every server shares.
- The first version of `RaceDemo` stopped readers and writers at the same moment. The last action in a round was then almost always a write with no readers left, which cleaned the cache and hid the races. That's why readers now continue for 200 ms after the writers stop.

## 11. Open questions

- Versioned cache writes (only write if newer): how much code, and do they bring every strategy to 0?
- How long must the second delete wait when reads have a long tail (for example a 1% chance of a 500 ms read)?

## 12. Commands to reproduce

```bash
docker compose up -d
run() { mvn -q exec:java -Dexec.mainClass=demo.$1 -Dexec.args="$2"; }
run BasicDemo normal
run BasicDemo "forgotten 10"
run BasicDemo "forgotten 0"
run RaceDemo write-through
run RaceDemo update-cache
run RaceDemo delete-before
run RaceDemo delete-after
run RaceDemo delete-twice

# One write in slow motion: <strategy> <warm|cold cache> <ms of extra transaction work>
run TraceDemo "delete-before warm 0"
run TraceDemo "delete-before warm 10"
run TraceDemo "delete-after warm 0"
run TraceDemo "delete-after cold 0"
```
