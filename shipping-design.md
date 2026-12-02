# Order shipping: agreed design

The design for the four-phase series that replaces `pg-queue`. The high-level design and phase 1's low-level design were agreed on 2026-11-30. A review of the finished phase 1 led to a few changes, listed at the end. Each later phase's low-level design is added here once it's agreed.

## The concept

**How do you make something happen exactly once across separate systems, when any of them can fail and you can't always tell whether it happened?**

Save the work so it isn't lost, retry it until you know the result, and make repeats safe. This is often called *effectively once*. Queues, leases and Kafka are the tools, not the topic. Experiments that don't serve this concept are left out.

## The rules

A customer has already paid, and the app must ask an outside warehouse to ship the order. A **paid order** is one saved in `orders`.

1. **Nothing is lost:** every order checkout confirms is saved and leads to a shipping job.
2. **Nothing ships twice:** the warehouse creates at most one shipment per order.
3. **Nothing gets stuck:** once a failure is over, each order ships or goes to the dead-letter queue (phase 3) for someone to check.

Rules 1 and 2 must hold even during failures. Rule 3 applies once Postgres, the warehouse, at least one worker and (in phase 4) Kafka are running again.

**In scope:** killed and frozen processes, a slow or unavailable warehouse, lost replies, bad jobs, Kafka outages and repeated events.
**Out of scope:** payments, cancellations, address changes, losing committed database data, and the warehouse or Kafka losing data.

## The four phases

| Phase and folder | Main question | What breaks | What fixes it |
|---|---|---|---|
| **1. One server** (`shipping-1-monolith`) | How do you ship each order once if the app can crash at any moment? | Slow calls block checkout; crashes lose or repeat work | Save the order and job together; use the order ID as the key; recover jobs at startup |
| **2. Three servers** (`shipping-2-instances`) | What changes when several servers share a queue? | Startup recovery takes jobs that are still running; frozen workers wake up late | Leases and attempt checks |
| **3. Bad jobs** (`shipping-3-bad-jobs`) | How do you stop one failure from spreading? | An outage sends good jobs to the dead-letter queue; one job kills its worker; a replay ships twice | Backoff with jitter, retry limits, separate workers and safe replay |
| **4. Kafka** (`shipping-4-kafka`) | How do you keep the same rule when services have separate databases? | Events get lost or repeated | An outbox, and one shipping job per order ID |

Phases 1–3 don't use Kafka. Each folder runs on its own: phases 2 and 3 start with a copy of the previous phase's code, and phase 4's shipping service reuses the phase 3 queue. `pg-queue` stays as it is until the replacements work.

---

# High-level design

## Phases 1–3

```
order client ──► checkout API
(fixed rate)         │ one transaction: order + job
     │               ▼
     │       Postgres: orders, jobs, shipments
     │               ▲
     │               │ claim / save result (short transactions)
     │            workers ──── HTTP, key from order ID ──► fake warehouse
     ▼                                                         │
order results                                        requests and shipments
(own file)                                           (own files)

checker compares: client results ↔ Postgres ↔ warehouse records
```

- **Order client:** sends orders on a fixed schedule (open loop), creates the order IDs, and records each response.
- **App:** one Java program. Phases 1 and 2 run the API and workers together. Phase 3 shows why to separate them.
- **Postgres:** the source of truth for orders and jobs. Its clock decides when leases expire.
- **Fake warehouse:** a separate process. Only the warehouse writes its request and shipment records. Two simultaneous requests with the same key create one shipment. It returns the original result for a repeated key, and rejects the same key with different details. It only remembers successful shipments; real providers can differ.
- **Checker:** a separate program with its own SQL.

**Worker steps:** claim a job in a short transaction, call the warehouse without holding a transaction or connection, then save the result in another short transaction. A timeout means *unknown*, not *failed*.

**Final job states (phase 3):**

```
waiting ──claim──► running ──success──► done
   ▲                 │  │
   ├─ retry/expired ─┘  └─ rejected or retry limit reached ─► dead
   └──────────────────── safe replay ──────────────────────────┘
```

## Crash points

| | When it crashes | What's left | How it recovers |
|---|---|---|---|
| **A** | Before the order and job commit | Nothing | Checkout wasn't confirmed, so it can be retried with the same order ID |
| **B** | After the commit, before the reply | Order and job | The worker ships it; a checkout retry finds the existing order |
| **C** | After the claim, before the warehouse call | A `running` job | Recover the job and try again |
| **D** | After the warehouse creates the shipment, before the app saves the result | A shipment and a `running` job | Retry with the same key; the warehouse returns the original shipment |
| **E** | After `done` and the shipment ID are saved | Finished work | Nothing to do |

## Phase 2: three servers

- Each claim gets a 15-second lease, using the Postgres clock. Every server checks for expired leases once a second. The lease must be longer than the 5-second warehouse limit, with extra time for saving the result. No heartbeats, because each job is one short call with a time limit.
- A result only changes a job that's still `running` on the same attempt. **Any shipment ID received is always saved**, even when the job update is ignored, because dropping it could hide a duplicate.
- The attempt check protects our job row. The key prevents a second shipment. Both are needed.

Tests:
1. **Restart one server with phase 1's recovery.** Up to 8 jobs still running on the other two become available again, and the warehouse sees repeated requests. Then repeat the test with leases.
2. **Freeze a worker before it saves a failed result,** let another take over, then wake the first. Compare no check, a status check, and a status and attempt check. Wake it both while the second worker is running and after it finishes. Only the attempt check should be right in both cases. (River's query for saving results checks status but not attempt. That doesn't prove River has the bug.)
3. **Freeze a worker just before the warehouse call,** then wake it after another worker ships. Expect two shipments without a key and one with it, even with the attempt check on.
4. **Freeze a worker during the call while it holds a row lock.** Compare that with a lease. The locked job should stay stuck until the worker resumes; the leased job can be taken about 15–16 seconds after its claim.

Phase 2 also adds a quick alert on our own `shipments` table. It can find duplicates when we saved both IDs, but an empty result doesn't prove there are none.

## Phase 3: bad jobs

- **Temporary failure or timeout:** up to 8 attempts. Waits double from 1 s to a 60 s maximum, with ±20% jitter.
- **Definite rejection:** dead-letter straight away.
- **Expired lease:** wait, then retry. Dead-letter after three expired leases, or 8 attempts in total.
- **Replay:** automatic retries must finish before the key expires. After that, replay stays blocked until someone checks with the warehouse. If the order already shipped, the job is marked done. Orders with corrected details are out of scope.

Tests:
1. 30-second outage with the same 8-attempt limit: almost all of about 300 orders are dead-lettered with immediate retries, and none with backoff.
2. Rejected order: retrying every failure delays the alert by about 2 minutes.
3. A job that runs its worker out of memory: errors counted by the worker never record a crash. Counting each claim stops the loop. Separate workers keep checkout running.
4. Healthy jobs caught in that crash: up to 3 per crash. Jitter should make it less likely that they run beside the bad job again.
5. Replay after the key expires: every reply is lost, and the replay creates a second shipment. A test-only command makes the warehouse forget its keys.

## Phase 4: Kafka

```
checkout ──► order service ──► order DB: orders + outbox
                                          │
                                        relay
                                          ▼
                                 Kafka: order-paid
                                          │
                                  shipping consumer
                                          ▼
                         shipping DB: jobs (unique order ID)
                                          ▲
                                          │ claim / save result
                                   phase 3 workers ──► warehouse
```

- The order and its outbox event are saved in one transaction. The relay finds events not yet marked as sent (not IDs after the last one it saw), publishes them, waits for Kafka to accept them, then marks them as sent.
- The consumer saves the job, ignores repeated order IDs, and saves its Kafka offset only after the database commit. Kafka moves the event; Postgres runs the job.
- One Postgres container holds both databases, with separate logins, plus one Kafka broker. We can't test one database server or broker failing while another keeps running.

| | When it crashes | How it recovers |
|---|---|---|
| **F** | After the order and event commit, before publishing | The relay finds the unsent event |
| **G** | After Kafka accepts the event, before it's marked as sent | It's published again; the unique order ID prevents a second job |
| **H** | After the job is saved, before the Kafka offset | It's delivered again; the unique order ID prevents a second job |

Tests: publish directly before or after saving the order; crash the relay at G, even with the idempotent producer; save the consumer's offset before or after the job; stop and restart Kafka.

## Sources

The GitHub links below point to each project's default branch or release branch. Pin exact versions and check them again before publishing.

- [River's SQL](https://github.com/riverqueue/river/blob/master/riverdriver/riverpgxv5/internal/dbsqlc/river_job.sql) and [rescue settings](https://github.com/riverqueue/river/blob/master/client.go)
- [Oban's claim query](https://github.com/oban-bg/oban/blob/main/lib/oban/engines/basic.ex)
- [Solid Queue's claim code](https://github.com/rails/solid_queue/blob/main/app/models/solid_queue/ready_execution.rb) and [README](https://github.com/rails/solid_queue/blob/main/README.md) (a crashed worker's jobs aren't retried automatically)
- [Stripe: idempotent requests](https://docs.stripe.com/api/idempotent_requests) (API v1 keys can be removed once they're at least 24 hours old)
- [Postgres 17: client settings](https://www.postgresql.org/docs/17/runtime-config-client.html) (idle transactions don't time out by default) and [planner source](https://github.com/postgres/postgres/blob/REL_17_STABLE/src/backend/optimizer/plan/subselect.c)
- [OpenJDK 21: HttpClient source](https://github.com/openjdk/jdk21u/blob/master/src/java.net.http/share/classes/jdk/internal/net/http/MultiExchange.java)
- Kafka 4.2: [producer docs](https://kafka.apache.org/42/javadoc/org/apache/kafka/clients/producer/KafkaProducer.html), [design docs](https://github.com/apache/kafka/blob/4.2/docs/design/design.md) and [upgrade notes](https://github.com/apache/kafka/blob/4.2/docs/getting-started/upgrade.md)

---

# Phase 1: low-level design

**Question:** how do you ship each order once if the app can crash at any moment?

**Ports:** Postgres 5442, app 8111, warehouse 8119. Later phases can use Postgres 5443–5445 and app ports starting with 812, 813 and 814.

**Starting numbers:** 10 orders/s; the warehouse takes 100 ms normally and 3 s when slow; 20 checkout threads; 4 workers; up to 10 database connections (HikariCP); 5-second limit on each warehouse call. Normally, no order should wait more than 60 seconds before its first warehouse request.

**App settings:** `App <mode> <key> <workers> <pausePoint>`
- **Mode:** `save-first`, `ship-first` or `queue`. Only `queue` starts workers. The direct modes don't handle checkout retries safely, and their tests always use the `order` key.
- **Key:** `none`, `attempt` or `order`. The app won't start with any other mode or key, because a typo in the key could quietly send no key at all.
- **Pause point:** `none`, or one of the points below.

## Tables

```sql
CREATE TABLE orders (
  id         TEXT PRIMARY KEY,
  address    TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE jobs (
  id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  order_id   TEXT NOT NULL UNIQUE REFERENCES orders(id),
  status     TEXT NOT NULL DEFAULT 'waiting' CHECK (status IN ('waiting', 'running', 'done')),
  attempt    INT  NOT NULL DEFAULT 0,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE shipments (
  shipment_id TEXT PRIMARY KEY,                    -- created by the warehouse
  order_id    TEXT NOT NULL REFERENCES orders(id)  -- can repeat, so duplicates can be saved
);
```

`orders` is what the customer bought, `jobs` is the work to do, and `shipments` is what the warehouse told us. A primary key on `order_id` in `shipments` wouldn't stop the warehouse creating a second shipment. It would only stop us recording it.

## Checkout

`PUT /orders/{id}`, with the address as plain text. The client chooses the ID. Repeating a request is safe in `queue` mode.

| Response | Meaning | Confirmed? |
|---|---|---|
| **201** | The order was saved | Yes |
| **200** | The same order and address were already saved | Yes |
| **409** | That ID already exists with a different address | No |
| **400** | The ID isn't 1–64 letters, numbers or hyphens. Nothing was saved | No |
| **405** | The request wasn't a `PUT`. Nothing was saved | No |
| **500 or no reply** | Unknown; retry with the same ID | No |

The ID goes into the warehouse's URL and the idempotency key, so it must be safe in both. Otherwise, its job would stop the app, and stop it again after every restart.

In `queue` mode, the order (`INSERT ... ON CONFLICT (id) DO NOTHING`) and its job are saved in one transaction. If the order already exists, a separate `SELECT` reads its address. In `READ COMMITTED` mode, that statement can see the committed row.

- **`save-first`:** save the order, call the warehouse, then save the shipment ID.
- **`ship-first`:** call the warehouse, then save the order and shipment ID in one transaction.

## Startup

1. Take port 8111, so another copy on this machine fails before touching any jobs.
2. `UPDATE jobs SET status = 'waiting' WHERE status = 'running'`
3. Start the workers.
4. Start handling requests and print `READY`.

**Limits:** the port check can't detect an app on another machine. A claim sent just before a crash could also commit after recovery has run, leaving that job `running` until the next restart. Phase 2's regular lease checks address both limits.

## Workers

One statement claims a job. Autocommit commits it as soon as it finishes:

```sql
WITH next_job AS MATERIALIZED (
  SELECT id, order_id FROM jobs
  WHERE status = 'waiting'
  ORDER BY id
  LIMIT 1
  FOR UPDATE SKIP LOCKED
)
UPDATE jobs
SET status = 'running', attempt = attempt + 1
FROM next_job JOIN orders ON orders.id = next_job.order_id
WHERE jobs.id = next_job.id
RETURNING jobs.id, jobs.order_id, jobs.attempt, orders.address;
```

Oban's code warns that Postgres can run a `LIMIT` subquery more than once, which updates too many jobs. Postgres 17 won't inline a CTE that uses `FOR UPDATE`, and `MATERIALIZED` makes that explicit.

After the warehouse returns a shipment ID, the worker saves both changes in one transaction:

```sql
BEGIN;
INSERT INTO shipments (shipment_id, order_id) VALUES (?, ?) ON CONFLICT (shipment_id) DO NOTHING;
UPDATE jobs SET status = 'done' WHERE id = ?;
COMMIT;
```

- **Timeout, connection error or any other response:** put the job back to `waiting` straight away. Phase 3 shows why unlimited immediate retries are a problem.
- **Only the job ID is checked when saving.** Phase 2 shows why that's unsafe.
- **No job found:** wait 200 ms, then check again.
- **Any other unexpected worker error:** stop the app with `Runtime.halt(1)`. Otherwise, a worker could die unnoticed.

## Calling the warehouse

`POST /shipments?orderId=...` over HTTP/1.1, with the address as the body and the key in the `Idempotency-Key` header.

| Key setting | Example | Same on every retry? |
|---|---|---|
| `none` | No header | – |
| `attempt` | `ship-order-0001-attempt-2` | No |
| `order` | `ship-order-0001` | Yes |

The 5-second limit covers the whole call, including the response body, using `sendAsync(...).get(5, SECONDS)`. Java 21 cancels its own request timeout when the response headers arrive, so a stalled body could hang forever. Cancelling only stops us waiting; the warehouse may still create the shipment. By default, Java doesn't resend a `POST` the server may have processed. It can retry once if it couldn't connect. It can also retry if the server says it didn't process the request, but only over HTTP/2, and we use HTTP/1.1.

## The fake warehouse

1. Records the request when it arrives.
2. Waits for the current delay. `PUT /test/delay?millis=...` changes it for new requests.
3. Handles the next step for one request at a time:
   - **Known key, same details:** returns the original shipment ID (200).
   - **Known key, different details:** rejects the request (422).
   - **Otherwise:** adds the shipment to its file **before replying**, remembers any key, and returns the ID (201).

`GET /test/active` returns the number of requests still running. Waiting requests don't block each other. `TCP_NODELAY` is on, because without it each call in the 3-second tests took about 40 ms longer.

| File | What each line contains (tab-separated) |
|---|---|
| `requests.txt` | Request number, time, order ID, key |
| `shipments.txt` | Shipment ID, order ID, key, request number, time |

Adding a line to `shipments.txt` **is** what creates a shipment in this simulation. Each test starts a new warehouse with new files.

## Pause points

At its pause point (except `during-call`), the app prints `PAUSED at <point> for <order>` and waits. The script then runs `kill -9` on the app and restarts it without a pause point. The pause only controls the timing; the crash is real.

| Point | Name | Where it pauses |
|---|---|---|
| – | `between-steps` | Direct modes: after the first step finishes, before the second starts |
| **A** | `before-commit` | Order and job inserted, but not committed |
| **B** | `before-reply` | Committed, but checkout hasn't replied |
| **C** | `before-call` | Claim committed, but the warehouse hasn't been called |
| – | `during-call` | No pause. The script waits until the warehouse has recorded the request, then kills the app. The warehouse takes 3 s, so the retry arrives while the first request is still running |
| **D** | `after-shipment` | Warehouse has replied, but the result hasn't been saved |
| – | `mid-save` | Shipment ID inserted, but the transaction hasn't committed |
| **E** | `after-done` | `done` and the shipment ID have been committed |

For A and B, the first run has no workers, so the number of requests is the same each time. The restarted app has 4 workers.

## Order client

Sends 10 orders/s on a fixed schedule, with a thread for each order. Latency is measured from when each order was due. Each request waits up to 60 seconds for a reply. `orders.txt` records each order's ID, due time, response and latency. A 200 or 201 means confirmed.

## Finding duplicates and other problems

**Only the warehouse's own records can show every shipment it created.** If the app crashes before saving the first ID, our database never learns about that shipment. The key prevents duplicates, our table saves every ID we receive, and the checker finds duplicates in the warehouse's records.

The checker copies the warehouse's files into temporary Postgres tables. It finds duplicates **without using our `shipments` table**:

```sql
SELECT order_id, count(*) AS shipments,
       string_agg(shipment_id, ', ' ORDER BY shipment_id) AS shipment_ids
FROM warehouse_shipments
GROUP BY order_id
HAVING count(*) > 1;
```

A `FULL JOIN` on both the shipment ID and order ID finds IDs that are only in the warehouse's records or only in ours.

| Problem | Meaning |
|---|---|
| **DUPLICATE** | The warehouse has more than one shipment for an order |
| **MISSING** | We have the order, but the warehouse has no shipment for it |
| **UNEXPECTED** | The warehouse has a shipment for an order we don't have |
| **NOT SAVED** | The warehouse has a shipment ID that we haven't saved for that order |
| **NOT FOUND** | We saved a shipment ID that the warehouse doesn't have for that order |

It also reports confirmed orders that aren't in Postgres. In `queue` mode, it also reports orders without a job, unfinished jobs, and `done` jobs without a saved shipment. Duplicate reports show each request, its key and the likely cause:

| Keys | Likely cause |
|---|---|
| None | The app didn't send a key |
| Different | The key changed between attempts |
| The same | The warehouse forgot the key, or its duplicate protection failed |

**Timing:** before checking, the script waits for the queue to clear, then for the warehouse to have no active requests. If either takes more than 60 seconds, the result is **INCOMPLETE**, not a pass.

**Trusting the result:**
- `warehouse-test.sh` checks the warehouse with `curl`, before any app tests.
- `checker-test.sh` gives the checker made-up records with all five problems and one correct order.
- Test 4's `none` and `attempt` runs must each report a duplicate. If not, a pass from the `order` run can't be trusted.
- Runs at D, `during-call` and `mid-save`, and test 5's runs, only count if the warehouse received **two requests**. With the `order` key, both must have **the same key**. Otherwise, the retry didn't happen and the run is **INVALID**.
- A run is also **INVALID** if there was nothing to check, or if an order wasn't confirmed in a load test or when it was sent again. If a script finds the problem, it doesn't run the checker. If there's nothing to check, the checker itself reports INVALID. Either way, the run can't pass.

**In production:** send your order ID with every request. Regularly get the provider's complete records (webhooks can be missed), run the same comparison, keep rechecking recent orders, and alert someone about every duplicate. If a provider can't give you complete records that include your order IDs, you can't reliably find every duplicate.

## Tests

Predictions are saved in `shipping-1-monolith/OBSERVATIONS.md` before their tests run. Separate copies with checksums are in `results/`. Each case runs at least three times, and all the raw output is kept.

1. **Baselines:** `save-first` and `queue` with a 100 ms warehouse, for 60 seconds.
2. **Test 1:** `save-first` with a 3-second warehouse, for 60 seconds.
3. **Test 2:** crash between the two steps in each direct mode. The client doesn't retry, because recovery can't depend on the customer coming back.
4. **Test 3:** `queue` with orders sent for 90 seconds. The warehouse is slow for the first 60, then returns to normal. Checkout latency is compared for orders due in the first 60 seconds.
5. **Test 4:** crash at D with each key setting.
6. **Test 5:** no crash, but the first reply takes 6 seconds, so the app gives up and tries again. The first request then finishes after the retry. This compares `none` and `order`.
7. **Final check:** crash the finished version at A–E, `during-call` and `mid-save`, then send the same order again. Each run must end with one order, one job and one shipment.

## Scripts

- **`load.sh <mode> <delayMs> <seconds> [normalAfterSeconds]`** runs the baselines and tests 1 and 3.
- **`crash.sh <mode> <key> <point> [resend]`** runs one crash case. It stops with an error if the app doesn't reach the crash point within 10 seconds.
- **`timeout.sh <key>`** runs test 5.
- **`common.sh`** holds the functions shared by the scripts.
- **`results/analysis/`** has the small scripts used to investigate surprises, along with their output.
- Before emptying any tables, the test scripts check that ports 8111 and 8119 are free. They run `java` directly, so they have the real process IDs, and only stop processes they started. Each run gets its own folder under `results/`, and existing results are never overwritten.

## Left out of phase 1

Leases, attempt checks, backoff, retry limits, an index on waiting jobs (the demo creates at most 900), a limit on waiting checkout requests, and a way to notify workers about new jobs instead of polling. These matter in production, but phase 1's tests don't need them.

The checker doesn't compare addresses, because the warehouse's file doesn't include them.

## Changes after the review (2026-11-30)

- **Bad order IDs:** checkout now rejects them, because one could stop the app again after every restart. It also only accepts `PUT`. A job that always causes some other unexpected error would still stop the app, which phase 3 covers.
- **Test 5 (a lost reply):** the code for giving up and trying again had never run in a test. It was planned for phase 3, but it's central to phase 1's question.
- **`during-call` and `mid-save`:** the first five crash points missed these moments.
- **Invalid runs:** a run where the test didn't really happen can no longer pass.
- **Port check:** it stops a new run from emptying the tables while another test is running.
