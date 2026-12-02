# Stale cache after an update

Cache-aside with Redis in front of Postgres: why it makes reads fast, and the four ways an update can leave the cache showing the wrong price.

```
  readers ──► Redis :6381 ── miss ──► Postgres :5436  (slow query, 50 ms)
                  ▲                        │
                  └──── put it in cache ◄──┘

  writers ──► Postgres (UPDATE price) + Redis (update or delete the cached price)
```

- [Shop.java](src/main/java/demo/Shop.java): the application code. `getPrice` is the cache-aside read, and `updatePrice` has four write strategies.
- [BasicDemo.java](src/main/java/demo/BasicDemo.java): the cache working, and a write path that forgets the cache.
- [RaceDemo.java](src/main/java/demo/RaceDemo.java): 10 readers and 2 writers on one product, in 20 rounds. Counts how often the cache ends up wrong.
- [TraceDemo.java](src/main/java/demo/TraceDemo.java): one reader and one price change, every step printed with a timestamp.

## Run it

```bash
docker compose up -d            # Postgres (with a products table) + Redis
run() { mvn -q exec:java -Dexec.mainClass=demo.$1 -Dexec.args="$2"; }

# 1. Cache-aside working: 55 ms from the DB, 0.3 ms from the cache
run BasicDemo normal

# 2. Someone updates the DB with plain SQL: stale until the TTL ends, or forever with no TTL
run BasicDemo "forgotten 10"
run BasicDemo "forgotten 0"

# 3. Concurrent reads and writes: which write strategy leaves a stale cache, and how fast are the reads?
run RaceDemo write-through
run RaceDemo update-cache
run RaceDemo delete-before
run RaceDemo delete-after
run RaceDemo delete-twice

# 4. One write in slow motion, every step printed with its time
run TraceDemo "delete-before warm 10"   # writer deletes, then commits 10 ms later: a reader caches the old price
run TraceDemo "delete-after cold 0"     # reader is mid-query when the price changes: it caches the old price after the delete

docker compose down
```

Look at the cache by hand:
```bash
docker compose exec redis redis-cli GET product:1:price
docker compose exec redis redis-cli TTL product:1:price
docker compose exec postgres psql -U demo -d demo -c "SELECT * FROM products"
```

Results and explanations: [OBSERVATIONS.md](OBSERVATIONS.md).
