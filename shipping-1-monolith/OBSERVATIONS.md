# Observations: shipping each order once, on one server

How do you ship each paid order exactly once if the app can crash at any moment, and it can't always tell whether the warehouse has already shipped it?

The predictions below were saved before their code was written or run. Copies with checksums are in [results/](results/). The results come after them, including the ones that didn't match at first.

## Setup

| | |
|---|---|
| Machine | AMD Ryzen 5 7500F: 6 physical cores (12 hardware threads), WSL2. Everything below runs on it |
| Database | Postgres 17 in Docker on port 5442, default settings (`READ COMMITTED`, `synchronous_commit` on) |
| App | Java 21.0.13.1 on port 8111. The checkout API has 20 threads, with up to 10 database connections (HikariCP 6.2.1, pgjdbc 42.7.5). In queue mode, the same process runs 4 workers. Every warehouse call has a 5-second limit |
| Warehouse | A separate process on port 8119. It normally takes 100 ms, or 3 s when slow. It keeps its own records and remembers keys in memory. `TCP_NODELAY` is on (see observation 11) |
| Load | 10 orders a second on a fixed schedule (open loop), with a thread for each order. Latency is measured from when each order was due |
| Crashes | A real `kill -9` on the app. The app pauses itself at the chosen point so the timing is repeatable. The exception is `during-call`, where the script waits until the warehouse has recorded the request |
| Runs | Every case ran three times on the final code: 54 runs. Earlier runs are in `results/before-nodelay/` (before the 40 ms fix) and `results/before-review/` (before the review's fixes) |

Three tables keep three things separate: `orders` (what the customer bought), `jobs` (the work to do) and `shipments` (every shipment ID the warehouse has told us about).

---

## Predictions

They don't include database time or other overhead. The setup: 10 orders/s, 20 checkout threads and 4 workers. Each warehouse call has a 5-second limit. The warehouse takes 100 ms normally and 3 s when slow.

### Baselines (100 ms warehouse, 60 seconds)

- **`save-first`:** checkout takes at least 100 ms, because it waits for the warehouse.
- **`queue`:** checkout is faster, because it doesn't wait for the warehouse.
- Every check passes in both modes.

### Test 1: direct checkout with a slow warehouse (`save-first`, 3 s, 60 seconds)

Each group of 20 orders takes 2 seconds to arrive, but keeps all 20 threads busy for 3 seconds. Each group therefore waits 1 second longer than the one before it. Over 30 groups, the wait grows from 0 to 29 seconds, before the 3-second call.

| | Prediction |
|---|---|
| Average latency | 17.5 s |
| p95 latency | 31 s |
| p99 and worst latency | 32 s |
| Unanswered orders 60 s after the start | About 220: 20 being handled and about 200 waiting |
| Confirmed orders | All 600, and every check passes |

### Test 2: crash between the two direct steps

| Mode | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `save-first` | 0 | 0 | MISSING |
| `ship-first` | 1 | 1 | UNEXPECTED and NOT SAVED |

### Test 3: a queue with a slow warehouse (`queue`, 3 s for 60 seconds, then 100 ms for 30 seconds)

| | Prediction |
|---|---|
| Checkout latency in the first 60 s | Close to the `queue` baseline |
| Jobs after 60 s | About 516 waiting and 4 running |
| Longest wait for a first claim | About 52–55 s, just under the 60-second target |
| Time to clear the backlog once the warehouse is back to normal | 17–21 s, depending on whether workers have just started another slow call |
| Result | Every check passes |

### Test 4: crash after the warehouse replies (point D)

| Key | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `none` | 2 | 2 | DUPLICATE, and `SHP-0001` is NOT SAVED |
| `attempt` | 2 | 2 | DUPLICATE, and `SHP-0001` is NOT SAVED |
| `order` | 2, with the same key | 1 | PASS |

### Final check: crash the finished version at every point, then send the same order again (`queue`, `order` key)

Each run should end with one order, one job and one shipment, and every check should pass.

| Crash point | Warehouse requests | Final attempt number |
|---|---|---|
| **A** `before-commit` | 1 | 1 |
| **B** `before-reply` | 1 | 1 |
| **C** `before-call` | 1 | 2 |
| **D** `after-shipment` | 2 | 2 |
| **E** `after-done` | 1 | 1 |

## Predictions added after the review

**Written on 2026-11-30, after the first full set of tests and a review, but before any of this code was written or run.** The review found that nothing tested a lost reply, and that two crash moments weren't covered. The earlier predictions haven't changed.

### Test 5: the reply never arrives in time (`queue`, no crash)

The first request takes 6 s, longer than the 5-second limit. Once it reaches the warehouse, the delay drops to 100 ms, so the retry is quick.

1. At 5 s, the app gives up and puts the job back, and a worker tries again straight away (attempt 2).
2. At about 5.1 s, the second request creates `SHP-0001`. The app saves it and finishes the job.
3. **At 6 s, the first request finishes waiting, although the app has stopped listening.** Without a key, it creates a second shipment. With the order key, it doesn't.

| Key | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `none` | 2 | 2 | DUPLICATE, and the later `SHP-0002` is NOT SAVED |
| `order` | 2, with the same key | 1 | PASS |

In the `none` case, the job is done about a second **before** the duplicate exists. Waiting for the warehouse to have no active requests should stop the checker from passing too early. The app's log must say `no reply within 5 s`, or the run is INVALID.

### Two more crash points in the final check (`queue`, `order` key, then the same order is sent again)

| Crash point | When the app is killed | Warehouse requests | Final attempt number | Shipments |
|---|---|---|---|---|
| `during-call` | While the warehouse is handling the request (3 s delay). The retry arrives while the first request is still running | 2, with the same key | 2 | 1 |
| `mid-save` | The shipment ID has been inserted, but the transaction hasn't committed | 2, with the same key | 2 | 1 |

Like the other final checks, each run should end with one order, one job and one shipment.

### Bad order IDs

Before the fix, one order with a space in its ID stopped the app, and stopped it again after both restarts. After the fix, that ID gets a 400 and a `GET` gets a 405. Neither saves anything. The app keeps running, and the next order ships.

---

# Results

## The test tools

Nothing else can be trusted unless these pass, so they were tested first:

| Tool | Checks passed | What they cover |
|---|---|---|
| Fake warehouse (`warehouse-test.sh`) | 10 of 10 | Two requests at once with the same key create one shipment. Without a key, they create two. The same key with a different address gets a 422 |
| Checker (`checker-test.sh`) | 21 of 21 | Made-up records containing every kind of problem, an ID saved for the wrong order, correct records, work still running, and no records at all |

## Baselines, test 1 and test 3: a slow warehouse

Checkout latency, for orders due in the first 60 seconds (range of three runs):

| Case | Average | p95 | p99 | Worst | Confirmed |
|---|---|---|---|---|---|
| Baseline `save-first` (100 ms) | 110 ms | 111–112 ms | 124–128 ms | 527–535 ms | 600 of 600 |
| Baseline `queue` (100 ms) | 6 ms | 7 ms | 11–19 ms | 366–394 ms | 600 of 600 |
| **Test 1:** `save-first`, slow warehouse (3 s) | **17.7 s** | 31.2 s | 32.2 s | 32.6–32.8 s | 600 of 600 |
| **Test 3:** `queue`, slow warehouse (3 s) | **6 ms** | 7–8 ms | 9–13 ms | 359–382 ms | 900 of 900 |

Every check passed in all 12 runs, and the warehouse never got a repeated request. In the baselines, the worst times are all from the first few orders, probably while the programs were still starting up. After the first five orders, the worst in each baseline run was 126–129 ms for `save-first` and 15–22 ms for `queue`.

**Test 1:** 220 orders were unanswered after 60 seconds in every run, exactly as predicted.

**Test 3**, when the warehouse was slow for 60 seconds and then went back to 100 ms:

| | Predicted | Measured (three runs) |
|---|---|---|
| Jobs waiting / running, in the last sample before 60 s | About 516 / 4 | 517, 522, 520 / 4 |
| Longest wait for a first claim (sampled about every 1.2 s) | 52–55 s | 51.8, 52.2, 51.9 s |
| Shipping rate in the first 12 s of clearing the backlog | 40 jobs/s, without overhead | 37.6, 37.7, 37.8 jobs/s (about 106 ms per job for each worker) |
| Time to clear the backlog after the warehouse recovered (at about 60.2 s) | 17–21 s | About 17.5–19.8 s: between samples at 78.4 and 79.7 s, 77.7 and 78.9 s, and 78.8 and 80.0 s |

"Cleared" means the first sample after 61 s where the oldest unclaimed job had waited less than 1 second (see observation 11).

## Test 2: crash between the two direct steps

| Mode | Runs | Warehouse requests | Shipments | Checker report |
|---|---|---|---|---|
| `save-first` | 3 | 0 | 0 | MISSING: 1 |
| `ship-first` | 3 | 1 | 1 | UNEXPECTED: 1, NOT SAVED: 1 |

Every run matched its prediction.

## Test 4: crash after the warehouse replies

| Key | Runs | Warehouse requests | Shipments at the warehouse | Shipments in our database | Checker report |
|---|---|---|---|---|---|
| `none` | 3 | 2 | **2** | 1 | DUPLICATE: 1, NOT SAVED: 1 (`SHP-0001`) |
| `attempt` | 3 | 2 | **2** | 1 | DUPLICATE: 1, NOT SAVED: 1 (`SHP-0001`) |
| `order` | 3 | 2, with the same key | **1** | 1 | PASS |

Every run matched its prediction, and all nine were valid: the warehouse really did get the request twice. This is the report from a run without a key:

```
DUPLICATE: 1   (the warehouse has more than one shipment for an order)
  order-0001 has 2 shipments: SHP-0001, SHP-0002
NOT SAVED: 1   (the warehouse has a shipment ID that we haven't saved for that order)
  SHP-0001 for order-0001
Requests for order-0001:
  request 1   key: none   created SHP-0001, NOT SAVED in our database
  request 2   key: none   created SHP-0002, saved in our database
  Likely cause: the app didn't send a key
RESULT: FAIL
```

## Test 5: the reply never arrives in time

| Key | Runs | Warehouse requests | Shipments at the warehouse | Shipments in our database | Checker report |
|---|---|---|---|---|---|
| `none` | 3 | 2 | **2** | 1 | DUPLICATE: 1, NOT SAVED: 1 (`SHP-0002`) |
| `order` | 3 | 2, with the same key | **1** | 1 | PASS |

Every run matched its prediction. These are the warehouse's own timestamps from a run without a key ([all six timelines](results/analysis/late-shipment-output.txt)):

```
0.00 s  request 1 arrives, key: none
4.99 s  request 2 arrives, key: none        ← the app gave up on request 1 and tried again
5.09 s  SHP-0001 created by request 2       ← the job is finished soon after this
6.01 s  SHP-0002 created by request 1       ← nobody is waiting for this reply any more
```

## Final check: kill the finished version at seven points (`queue`, `order` key)

After each restart, the same order is sent again. There were three runs at each point:

| Crash point | Orders / jobs / shipments | Warehouse requests | Final attempt | Jobs recovered at restart | First and second reply to the client | Result |
|---|---|---|---|---|---|---|
| **A** `before-commit` | 1 / 1 / 1 | 1 | 1 | 0 | none, 201 | 3 of 3 pass |
| **B** `before-reply` | 1 / 1 / 1 | 1 | 1 | 0 | none, 200 | 3 of 3 pass |
| **C** `before-call` | 1 / 1 / 1 | 1 | 2 | 1 | 201, 200 | 3 of 3 pass |
| `during-call` | 1 / 1 / 1 | 2, with the same key | 2 | 1 | 201, 200 | 3 of 3 pass |
| **D** `after-shipment` | 1 / 1 / 1 | 2, with the same key | 2 | 1 | 201, 200 | 3 of 3 pass |
| `mid-save` | 1 / 1 / 1 | 2, with the same key | 2 | 1 | 201, 200 | 3 of 3 pass |
| **E** `after-done` | 1 / 1 / 1 | 1 | 1 | 0 | 201, 200 | 3 of 3 pass |

Every run matched its prediction. Only A and B really lost the reply. At the other points, the client already had its 201, so sending the order again only simulates a lost reply. In the three `during-call` runs, the retry arrived 0.57–0.76 s after the first request, which finished at about 3.0 s. The two requests with the same key were therefore running at the same time ([timelines](results/analysis/during-call-output.txt)).

## A bad order ID

`PUT /orders/a%20b` sends an order whose ID is `a b`, followed by a `GET` and a normal order ([before](results/bad-order-id/before-fix/run-1/output.txt), [after](results/bad-order-id/after-fix/run-2/output.txt)):

| | Before the fix | After the fix |
|---|---|---|
| `PUT /orders/a%20b` | 201 | 400, nothing saved |
| `GET /orders/from-a-get` | 201, and it created an order | 405, nothing saved |
| The app | Stopped, then stopped again after both restarts | Keeps running |
| `order-0001`, a normal order | Claimed 3 times, never finished | Done on attempt 1 |

I reproduced this once before the fix and tested the fix twice. Both times, the statuses, saved rows and app behaviour were what I expected. This script doesn't use the checker. After the first of those two runs, the script itself finished without stopping the app, which was a separate bug in the script (see observation 11).

---

# What the numbers show

1. **Calling the warehouse during checkout makes customers wait for it.** With a 3-second warehouse, 20 threads can handle 20 ÷ 3 ≈ 6.7 orders a second, but 10 arrive. Each group of 20 orders waits about a second longer than the one before it, so the wait kept growing for as long as orders kept coming. Average checkout latency rose from 110 ms to 17.7 s, even though every order was eventually confirmed and shipped.

2. **A queue moves the wait. It doesn't add capacity.** Checkout latency barely changed: 6 ms on average, the same as the queue baseline. But four workers making 3-second calls could only ship about 1.3 orders a second. After 60 seconds, about 520 jobs were waiting, and the oldest unclaimed one had waited about 52 seconds. That's just inside the 60-second target. At this rate, the warehouse only had to stay slow for about 70 seconds before orders started missing it (a calculation, not a measurement). Checkout latency wouldn't have shown the problem, but the oldest job's age did.

3. **Neither order of two separate steps is safe.** Saving the order first left an order that never shipped. Calling the warehouse first left a shipment for an order we'd never saved. Our transaction can't include the warehouse, so a crash between the two steps leaves them out of step whichever comes first. Saving the order and its job in one transaction works because both rows are in the same database. If the app crashes, either both exist or neither does.

4. **Retrying without a stable key ships the order twice.** At point D, the warehouse had created the shipment, but the app crashed before saving that. Recovery correctly put the job back, because nothing in Postgres could show that it had already shipped. Without a key, the retry looked like a new request. Retrying stops orders being lost, but makes duplicates possible. **The key is what makes retrying safe.**

5. **In this test, a new key for each attempt was as bad as no key.** To the warehouse, `ship-order-0001-attempt-1` and `ship-order-0001-attempt-2` are two separate requests. The key has to describe what should happen once (shipping this order), not the attempt to do it.

6. **Our database can't show every duplicate.** In test 4's failed runs, Postgres had one order, one finished job and one shipment, which looks perfectly correct. The warehouse had two. Our database never learned about `SHP-0001`, because the app crashed before it could save the ID, so no query on our tables could find it. That's why the checker counts duplicates using only the warehouse's records. It's also why `shipments` can hold more than one row per order: a unique `order_id` wouldn't stop the warehouse shipping twice, only stop us recording it. Phase 2 will show a case where our own table can catch a duplicate.

7. **A timeout means "unknown", not "failed".** In test 5, the app gave up after 5 seconds and shipped the order on its second try. About a second after that, the request it had given up on **created another shipment**. Giving up only stopped the app waiting; it didn't stop the warehouse. The `during-call` test shows the same thing after a crash: the app that sent the request was gone, but the warehouse still created the shipment. The timing matters for checking too. The duplicate appeared about 0.9 s after the retry created its shipment. The job should have been finished in between, although we didn't record exactly when. A check in that gap could have passed. The scripts wait until the warehouse has no active requests for exactly this reason.

8. **The attempt number counts claims, not warehouse calls.** At point C, the job finished on attempt 2 but the warehouse only got one request, because the first attempt crashed before making its call. The claim is saved before the call, so the number is never lower than the number of calls our code made. That matters in phase 3, when attempts have a limit.

9. **The finished version passed at all seven crash points, in all 21 runs.** At each point, one of these covers it:
   - **Before the commit (A):** nothing was saved, so it's safe for the client to send the order again.
   - **After the commit (B and C):** the job is in Postgres. At B it's still waiting, and at C startup recovery puts it back.
   - **After the request has reached the warehouse (`during-call`, D and `mid-save`):** recovery puts the job back, and the same key means the warehouse still creates only one shipment.
   - **After the result is saved (E):** there's nothing left to do.

   `mid-save` also shows why the shipment ID and the job's `done` status are saved in one transaction. The crash undid both, and the retry saved both again. The two requests in `during-call` overlapped, so this also relies on the warehouse handling simultaneous requests with the same key correctly. `warehouse-test.sh` checks that separately.

10. **One bad input could stop the whole shop.** A review found that checkout accepted any order ID, but the worker put it straight into a URL. An ID with a space caused an unexpected error, and the app stops on those so that a worker can't die unnoticed. Recovery then put the job back at the front of the queue, so the app crashed again after every restart. `order-0001`, a healthy order, was claimed three times but never finished. Checking IDs at checkout fixes this particular cause. **But any job that always causes an unexpected error would still do the same thing.** Phase 3 is about that problem.

11. **The test tools can be wrong too.** Several problems came from the tests, not the app:
    - **An extra 40 ms.** Test 1 was first measured at an average of 18.25 s, against a prediction of 17.5 s. The warehouse's timestamps showed 47.6 ms of extra time per call outside its own work, compared with about 6 ms in the baseline. In a separate comparison, turning on `TCP_NODELAY` for the warehouse alone cut that to **4.9 ms** (three runs each way, using the code from before the review). The final test 1 runs show 5.6–5.9 ms. The baseline figure is worked out differently, so it's only a rough comparison. Java's `HttpServer` leaves it off by default, so Nagle's algorithm can hold back part of a reply until the earlier part is acknowledged. Delayed ACKs are probably the other half of the cause, but I didn't capture network packets. I also don't know why the 100 ms baseline wasn't affected.
    - **A wrong way to measure when the backlog cleared.** I first waited for exactly zero waiting jobs, which made one run look several seconds slower than the others. But even without a backlog, 44–52% of the samples in the final queue baselines showed a job waiting. After the first 5 seconds, none had waited more than 0.1 s. Using the oldest job's age instead, all the runs agreed.
    - **A pass that proved nothing.** With no orders at all, the old checker would have reported PASS. The review found this by reading the code, and the old version was never run that way. It now reports INVALID, and `checker-test.sh` tests this. The scripts also mark a run INVALID if a test needed a repeated request and didn't get one, or if an order wasn't confirmed in a load test or when it was sent again.
    - **A test that left the app running.** The bad-ID script started the app inside a pipeline. Bash ran that in a subshell, so the main script never got the process ID and didn't stop the app. The new port check stopped the next tests before they touched any data. Without it, the leftover app's workers could have claimed their jobs.

12. **Startup probably explains most of why test 1's worst latency was 0.6–0.8 s above its prediction.** In every run, the slowest order was `order-0581`, the first order in the last group. `order-0001` took 0.44–0.50 s longer than its 3-second call, probably because the programs were still starting up. A delay to the first order would also delay the first order in each later group. About 6 ms of extra time per call, over 30 calls in a row, adds another 0.17–0.18 s. **That leaves 33–171 ms per run unexplained**, and I didn't test the startup explanation separately.

---

# Claims and evidence

| Claim | Code | Evidence |
|---|---|---|
| Direct checkout waits for the warehouse, and its delay grows | [CheckoutHandler.java](src/main/java/demo/CheckoutHandler.java) | `results/load-save-first-3000ms/` |
| A queue keeps checkout fast, but the backlog still grows | [CheckoutHandler.java](src/main/java/demo/CheckoutHandler.java), [Worker.java](src/main/java/demo/Worker.java) | `results/load-queue-3000ms-then-normal/` (`client.txt` and `queue.txt`) |
| Neither order of the two direct steps is safe | [CheckoutHandler.java](src/main/java/demo/CheckoutHandler.java) | `results/crash-save-first-order-between-steps/`, `results/crash-ship-first-order-between-steps/` |
| In these tests, using the same key on every attempt prevented a second shipment. The `none` and `attempt` settings didn't (`attempt` was only tested in test 4) | [WarehouseClient.java](src/main/java/demo/WarehouseClient.java) | `results/crash-queue-*-after-shipment/`, `results/timeout-*/` |
| Our database can look correct when the warehouse has shipped twice | [Checker.java](src/main/java/demo/Checker.java) | `results/crash-queue-none-after-shipment/` (`checker.txt`) |
| A request can create a shipment after the app has given up, or is gone | [WarehouseClient.java](src/main/java/demo/WarehouseClient.java), [timeout.sh](timeout.sh) | `results/analysis/late-shipment-output.txt`, `results/analysis/during-call-output.txt` |
| The finished version passes at all seven crash points | [Database.java](src/main/java/demo/Database.java), [App.java](src/main/java/demo/App.java) | `results/crash-queue-order-*-resend/` |
| One bad order ID could keep stopping the app | [CheckoutHandler.java](src/main/java/demo/CheckoutHandler.java) | `results/bad-order-id/` |
| The fake warehouse's TCP setting added about 40 ms per call | [common.sh](common.sh) | `results/diagnosis-40ms/`, `results/analysis/timing-output.txt` |
| A `LIMIT 1 ... FOR UPDATE` CTE isn't inlined, so it can't run more than once | [Database.java](src/main/java/demo/Database.java) | [Postgres 17 planner source](https://github.com/postgres/postgres/blob/REL_17_STABLE/src/backend/optimizer/plan/subselect.c), and the warning in [Oban's source](https://github.com/oban-bg/oban/blob/main/lib/oban/engines/basic.ex). Not tested here |
| Java 21's own request timeout doesn't cover the response body | [WarehouseClient.java](src/main/java/demo/WarehouseClient.java) | [OpenJDK 21 source](https://github.com/openjdk/jdk21u/blob/master/src/java.net.http/share/classes/jdk/internal/net/http/MultiExchange.java). Not tested here |
| By default, Java doesn't resend a `POST` the server may have processed. Over HTTP/1.1, it only resends one if it couldn't connect | [WarehouseClient.java](src/main/java/demo/WarehouseClient.java) | The same source. In the load tests, every order reached the warehouse exactly once |
| Providers can forget idempotency keys | – | [Stripe's docs](https://docs.stripe.com/api/idempotent_requests): API v1 keys can be removed once they're at least 24 hours old. Not tested until phase 3 |

The OpenJDK and Oban links follow their latest code. Pin exact versions and check them again before publishing.

---

# In production

**What to configure**
- Save the order and its job in the same transaction.
- Use an idempotency key that describes the action (`ship-` plus the order ID), never the attempt. Check how long your provider remembers keys, whether it saves failed responses too, and what it does with simultaneous requests.
- Limit the **whole** call, including the response body. Make sure the limit matches what your HTTP client really does.
- Save every shipment ID you receive, in a table that can hold more than one per order. Keep it separate from `jobs`, which you'll eventually clean up.
- Check input before saving it, especially anything a worker will use in a URL or header. A bad job doesn't go away when the app restarts.
- Only use "take back every running job at startup" if you're certain just one copy is running. Even a normal deploy can briefly run two. Phase 2 replaces this with leases.
- Find out whether your HTTP client, proxies or service mesh resend requests themselves. If they do, they need the same key too.

**What can go wrong**
- An order that never ships, or a shipment without an order (test 2).
- A duplicate your database can't show (tests 4 and 5), including one that may appear after the job has finished.
- A backlog that never shows up in checkout latency (test 3).
- A bad job that stops the app after every restart (observation 10).
- A check that passes because it ran too early, or because there was nothing to check (observations 7 and 11).

**What to monitor**
- The age of the oldest unclaimed job, compared with your target. Checkout latency won't show a growing backlog.
- Jobs that have been `running` for too long. They no longer count as unclaimed, so the first alert won't catch them.
- Timeouts, and jobs with more than one attempt. They might have shipped twice, so check them first. Don't rely on this list alone: a proxy could have repeated a request without our attempt number changing.
- **A regular comparison with the provider's complete records**, matched by your order ID. It's the only check here that finds every kind of duplicate. Wait until calls that could still be running have finished, recheck recent orders, and alert someone about every duplicate. Before choosing a provider, make sure it can give you complete records that include your order IDs.
- How often the app restarts. Repeated restarts may mean a bad job keeps crashing it.

## Takeaway

You can't include another company's system in your database transaction, so you can't always tell whether a call worked. Save the work before you make the call, so a crash can't lose it. Retry until you get an answer, and send the same key every time. As long as the provider remembers the key and handles it correctly, retries won't create a second shipment. Then compare your records with the provider's, because your own database can look completely correct when a customer has been sent two parcels.

## Caveats

- **This is one machine with a fake warehouse.** There's no real network, so connection failures halfway through a request weren't tested. The warehouse never restarts, and remembers keys for as long as it runs. Real providers forget them eventually (phase 3).
- **Crash and timeout tests use one order at a time.** Many orders in progress during a crash weren't tested, and neither were two simultaneous checkout requests for the same order.
- **Startup recovery has two known gaps that weren't tested.** It can't tell whether another copy is running on a different machine. If the app dies just after sending a claim, Postgres could also commit it after recovery has run, leaving that job `running` until the next restart. Phase 2's leases address both.
- **A Postgres crash or restart wasn't tested.**
- **The checker doesn't compare addresses**, so it wouldn't notice a shipment sent to the wrong one. The warehouse rejects a repeated key with a different address, but a first request with a wrong address would go through.
- **These timings are specific to this machine.** Everything shares the same 6 physical cores. The load is light, so these tests don't show how much this queue can handle. There's no index for finding waiting jobs, because no test creates more than 900. A busy queue would need one.
- **The first few orders in each load test are slower**, probably because the programs are still starting up. They're included in the results.
- **Some checks rely on the source code, not a test.** These are Java's timeout and `POST` behaviour, and how Postgres handles the claim query.

## Open questions

- Can we trigger a claim that commits after startup recovery has run? How often could that happen in practice?
- What happens if Postgres restarts while a worker is calling the warehouse?
- What happens when the provider has forgotten the key by the time we retry? (Phase 3)
- Why did the missing `TCP_NODELAY` setting slow down the 3-second calls but not the 100 ms ones? Capturing network packets would show it.

## How to reproduce

Every test and analysis command is in the [README](README.md). Run `./warehouse-test.sh` and `./checker-test.sh` first, then each test three times. The design is in [shipping-design.md](../shipping-design.md).
