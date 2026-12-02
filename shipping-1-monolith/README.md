# Shipping each order once, on one server

A customer has paid, and the app must ask an outside warehouse to ship the order. The app can crash at any moment. If it crashes after the warehouse creates a shipment but before the app saves that, **how does it avoid losing the order or shipping it twice?**

This is phase 1 of 4. **New to the project? Start with [WALKTHROUGH.md](WALKTHROUGH.md).** It explains each server, endpoint and file, then goes through the code. The design for the whole series is in [shipping-design.md](../shipping-design.md).

```
order client ──► checkout API
(10 a second)        │ one transaction: order + job
     │               ▼
     │       Postgres (port 5442): orders, jobs, shipments
     │               ▲
     │               │ claim / save result (short transactions)
     │            4 workers ── HTTP, key "ship-order-0001" ──► fake warehouse (port 8119)
     ▼                                                                   │
orders.txt                                                requests.txt, shipments.txt

checker compares: the client's results ↔ Postgres ↔ the warehouse's own files
```

The app is on port 8111. The checkout API and workers run in one process. The client, warehouse and checker run as separate processes.

| File | What it does |
|---|---|
| [App.java](src/main/java/demo/App.java) | Takes its port, recovers unfinished jobs, starts the workers, then accepts orders |
| [CheckoutHandler.java](src/main/java/demo/CheckoutHandler.java) | The checkout API. The mode decides when the warehouse is called |
| [Worker.java](src/main/java/demo/Worker.java) | Claims a job, calls the warehouse, then saves the result |
| [Database.java](src/main/java/demo/Database.java) | All of the app's SQL |
| [WarehouseClient.java](src/main/java/demo/WarehouseClient.java) | Calls the warehouse, with a 5-second limit on the whole call |
| [PausePoint.java](src/main/java/demo/PausePoint.java) | Pauses the app at a chosen point, so a script can kill it there |
| [FakeWarehouse.java](src/main/java/demo/FakeWarehouse.java) | The outside warehouse. Keeps its own records |
| [OrderClient.java](src/main/java/demo/OrderClient.java) | Sends orders on a fixed schedule and measures the replies |
| [Checker.java](src/main/java/demo/Checker.java) | Finds lost, duplicate, missing and other problem orders, using its own SQL |
| [init.sql](init.sql) | The three tables |

## Run it

You need Docker, Java 21, Maven and `curl`. Each script builds the code and starts Postgres if needed. It only stops processes it started, and saves every run in a new folder under `results/`.

**Run one script at a time.** They share the same database and ports, and each one empties the tables before it starts (except `warehouse-test.sh`, which doesn't use the database). If ports 8111 or 8119 are in use, they stop before touching any data.

### 1. Check the tools first

```bash
./warehouse-test.sh   # does the same key really create only one shipment?
./checker-test.sh     # does the checker find every problem in made-up records?
```

Both must end with `RESULT: PASS`. Otherwise, you can't trust the other results.

### 2. Baselines and slow warehouse

```bash
./load.sh save-first 100 60       # baseline: checkout calls the warehouse
./load.sh queue 100 60            # baseline: checkout saves a job
./load.sh save-first 3000 60      # test 1: checkout calls a slow warehouse
./load.sh queue 3000 90 60        # test 3: the same slow warehouse, with a queue. It's slow for 60 s, then recovers
```

### 3. Crash the app

```bash
./crash.sh save-first order between-steps     # test 2: the order never ships
./crash.sh ship-first order between-steps     # test 2: a shipment without an order

./crash.sh queue none after-shipment          # test 4: no key, so it ships twice
./crash.sh queue attempt after-shipment       # test 4: a new key for each attempt, so it ships twice
./crash.sh queue order after-shipment         # test 4: the same key every time, so it ships once
```

The first four of these are **meant to end with `RESULT: FAIL`**, because the checker should find the problem each one creates. The last one should pass.

### 4. Lose a reply without crashing

```bash
./timeout.sh none     # test 5: the request the app gave up on ships the order again, so it ships twice. Also meant to FAIL
./timeout.sh order    # test 5: the same key, so it ships once
```

### 5. Crash the finished version at every point

Each run sends the same order again after the restart. They should all pass:

```bash
for point in before-commit before-reply before-call during-call after-shipment mid-save after-done; do
  ./crash.sh queue order $point resend
done
```

### What the results mean

| Result | Meaning |
|---|---|
| **PASS** | Every check passed |
| **FAIL** | The checker found at least one problem |
| **INCOMPLETE** | Work was still running, so more shipments could still appear |
| **INVALID** | The test didn't really happen. For example, the warehouse never got a second request |

A single shipment only shows that the key worked if the warehouse got the request twice. Tests that rely on this print `Valid run`, or they're marked INVALID.

For the results in OBSERVATIONS.md, every case was run three times.

## What's in a results folder

| File | What's in it |
|---|---|
| `checker.txt` | The checker's report. **Start here** |
| `requests.txt` | The warehouse's record of each request: number, time, order, key |
| `shipments.txt` | The warehouse's record of each shipment: ID, order, key, request number, time |
| `orders.txt` | The client's record of each order: ID, when it was due (ms), reply, latency (ms) |
| `queue.txt` | Queue mode load tests: seconds since the first order, waiting, running, done, and the age in seconds of the oldest job that's never been claimed (recorded about once a second) |
| `client.txt`, `client-1.txt`, `client-2.txt` | Latency summary. Crash tests have one for each time the order was sent |
| `app.log`, `app-1.log`, `app-2.log` | App output. Crash tests have one from before the crash and one from after |
| `crash.txt` | When the app was killed |

`results/analysis/` has the small scripts used to investigate surprises, along with their output. They cover the 40 ms delay, how quickly the backlog cleared, the test 5 and `during-call` timelines, and the bad order ID. Earlier runs are in `results/before-nodelay/` and `results/before-review/`. Those two folders were made by older versions of the code, so don't mix their numbers with the final ones.

You can check the analysis with these commands. The Python scripts only read saved results. The `.sh` scripts start the system, so run them one at a time:

```bash
python3 results/analysis/timing.py results/load-save-first-3000ms/run-1 20      # extra time per call, when all 20 checkout threads are busy
python3 results/analysis/timing.py results/load-save-first-100ms/run-1 0        # 0 = not all busy, so it uses checkout latency instead
python3 results/analysis/drain.py results/load-queue-3000ms-then-normal/run-1   # how fast the backlog cleared, over its first 12 s
python3 results/analysis/late-shipment.py results/timeout-none/run-1            # when each request arrived and each shipment was created
results/analysis/diagnose-40ms.sh default                                       # the 40 ms test. Run it again with "nodelay" to compare. Run any script above first, so the code is built
results/analysis/bad-order-id.sh my-run                                         # the bad order ID, saved under this name
results/analysis/walkthrough.sh                                                 # follows one order step by step. WALKTHROUGH.md uses run-1
```

Look at the queue yourself during or after a run:

```sql
-- docker compose exec postgres psql -U demo -d demo
SELECT status, count(*) FROM jobs GROUP BY status;
SELECT order_id, status, attempt FROM jobs WHERE attempt > 1;   -- claimed more than once, so worth checking with the warehouse
SELECT * FROM shipments WHERE order_id = 'order-0001';          -- only what we know about. The warehouse may have more
```

Results and explanations: [OBSERVATIONS.md](OBSERVATIONS.md). Clean up with `docker compose down -v`.
