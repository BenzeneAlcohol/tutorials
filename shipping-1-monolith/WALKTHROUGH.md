# How phase 1 works: what's running, and the code behind it

This guide explains what's running, how the parts talk to each other and where their data is kept. It then goes through the code in the order a customer's order passes through it. You don't need to have seen the project before.

- To run it, see the [README](README.md).
- For the test results and what they mean, see [OBSERVATIONS.md](OBSERVATIONS.md).

Blocks marked **real output** are copied from [one recorded run](results/walkthrough/run-1/output.txt), made by [walkthrough.sh](results/analysis/walkthrough.sh). They show how the system works and aren't measurements. Code blocks labelled with a filename are copied from the project, with only outer indentation removed. Anything marked "Simplified" isn't in the project.

**Contents**

1. [The problem](#1-the-problem)
2. [What's running](#2-whats-running)
3. [Every endpoint, and who calls it](#3-every-endpoint-and-who-calls-it)
4. [Where the data is kept](#4-where-the-data-is-kept)
5. [How a test starts everything](#5-how-a-test-starts-everything)
6. [One order, from start to finish](#6-one-order-from-start-to-finish)
7. [The code, in the same order](#7-the-code-in-the-same-order)
8. [What can go wrong between the steps](#8-what-can-go-wrong-between-the-steps)
9. [How the tests cause failures and check the results](#9-how-the-tests-cause-failures-and-check-the-results)
10. [Questions readers may ask](#10-questions-readers-may-ask)
11. [What this doesn't cover](#11-what-this-doesnt-cover)

---

## 1. The problem

A customer has paid for an order. Our shop doesn't send parcels itself, so its app asks **another company's warehouse** to ship the order by sending it an HTTP request.

That request might time out, or our app might crash while it's waiting. Either way, the app doesn't know whether the warehouse shipped the order:

- If it tries again, the customer could get two parcels.
- If it doesn't, the customer could get none.

Phase 1 shows how one copy of our app can make sure each order is shipped once, **as long as the warehouse supports idempotency keys and still remembers the key**. An *idempotency key* is an ID we send with a request. If the warehouse gets the same key again for the same order and address, it returns the original shipment instead of creating another one. So it may get the same request more than once, but only ships the order once. This is often called *effectively once*.

This is the first of four phases:

| Phase | What it covers |
|---|---|
| **1 (this guide)** | One copy of our app, which can crash at any moment |
| **2** | Three copies of our app sharing one database |
| **3** | Failures that spread: outages, jobs that keep failing or crash the app, and keys that expire |
| **4** | Separate services with their own databases, connected by Kafka, which carries messages between services |

The *finished version* means the finished version of phase 1: queue mode with the `order` key.

## 2. What's running

**There are two HTTP servers here: our app and the warehouse.** They're separate programs, and the app sends requests to the warehouse over HTTP. Postgres is a server too, but it's our app's own database, so the app uses SQL to talk to it.

```
OrderClient ── PUT /orders/{id} ──► App, port 8111 ─────── SQL ───────► Postgres, port 5442
(our customers)                     (our shop)                          (our database)
                                    20 checkout threads                 orders, jobs, shipments
                                    4 workers (queue mode)
                                          │
                                          │ POST /shipments?orderId={id}
                                          ▼
                                    FakeWarehouse, port 8119 ◄── /test/delay, /test/active ── test scripts
                                    (another company's server)
                                    requests.txt, shipments.txt

Checker runs after a test. It compares Postgres with the client's and warehouse's files.
```

This is the setup in queue mode. Section 7.9 covers two simpler modes that call the warehouse during checkout. In this guide, "the client" means `OrderClient`.

| Part | What it represents | How it runs | Port | Where it keeps data |
|---|---|---|---|---|
| **App** | Our shop | One Java process | 8111 | Postgres. A crash cuts off anything in progress, such as a warehouse call, but saved jobs stay in Postgres |
| **FakeWarehouse** | A warehouse company we don't control | **Its own Java process** | 8119 | `requests.txt` and `shipments.txt`, plus idempotency keys in memory |
| **Postgres** | Our app's database | A Docker container | 5442 (5432 inside the container) | The `orders`, `jobs` and `shipments` tables |
| **OrderClient** | Customers placing orders | Its own Java process, which stops when it's finished | None: it only sends requests | `orders.txt` |
| **Checker** | An independent check of the results | Its own Java process, run once after each crash, timeout or load test | None | Doesn't store anything. The script saves its report as `checker.txt` |
| **Test scripts** | Starting and crashing the system | Bash | None | One results folder for each run |

Here are the app and warehouse running at the same time, each in its own process (**real output**):

```text
  31353 java -Dsun.net.httpserver.nodelay=true -cp ... demo.FakeWarehouse results/walkthrough/run-1
  31380 java -cp ... demo.App queue order 0 none
```

The number at the start of each line is its process ID. Here, the app is in `queue` mode and uses the `order` key. It has 0 workers and no pause point. [Section 5](#5-how-a-test-starts-everything) explains these settings.

### Same project, but separate servers

`App.java` and `FakeWarehouse.java` are in the same folder and Maven project, which makes the demo easier to build. **They don't run as one program.** Each has its own `main()` method, and the scripts start each one in its own JVM. This means:

- **They don't share memory.** While running, the app can't call the warehouse's Java methods directly. It can only send it HTTP requests.
- **They don't share data.** The warehouse never connects to Postgres, and the app never reads the warehouse's files. The checker is the only program that reads both.
- **They can't share a transaction.** Rolling back our database changes can't undo a shipment at the warehouse. That's why this problem exists.
- **They fail separately.** Killing one doesn't stop the other. In the `during-call` test, we kill the app while the warehouse is handling its request, and the warehouse still creates the shipment.

In production, the warehouse would be another company's API on its own servers, with a URL like `https://api.some-warehouse.example/shipments`. Here, both programs are on one machine, so the app uses `localhost`. The port decides which one gets the request: 8111 is the app, and 8119 is the warehouse.

### Inside the app

In queue mode, the app does two separate jobs:

- **20 checkout threads** handle orders from customers. They never call the warehouse.
- **4 worker threads** send orders to the warehouse. They never reply to customers.

They pass work along through the `jobs` table. Checkout adds a job, and a worker later finds it. All 24 threads share up to 10 database connections, and none of them holds one during a warehouse call.

"One server" means **one copy of our app**. The warehouse belongs to someone else. Phase 2 will run three copies of the app with the same database.

### What's real and what's simulated

| | |
|---|---|
| **Real** | HTTP requests between separate programs, Postgres and its transactions, timeouts, and `kill -9` crashes |
| **Simulated** | The warehouse company, where shipping an order means adding a line to a file and its delay is a sleep. The client also stands in for customers |
| **Left out** | Payment (we assume it's already happened), couriers and real parcels, and any network between separate machines |

## 3. Every endpoint, and who calls it

| Server | Endpoint | Who calls it | Purpose |
|---|---|---|---|
| App, 8111 | `PUT /orders/{id}` | OrderClient | Place an order |
| Warehouse, 8119 | `POST /shipments?orderId={id}` | **The app** (workers in queue mode, checkout threads in direct modes) | Ship an order |
| Warehouse, 8119 | `PUT /test/delay?millis={n}` | Only the test scripts | Make the warehouse slower or faster |
| Warehouse, 8119 | `GET /test/active` | Only the test scripts | See how many shipment requests are still running |

Those are all the endpoints used here. To keep the demo simple, the warehouse doesn't check the HTTP method. The methods above are the ones our app and scripts use. There's no endpoint for looking up an order. The app, checker and scripts also use SQL to talk to Postgres. The warehouse doesn't.

### Our app: `PUT /orders/{id}` (port 8111)

The client chooses the order ID and puts it in the URL. The request body is the address as plain text, and replies have no body. Because the client chooses the ID, it can safely send the same order again if it never got a reply. **That's only safe in queue mode.** The simpler modes don't handle repeats safely.

| Reply | Meaning |
|---|---|
| **201** | The order was saved |
| **200** | This order was already saved with the same address |
| **409** | This order ID already exists with a different address |
| **400** | The ID isn't 1–64 letters, numbers or hyphens. Nothing was saved |
| **405** | The request wasn't a `PUT`. Nothing was saved |
| **500 or no reply** | **Unknown.** The order may or may not have been saved, so send it again with the same ID |

In queue mode, 201 and 200 mean **we've saved the order and will ship it**. They don't mean it has shipped.

These calls are for a new order, the same order again, the same ID with a different address, an ID containing a space, and a `GET` (**real output**):

```text
PUT http://localhost:8111/orders/order-0001
  -> 201
PUT http://localhost:8111/orders/order-0001
  -> 200
PUT http://localhost:8111/orders/order-0001
  -> 409
PUT http://localhost:8111/orders/a%20b
  -> 400
GET http://localhost:8111/orders/order-0001
  -> 405
```

### The warehouse: `POST /shipments?orderId={id}` (port 8119)

This is the request our app sends. It starts with this line in `WarehouseClient.java`:

```java file="WarehouseClient.java"
static final String URL = "http://localhost:8119/shipments?orderId=";
```

The app then adds the order ID to the end. Here's what each part of the final URL means:

| Part | Meaning |
|---|---|
| `http://localhost` | A server on this machine. In production, this would be the warehouse company's domain |
| `:8119` | **The warehouse's port.** Our app uses 8111 |
| `/shipments` | The warehouse's endpoint for creating shipments |
| `?orderId=order-0001` | Which of our orders to ship |

The request also includes:

- **An `Idempotency-Key` header**, such as `ship-order-0001`, if a key is being used.
- **The address** as plain text in the body.

| Reply | Meaning | Reply body |
|---|---|---|
| **201** | The warehouse created a new shipment | Its ID, such as `SHP-0001` |
| **200** | It already knows this key, and the order and address match. It didn't create another shipment | The **original** shipment ID |
| **422** | It already knows this key, but the order or address is different. It didn't create a shipment | An error message |

**The order ID doesn't prevent duplicates. Only the key does.** The warehouse records the order ID with each shipment, but never uses it to check whether the order has already shipped. These calls were made directly to the warehouse after `SHP-0001` had been created. They show the same key again, the same key with a different address, and then another order sent twice without a key (**real output**):

```text
POST http://localhost:8119/shipments?orderId=order-0001
  -> 200 SHP-0001
POST http://localhost:8119/shipments?orderId=order-0001
  -> 422 this key was already used with different details
POST http://localhost:8119/shipments?orderId=order-0002
  -> 201 SHP-0002
POST http://localhost:8119/shipments?orderId=order-0002
  -> 201 SHP-0003
GET http://localhost:8119/test/active
  -> 200 0
```

Without a key, sending `order-0002` twice created **two** shipments: `SHP-0002` and `SHP-0003`. We call the warehouse directly here only to show how it works. Normally, only our app would.

### Test-only endpoints on the warehouse

A real warehouse wouldn't have these. Our app never calls them; only the test scripts do, using `curl`:

- **`PUT /test/delay?millis=3000`** makes each new request take 3 seconds. The usual delay is 100 ms. Each request reads the delay once, just before it starts waiting, so a later change doesn't affect it. Test 5 relies on this to make the first request slow and the retry fast.
- **`GET /test/active`** returns how many shipment requests are still running. Scripts wait for this to reach 0 before checking the results, because a running request could still create a shipment.

A real provider may not tell you how many requests are still running. In production, you'd wait long enough for calls to finish, then keep rechecking recent orders.

```java file="FakeWarehouse.java"
@Override
public void handle(HttpExchange exchange) throws IOException {
    if (exchange.getRequestURI().getPath().equals("/test/active")) {
        FakeWarehouse.reply(exchange, 200, String.valueOf(records.activeRequests()));
        return;
    }
    records.delayMillis = Long.parseLong(exchange.getRequestURI().getQuery().substring("millis=".length()));
    System.out.println("The delay is now " + records.delayMillis + " ms");
    FakeWarehouse.reply(exchange, 200, "ok");
}
```

## 4. Where the data is kept

### Postgres: our app's records

```sql file="init.sql"
-- What the customer bought. A row here is a paid order that must ship exactly once.
CREATE TABLE orders (
  id         TEXT PRIMARY KEY,                  -- created by the client, never reused
  address    TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The work to do. Saved in the same transaction as its order.
CREATE TABLE jobs (
  id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  order_id   TEXT NOT NULL UNIQUE REFERENCES orders(id),     -- one job per order
  status     TEXT NOT NULL DEFAULT 'waiting' CHECK (status IN ('waiting', 'running', 'done')),
  attempt    INT  NOT NULL DEFAULT 0,           -- increased on each claim, before the warehouse is called
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Every shipment ID the warehouse has told us about. An order can appear more than once on purpose:
-- a unique order_id couldn't stop the warehouse shipping twice, only stop us recording it.
CREATE TABLE shipments (
  shipment_id TEXT PRIMARY KEY,                 -- created by the warehouse
  order_id    TEXT NOT NULL REFERENCES orders(id)
);
```

The tables answer three different questions: what did the customer buy, what work is left, and what has the warehouse told us?

- **`orders`** are added during checkout.
- **`jobs`** are added during queue-mode checkout and updated by workers. Recovery also updates them when the app starts. A job goes from `waiting` to `running` to `done`. If a warehouse call fails, the job goes back to `waiting`. If the app crashes during the call, the job stays `running` until recovery puts it back.
- **`shipments`** has a row for each shipment ID we receive and save. Workers add these in queue mode, and checkout adds them in the direct modes. **It isn't a complete list of what the warehouse has shipped.** If the app crashes before saving an ID, that ID isn't here.

When a worker claims a job, it also reads the address from `orders`. After a test, the checker reads all three tables.

### The warehouse's records

Only the warehouse writes these files. Their columns are separated by tabs:

| File | When a line is added | What's in it |
|---|---|---|
| `requests.txt` | As soon as a request arrives | Request number, time, order ID, key (`none` if there isn't one) |
| `shipments.txt` | When a shipment is created, **before** the warehouse replies | Shipment ID, order ID, key, request number, time |

In this simulation, adding a line to `shipments.txt` **is** what creates the shipment. Once it's there, the order has shipped, even if our app never gets the reply.

The warehouse remembers each key and its shipment in memory. A real provider would need to store keys reliably and might eventually delete them.

### Other files

- **`orders.txt`** is the client's record of each order: its ID, when it was due, the reply and how long the reply took. A 200 or 201 means the order was confirmed.
- **`checker.txt`** is the checker's report.

All of these files are saved in the run's folder under `results/`. It also contains the programs' logs, the client's summary and some files for specific tests, such as `queue.txt` and `crash.txt`. The [README](README.md#whats-in-a-results-folder) explains most of them.

### Which ID is which?

| ID | Example | Who creates it | Purpose |
|---|---|---|---|
| Order ID | `order-0001` | The client | Identifies the order |
| Job ID | `1` | Postgres | Identifies the work |
| Attempt number | `2` | Postgres, as part of the app's claim query | How many times the job has been claimed. **This isn't always the number of warehouse calls** |
| Idempotency key | `ship-order-0001` | Our app | Tells the warehouse that this is the same request |
| Request number | `2` | The warehouse | Counts every request it receives |
| Shipment ID | `SHP-0001` | **The warehouse** | Identifies the shipment |

## 5. How a test starts everything

You don't need to start the servers yourself, because the scripts do it. For example, this command runs a crash test:

```bash
./crash.sh queue order after-shipment
```

The three settings are the mode, the key and where to crash the app. The script starts by running this function:

```bash file="common.sh"
prepare_run() {
  build
  check_ports_free
  start_postgres
  new_run_folder "$1"
  empty_tables
  start_warehouse
}
```

This builds the code, checks that ports 8111 and 8119 are free, and starts the Postgres container if it isn't already running. It then creates a results folder, empties the tables and starts a new warehouse with empty files. The app is started later, as a **separate process**:

```bash file="common.sh"
start_warehouse() {
  java -Dsun.net.httpserver.nodelay=true -cp "$CLASSPATH" demo.FakeWarehouse "$RUN" > "$RUN/warehouse.log" 2>&1 &
  WAREHOUSE_PID=$!
  wait_for_line "$RUN/warehouse.log" READY 10 || fail "the warehouse didn't start, see $RUN/warehouse.log"
}

set_warehouse_delay() {
  curl -sf -X PUT "$WAREHOUSE_URL/test/delay?millis=$1" > /dev/null || fail "couldn't change the warehouse delay"
}

# start_app <log file> <mode> <key> <workers> <pausePoint>
start_app() {
  local log="$RUN/$1"
  shift
  java -cp "$CLASSPATH" demo.App "$@" > "$log" 2>&1 &
  APP_PID=$!
  wait_for_line "$log" READY 15 || fail "the app didn't start, see $log"
}
```

`start_warehouse` runs `demo.FakeWarehouse`, while `start_app` runs `demo.App`. `&` starts each one in the background, and `$!` saves its process ID so the script can stop or kill it later. Each function waits for its program to print `READY`. The other functions in this excerpt change the warehouse's delay and the app's settings.

`-Dsun.net.httpserver.nodelay=true` turns on `TCP_NODELAY` for the warehouse. Without it, each call in our 3-second tests took about 40 ms longer. OBSERVATIONS.md explains how we found this, and what we still don't know about the cause.

### The app's settings

`App <mode> <key> <workers> <pausePoint>`

| Setting | Options | What it controls |
|---|---|---|
| Mode | `save-first`, `ship-first`, `queue` | When the warehouse is called. `queue` is the finished version |
| Key | `none`, `attempt`, `order` | Which idempotency key is sent. `order` is the finished version |
| Workers | Usually 4; 0 for the first run when testing crash points A and B | How many workers to start in queue mode. The direct modes ignore it |
| Pause point | `none` or a crash point ([listed in section 8](#8-what-can-go-wrong-between-the-steps), plus `between-steps` for the direct modes) | Where to pause so a script can kill the app. `during-call` doesn't pause: the script waits for the warehouse to record the request |

The app won't start with an unknown mode or key. Otherwise, a typo in the key setting could mean no key is sent, and orders could ship twice.

### What the app does when it starts

```java file="App.java"
// 1. Take the port first. If another copy of the app is running on this machine,
//    this line fails before we touch any of its jobs.
HttpServer server = HttpServer.create(new InetSocketAddress("localhost", PORT), 0);

Database database = new Database();
WarehouseClient warehouse = new WarehouseClient(keyMode);
if (mode.equals("queue")) {
    // 2. Nothing else is running, so any job still marked as running was left behind by a crash
    System.out.println("Jobs recovered: " + database.recoverRunningJobs());
    // 3. Start the workers
    for (int i = 0; i < workers; i++) {
        new Worker(database, warehouse).start();
    }
}

// 4. Only now start handling orders. When all 20 threads are busy, new requests wait in an unlimited queue
server.createContext("/orders/", new CheckoutHandler(mode, database, warehouse));
server.setExecutor(Executors.newFixedThreadPool(CHECKOUT_THREADS));
server.start();
System.out.println("READY app, mode " + mode + ", key " + keyMode + ", " + workers + " workers");
```

The order matters:

1. **Take port 8111.** If another copy is already using the port on this machine, this one stops before touching any jobs. `HttpServer.create()` takes the port, but the server doesn't handle orders until `start()`.
2. **Recover unfinished jobs.** In queue mode, any `running` job goes back to `waiting`. This has to happen before the workers start. Otherwise, it could put back a job that one of this app's own workers had just claimed.
3. **Start the workers** (queue mode only).
4. **Start accepting orders.**

### The tests

The rest of this guide uses these names:

| Test | Command | What it tests |
|---|---|---|
| **Baselines** | `./load.sh save-first 100 60` and `./load.sh queue 100 60` | Normal behaviour |
| **Test 1** | `./load.sh save-first 3000 60` | Checkout calls a slow warehouse |
| **Test 2** | `./crash.sh save-first order between-steps`, then the same with `ship-first` | A crash between the two direct steps |
| **Test 3** | `./load.sh queue 3000 90 60` | A queue with a slow warehouse, which then recovers |
| **Test 4** | `./crash.sh queue <key> after-shipment`, with each key setting | A crash after the warehouse replies (point D) |
| **Test 5** | `./timeout.sh <key>`, with `none` and `order` | The reply takes too long |
| **Final check** | `./crash.sh queue order <point> resend` | Crashes the finished version at seven points. After each restart, the client sends the same order again |

`common.sh` contains the other shared functions, such as `wait_for_line` and `empty_tables`.

## 6. One order, from start to finish

This follows `order-0001` in queue mode, using the recorded run.

**Step 1. Checkout saves the order and its job.** The client sends `PUT /orders/order-0001` and gets a 201. This run started without workers, so nothing could ship yet. The job is `waiting`, and the warehouse hasn't heard about the order (**real output**):

```text
     id     |    address
------------+---------------
 order-0001 | 1 Main Street

 id |  order_id  | status  | attempt
----+------------+---------+---------
  1 | order-0001 | waiting |       0

 shipment_id | order_id
-------------+----------

warehouse requests.txt:
warehouse shipments.txt:
```

**Step 2. A worker claims the job and calls the warehouse.** The number of workers is set when the app starts, so we restarted it with 4. We also made the warehouse take 3 seconds, so there was time to look during the call. The job is now `running` on attempt 1. The warehouse has recorded the request and key, but hasn't created a shipment. `GET /test/active` shows one request still running (**real output**):

```text
     id     |    address
------------+---------------
 order-0001 | 1 Main Street

 id |  order_id  | status  | attempt
----+------------+---------+---------
  1 | order-0001 | running |       1

 shipment_id | order_id
-------------+----------

warehouse requests.txt:
  1	2026-12-01T13:23:35.400370002Z	order-0001	ship-order-0001
warehouse shipments.txt:
GET http://localhost:8119/test/active
  -> 200 1
```

**Step 3. The warehouse creates the shipment, and the app saves its ID.** About 3 seconds after the request arrived, `SHP-0001` appears in `shipments.txt`. The app then saves that ID and marks the job as `done` in the same transaction (**real output**):

```text
     id     |    address
------------+---------------
 order-0001 | 1 Main Street

 id |  order_id  | status | attempt
----+------------+--------+---------
  1 | order-0001 | done   |       1

 shipment_id |  order_id
-------------+------------
 SHP-0001    | order-0001

warehouse requests.txt:
  1	2026-12-01T13:23:35.400370002Z	order-0001	ship-order-0001
warehouse shipments.txt:
  SHP-0001	order-0001	ship-order-0001	1	2026-12-01T13:23:38.407584023Z
```

Our database and the warehouse now agree. The rest of this guide covers how the code gets there, and what happens if something fails along the way.

```mermaid
sequenceDiagram
    participant C as OrderClient
    participant A as App: checkout thread
    participant DB as Postgres
    participant W as App: worker
    participant WH as Warehouse (port 8119)
    C->>A: PUT /orders/order-0001
    A->>DB: save order + job, COMMIT
    A-->>C: 201
    W->>DB: claim job (attempt 1), COMMIT
    W->>WH: POST /shipments?orderId=order-0001<br/>key: ship-order-0001
    Note over WH: adds SHP-0001 to shipments.txt
    WH-->>W: 201 SHP-0001
    W->>DB: save SHP-0001 + job done, COMMIT
```

There are three short database transactions, and **the warehouse call isn't inside any of them**. The claim is a single statement, so Postgres runs it as its own transaction.

## 7. The code, in the same order

Each part starts by saying where the code runs. The code in `FakeWarehouse.java` runs in the warehouse process. All the other code in this section runs in the app. The `PausePoint.reach(...)` lines only let the tests crash the app at that point. You can skip them until section 9.

### 7.1 Accepting the order

*Runs in: the app, on a checkout thread. Called by: the client's `PUT /orders/{id}`.*

```java file="CheckoutHandler.java"
private int handleRequest(HttpExchange exchange) throws Exception {
    if (!exchange.getRequestMethod().equals("PUT")) {
        return 405;
    }
    String orderId = exchange.getRequestURI().getPath().substring("/orders/".length());
    if (!orderId.matches(ALLOWED_ORDER_ID)) {
        return 400;
    }
    String address = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    return checkout(orderId, address);
}

private int checkout(String orderId, String address) throws Exception {
    if (mode.equals("save-first")) {
        return saveThenShip(orderId, address);
    }
    if (mode.equals("ship-first")) {
        return shipThenSave(orderId, address);
    }
    SavedOrder saved = database.saveOrderAndJob(orderId, address);
    PausePoint.reach("before-reply", orderId);
    return statusFor(saved);
}
```

Checkout first rejects anything that isn't a `PUT`, or whose ID isn't safe. The allowed pattern is `[A-Za-z0-9-]{1,64}`. The ID is used in the warehouse URL and the key, so it has to be safe in both.

That check was added after a review found a bug. An ID with a space made a worker fail with an unexpected error, which stops the app. After each restart, recovery put the job back first in the queue, so the app stopped again.

Checkout then uses the chosen mode. Sections 7.2 to 7.8 cover `queue`, and section 7.9 covers the other two. Saving an order gives a `SavedOrder` value, which `statusFor` turns into the HTTP reply: `NEW` is 201, `ALREADY_SAVED` is 200 and `DIFFERENT_ADDRESS` is 409.

### 7.2 Saving the order and its job together

*Runs in: the app, on a checkout thread. Talks to: Postgres.*

```java file="Database.java"
/** queue: the order and its job are saved together, or not at all. */
SavedOrder saveOrderAndJob(String orderId, String address) throws SQLException {
    try (Connection connection = pool.getConnection()) {
        connection.setAutoCommit(false);
        SavedOrder saved = insertOrder(connection, orderId, address);
        if (saved == SavedOrder.NEW) {
            update(connection, "INSERT INTO jobs (order_id) VALUES (?)", orderId);
        }
        PausePoint.reach("before-commit", orderId);
        connection.commit();
        return saved;
    }
}
```

Both rows are in the same database, so one commit covers both. If the app dies before the commit, neither is saved. If it dies after the commit, both are there.

But the app could still save the order and then crash before replying. So sending the same order again has to be safe:

```java file="Database.java"
private static SavedOrder insertOrder(Connection connection, String orderId, String address) throws SQLException {
    int added = update(connection,
            "INSERT INTO orders (id, address) VALUES (?, ?) ON CONFLICT (id) DO NOTHING", orderId, address);
    if (added == 1) {
        return SavedOrder.NEW;
    }
    // A separate statement, so it can see an order that another request has only just committed
    try (PreparedStatement select = connection.prepareStatement("SELECT address FROM orders WHERE id = ?")) {
        select.setString(1, orderId);
        ResultSet existing = select.executeQuery();
        existing.next();
        return existing.getString("address").equals(address)
                ? SavedOrder.ALREADY_SAVED : SavedOrder.DIFFERENT_ADDRESS;
    }
}
```

`ON CONFLICT (id) DO NOTHING` means an existing order isn't added or changed. The method then reads the saved address and compares it with the new one. `insertOrder` doesn't add a job. `saveOrderAndJob` only adds one if the order is new.

The separate `SELECT` matters when two requests with the same ID arrive together. The second `INSERT` waits for the first request to commit, then adds nothing. In Postgres's default `READ COMMITTED` mode, the new row [might not be visible to that `INSERT`'s snapshot](https://www.postgresql.org/docs/17/transaction-iso.html), but the next statement gets a new snapshot and can read it. We haven't tested two requests arriving at the same time.

### 7.3 Claiming a job

*Runs in: the app, on a worker thread. Talks to: Postgres.*

Workers check the `jobs` table for waiting jobs. Nothing tells them when one arrives, so if there isn't one, they wait 200 ms (`EMPTY_QUEUE_WAIT_MILLIS`) and look again. This is the claim query:

```sql file="Database.java"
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
RETURNING jobs.id, jobs.order_id, orders.address, jobs.attempt
```

- **`FOR UPDATE SKIP LOCKED`** locks the chosen job. Other workers skip it instead of waiting, so they don't claim the same one.
- **It's one statement in autocommit mode**, so the claim is committed when the statement finishes. The app then gives back its database connection, all **before** it calls the warehouse. Neither the row lock nor the connection is held during the call.
- **`attempt = attempt + 1`** is part of the same commit. If the app dies just after the claim, the attempt number has already gone up, even though the warehouse was never called.
- **`MATERIALIZED`** makes sure the `LIMIT 1` part runs only once. [Oban's code](https://github.com/oban-bg/oban/blob/main/lib/oban/engines/basic.ex) warns that Postgres can otherwise run a `LIMIT` subquery more than once. [Postgres 17's planner](https://github.com/postgres/postgres/blob/REL_17_STABLE/src/backend/optimizer/plan/subselect.c) already keeps a CTE with `FOR UPDATE` separate. `MATERIALIZED` makes that explicit. This is based on the source code, not our tests.

The downside is that Postgres won't put the job back if a worker dies. It stays `running` until recovery finds it (section 7.8).

### 7.4 The worker

*Runs in: the app, on a worker thread. Talks to: Postgres, then the warehouse over HTTP.*

```java file="Worker.java"
private void processNextJob() throws SQLException, InterruptedException {
    Job job = database.claimJob();
    if (job == null) {
        Thread.sleep(EMPTY_QUEUE_WAIT_MILLIS);
        return;
    }
    PausePoint.reach("before-call", job.orderId());

    String shipmentId;
    try {
        shipmentId = warehouse.createShipment(job.orderId(), job.address(), job.attempt());
    } catch (WarehouseException e) {
        // It may have shipped anyway, so trying again is only safe if the key is the same every time
        System.out.println("attempt " + job.attempt() + " for " + job.orderId() + ": " + e.getMessage());
        database.putJobBack(job);
        return;
    }
    PausePoint.reach("after-shipment", job.orderId());

    database.finishJob(job, shipmentId);
    PausePoint.reach("after-done", job.orderId());
}
```

The worker repeats this for as long as the app is running: claim a job, call the warehouse, then save the result.

The comment in the `catch` block is especially important. A `WarehouseException` means **we didn't get a shipment ID**. It doesn't always mean the order didn't ship, so trying again is only safe with a key that stays the same.

**Any reply other than 200 or 201 counts as a failed call, including a 422.** `putJobBack` changes the job back to `waiting`, so a worker can retry it straight away, with no limit. If the warehouse were down, workers would keep trying without a pause. A 422 would keep failing if the same request were sent again. These tests never change an order's address after it's saved, so the app never gets a 422. Phase 3 covers retry limits and rejected orders.

Any other unexpected error stops the whole app:

```java file="Worker.java"
} catch (Throwable unexpected) {
    // If only this thread died, its job would stay stuck and nobody would notice.
    // So stop the whole app: the next start recovers the job.
    unexpected.printStackTrace();
    Runtime.getRuntime().halt(1);
}
```

If only one worker thread stopped, its job would be stuck and nobody might notice. Stopping the app makes the problem obvious, and recovery puts the job back at the next start. But a job that always causes an unexpected error would keep stopping the app. Phase 3 covers that too.

### 7.5 Calling the warehouse

*Runs in: the app. Sends: `POST /shipments` to **the warehouse on port 8119**.*

```java file="WarehouseClient.java"
private HttpRequest buildRequest(String orderId, String address, int attempt) {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(URL + orderId))
            .POST(HttpRequest.BodyPublishers.ofString(address));
    if (keyMode.equals("order")) {
        // The same key on every retry. "ship-" keeps it apart from other actions on the order, like a refund.
        request.header("Idempotency-Key", "ship-" + orderId);
    } else if (keyMode.equals("attempt")) {
        // A common mistake: each retry gets a new key, so the warehouse sees a new request
        request.header("Idempotency-Key", "ship-" + orderId + "-attempt-" + attempt);
    }
    return request.build();
}
```

This builds the request described in section 3. `attempt` is a common mistake: each retry gets a new key, so the warehouse thinks it's a new request. The key should identify the **action** ("ship this order"), not each attempt.

```java file="WarehouseClient.java"
/**
 * Limits the whole call, including the response body. HttpRequest's own timeout isn't enough:
 * Java 21 cancels it when the response headers arrive, so a stalled body could hang forever.
 */
private HttpResponse<String> sendWithinLimit(HttpRequest request) throws WarehouseException, InterruptedException {
    CompletableFuture<HttpResponse<String>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    try {
        return call.get(LIMIT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
        call.cancel(true);       // we stop waiting, but the warehouse may still create the shipment
        throw new WarehouseException("no reply within " + LIMIT_SECONDS + " s");
    } catch (ExecutionException e) {
        throw new WarehouseException("the call failed: " + e.getCause());
    }
}
```

- **The 5-second limit (`LIMIT_SECONDS`) covers the whole call, including the reply body.** Java 21 cancels `HttpRequest`'s own timeout when the [reply headers arrive](https://github.com/openjdk/jdk21u/blob/master/src/java.net.http/share/classes/jdk/internal/net/http/MultiExchange.java). If the body then stalled, the call could hang forever. This is based on the source code, not our tests.
- **`call.cancel(true)` stops us waiting and cancels the request on our side.** It can't undo anything the warehouse does. The warehouse may keep working and create the shipment anyway. Section 8 shows that happening.
- **By default, Java doesn't resend a `POST` that the server may have processed.** Over HTTP/1.1, which our client uses, it only resends one if it couldn't connect. This also comes from the source code. In the load tests, the warehouse got each order exactly once.

### 7.6 The warehouse handles the request

*Runs in: **the warehouse process**. Called by: our app's `POST /shipments`.*

This code is on the other side of the HTTP request. `FakeWarehouse.java` also contains three smaller classes. `ShipmentHandler` handles `POST /shipments`, `WarehouseTestHandler` handles the two `/test/` endpoints, and `WarehouseRecords` looks after the files, keys and counts. The warehouse starts as a separate program:

```java file="FakeWarehouse.java"
public static void main(String[] args) throws Exception {
    WarehouseRecords records = new WarehouseRecords(Path.of(args[0]));

    HttpServer server = HttpServer.create(new InetSocketAddress("localhost", PORT), 0);
    server.createContext("/shipments", new ShipmentHandler(records));
    server.createContext("/test/", new WarehouseTestHandler(records));
    // A thread for each request, so slow requests don't make the other requests queue
    server.setExecutor(Executors.newCachedThreadPool());
    server.start();
    System.out.println("READY warehouse on port " + PORT);
}
```

Each `POST /shipments` request then goes through this method in `ShipmentHandler`:

```java file="FakeWarehouse.java"
@Override
public void handle(HttpExchange exchange) throws IOException {
    String orderId = exchange.getRequestURI().getQuery().substring("orderId=".length());
    String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
    if (key == null) {
        key = NO_KEY;
    }
    int requestNumber = records.requestArrived(orderId, key);
    try {
        String address = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Thread.sleep(records.delayMillis);
        WarehouseReply reply = records.findOrCreateShipment(requestNumber, orderId, address, key);
        FakeWarehouse.reply(exchange, reply.status(), reply.text());
    } catch (InterruptedException e) {
        throw new IOException(e);
    } finally {
        records.requestFinished();
    }
}
```

The warehouse records the request, waits to simulate its work, then finds or creates the shipment and replies. `finally` makes sure `/test/active` stops counting the request, even if sending the reply fails.

This method in `WarehouseRecords` prevents duplicates:

```java file="FakeWarehouse.java"
/**
 * Looks up the key and creates the shipment as one step. Two requests with the same key
 * can't both find it missing, even if they arrive together.
 */
synchronized WarehouseReply findOrCreateShipment(int requestNumber, String orderId, String address, String key)
        throws IOException {
    Shipment original = shipmentsByKey.get(key);
    if (original == null) {
        Shipment created = createShipment(requestNumber, orderId, address, key);
        return new WarehouseReply(201, created.shipmentId());
    }
    if (original.orderId().equals(orderId) && original.address().equals(address)) {
        return new WarehouseReply(200, original.shipmentId());
    }
    return new WarehouseReply(422, "this key was already used with different details");
}
```

- **It's `synchronized`, so requests go through this step one at a time.** Without that, two requests with the same key could both find it missing and both create a shipment. The delay happens before this step, so requests can still overlap.
- **It only looks up the key.** It never checks whether the order ID has been used before. If it doesn't know the key, it calls the next method to create the shipment:

```java file="FakeWarehouse.java"
private Shipment createShipment(int requestNumber, String orderId, String address, String key) throws IOException {
    shipmentCount = shipmentCount + 1;
    Shipment shipment = new Shipment(String.format("SHP-%04d", shipmentCount), orderId, address);
    // Written before the reply is sent: from here on, the shipment exists whether or not the app finds out
    addLine(shipmentsFile, shipment.shipmentId() + "\t" + orderId + "\t" + key + "\t" + requestNumber
            + "\t" + Instant.now());
    if (!key.equals(ShipmentHandler.NO_KEY)) {
        shipmentsByKey.put(key, shipment);
    }
    return shipment;
}
```

The shipment is written to the file **before** the reply is sent. So the order has already shipped, even if our app crashes or stops waiting for the reply. Requests without a key are recorded as `none` (`NO_KEY`) and aren't remembered, so the warehouse treats each one as new.

### 7.7 Saving the result

*Runs in: the app, on a worker thread. Talks to: Postgres.*

```java file="Database.java"
/**
 * Saves the shipment ID and finishes the job together. It only checks the job's ID,
 * which is only safe while no other worker can have taken the same job.
 */
void finishJob(Job job, String shipmentId) throws SQLException {
    try (Connection connection = pool.getConnection()) {
        connection.setAutoCommit(false);
        insertShipment(connection, shipmentId, job.orderId());
        PausePoint.reach("mid-save", job.orderId());
        update(connection, "UPDATE jobs SET status = 'done' WHERE id = ?", job.id());
        connection.commit();
    }
}
```

The shipment ID and the job's `done` status are saved in one transaction. If the app dies partway through, neither is saved.

```java file="Database.java"
/** The same ID again changes nothing. A different ID for the same order adds a row, so we can see the duplicate. */
private static void insertShipment(Connection connection, String shipmentId, String orderId) throws SQLException {
    update(connection, "INSERT INTO shipments (shipment_id, order_id) VALUES (?, ?)"
            + " ON CONFLICT (shipment_id) DO NOTHING", shipmentId, orderId);
}
```

Saving the same shipment ID again doesn't add another row. A **different** ID for the same order does, so the table can hold a duplicate.

The last `UPDATE` in `finishJob` only checks the job ID. That's safe as long as no other worker can have taken the same job. With three copies of the app, that may not be true, so phase 2 tests what goes wrong.

### 7.8 Recovering after a restart

*Runs in: the app, once at startup in queue mode, before the workers start. Talks to: Postgres.*

```java file="Database.java"
/** Only safe while no other copy of the app is running: it takes back every running job. */
int recoverRunningJobs() throws SQLException {
    try (Connection connection = pool.getConnection()) {
        return update(connection, "UPDATE jobs SET status = 'waiting' WHERE status = 'running'");
    }
}
```

A crashed app leaves its claimed jobs as `running`. The next start puts them back to `waiting`, and the workers try them again. This is only safe when no other copy of the app is running. Otherwise, it could take jobs that another copy is still working on.

It also has two known gaps that phase 2 is designed to fix with *leases*. A lease gives a worker a job for a limited time. If it runs out, another worker can take the job:

- **Other machines:** the port check can't find a copy of the app running on another machine.
- **Late claims:** if the app dies just after sending a claim, Postgres could commit it after recovery has finished. That job would stay `running` until the next restart. We haven't tested this.

### 7.9 The two direct modes: why a queue is needed

*Run in: the app, on a checkout thread. Talk to: Postgres and the warehouse over HTTP.*

In these modes, there aren't any workers. **The checkout thread calls the warehouse while the customer waits.** `save-first` mode uses `saveThenShip`, and `ship-first` mode uses `shipThenSave`:

```java file="CheckoutHandler.java"
private int saveThenShip(String orderId, String address) throws Exception {
    SavedOrder saved = database.saveOrder(orderId, address);
    if (saved != SavedOrder.NEW) {
        return statusFor(saved);
    }
    PausePoint.reach("between-steps", orderId);
    String shipmentId = warehouse.createShipment(orderId, address, 1);
    database.saveShipment(shipmentId, orderId);
    return 201;
}

private int shipThenSave(String orderId, String address) throws Exception {
    String shipmentId = warehouse.createShipment(orderId, address, 1);
    PausePoint.reach("between-steps", orderId);
    return statusFor(database.saveOrderAndShipment(orderId, address, shipmentId));
}
```

Our database and the warehouse can't share a transaction, so the app can crash between the two steps. Each mode then fails in a different way:

- **`save-first`:** the order is saved but never ships.
- **`ship-first`:** the order ships, but our database has no record of it.

Checkout also takes at least as long as the warehouse call, and it can take much longer under load. In test 1, each call took 3 seconds, so 20 threads could handle about 20 ÷ 3 ≈ 6.7 orders a second. But 10 arrived every second, so orders had to wait longer and longer for a free thread. Checkout averaged 17.7 s in `save-first` mode (test 1). In queue mode, it averaged 6 ms for orders due in test 3's first 60 seconds, when the warehouse was equally slow. [OBSERVATIONS.md](OBSERVATIONS.md) has the full results.

Queue mode can save the order and its job together because both are in our database. The warehouse call comes later. The job means it can be retried, and the key makes retrying safe.

## 8. What can go wrong between the steps

### The app crashes

In queue mode with the `order` key, we killed the app at seven points:

| Crash point | When the app dies | What's left | How it recovers |
|---|---|---|---|
| **A** `before-commit` | The order and job have been inserted but not committed | Nothing | The client wasn't told it was saved, so it can send the order again |
| **B** `before-reply` | The order and job are saved, but checkout hasn't replied | Both rows | A worker ships the order. If the client sends it again, checkout finds the saved order |
| **C** `before-call` | The job has been claimed, but the warehouse hasn't been called | A `running` job | Recovery puts the job back |
| `during-call` | The warehouse is still handling the request | A `running` job, and a request that **keeps going** | Recovery puts the job back. The retry uses the same key, so only one shipment is created |
| **D** `after-shipment` | The warehouse has replied, but we haven't saved the shipment ID | A shipment and a `running` job | The same, and the retry gets the original shipment ID |
| `mid-save` | The shipment ID has been inserted but not committed | A shipment and a `running` job. Our database changes are rolled back | The same as D |
| **E** `after-done` | Everything has been saved | Finished work | Nothing to do |

The client sent the same order again after each restart. All 21 runs (three at each point) ended with **one order, one job and one shipment**.

**D shows why retrying isn't enough without a stable key.** The order has shipped, but nothing in our database says so. Retrying is the only way for the app to find out, but it could ship the order twice. We also tested D with the other two settings. `none` and `attempt` each created two shipments in all three of their runs, while `order` created one.

### The reply takes too long

This can create a duplicate without a crash. In test 5, the first request takes 6 seconds, but the app gives up after 5. It puts the job back, and a worker tries again (section 7.4). The delay drops to 100 ms for the retry. These are the warehouse's own times from a run without a key ([all six timelines](results/analysis/late-shipment-output.txt)):

```text
0.00 s  request 1 arrives, key: none
4.99 s  request 2 arrives, key: none        ← the app gave up on request 1 and tried again
5.09 s  SHP-0001 created by request 2       ← the app should save this and finish the job next
6.01 s  SHP-0002 created by request 1       ← the app is no longer waiting for this reply
```

The arrows are our notes. The app stopped waiting for request 1, but **the warehouse kept working on it**. It created a second shipment about 0.9 seconds after the first. The app should have finished the job by then, although we didn't record exactly when. With the `order` key, the warehouse still got both requests but only created one shipment.

## 9. How the tests cause failures and check the results

`PausePoint` is the only test-only class inside the app. The other programs and scripts in this section are separate from it. A real shop wouldn't need any of them to run, though it would need a check like the one `Checker` does.

### OrderClient: the customers

*Runs in: its own process. Calls: the app's `PUT /orders/{id}`.*

```java file="OrderClient.java"
long start = System.nanoTime();
for (int i = 0; i < orderCount; i++) {
    long dueMillis = i * 1000L / ordersPerSecond;
    sleepUntil(start, dueMillis);
    OrderRequest request = new OrderRequest(i + 1, start, dueMillis, results);
    request.start();
    requests.add(request);
}
for (OrderRequest request : requests) {
    request.join();
}
```

In load tests, the client sends 10 orders a second on a fixed schedule, even when replies are slow. This is called an *open loop*. Each order has its own thread, so one slow reply doesn't delay the next order. The client waits up to 60 seconds for each reply. Latency is measured from when each order was **due**, so any delay in sending it counts too. Crash and timeout tests use a single order.

### PausePoint and `kill -9`: real crashes at a chosen point

*`PausePoint` runs in: the app. `kill -9` is sent by: `crash.sh`.*

```java file="PausePoint.java"
static void reach(String point, String orderId) {
    if (!point.equals(chosen)) {
        return;
    }
    System.out.println("PAUSED at " + point + " for " + orderId);
    while (true) {
        try {
            Thread.sleep(Long.MAX_VALUE);
        } catch (InterruptedException keepWaiting) {
            // Only kill -9 ends the pause
        }
    }
}
```

When the app reaches its chosen pause point, it prints a message and waits. The script sees the message, kills the app with a real `kill -9`, then restarts it without a pause point:

```bash file="crash.sh"
start_app app-1.log "$MODE" "$KEY" $WORKERS "$POINT"
send_order client-1.txt &
CLIENT=$!
wait_for_crash_point
echo "kill -9 at $(date +%T.%3N), app process $APP_PID" | tee "$RUN/crash.txt"
crash_app
wait $CLIENT

start_app app-2.log "$MODE" "$KEY" 4 none
if [ "$RESEND" = resend ]; then
  send_order client-2.txt
  grep -q "Orders confirmed: 1 of 1" "$RUN/client-2.txt" || mark_invalid "the order sent after the restart wasn't confirmed"
fi
```

The pause only controls the timing. The crash is real, so none of the app's cleanup code runs. The warehouse is a separate process, so it keeps running. `during-call` doesn't use a pause. Instead, the script waits until the warehouse has recorded the request.

### Checker: finding duplicates we can't see

*Runs in: its own process, after the test. Reads: Postgres, the client's file and the warehouse's two files. It doesn't use any of the app's code.*

Our database can't show every duplicate. In test 4 without a key, the app crashes before saving `SHP-0001`, and the retry creates `SHP-0002`. **Our database has one shipment, but the warehouse has two.** Nothing in our tables gives away the missing one.

The checker uses Postgres's `COPY` command to load the client's and warehouse's files into temporary tables that only its connection can see. It then looks for duplicates using **only the warehouse's records**:

```sql file="Checker.java"
SELECT order_id || ' has ' || count(*) || ' shipments: ' || string_agg(shipment_id, ', ' ORDER BY shipment_id)
FROM warehouse_shipments
GROUP BY order_id HAVING count(*) > 1 ORDER BY order_id
```

A separate query compares the warehouse's records with our `shipments` table. It finds IDs that only one side has:

```sql file="Checker.java"
CREATE TEMP TABLE unmatched_shipments AS
SELECT coalesce(w.order_id, s.order_id) AS order_id,
       w.shipment_id AS warehouse_has, s.shipment_id AS we_saved
FROM warehouse_shipments w
FULL JOIN shipments s ON s.shipment_id = w.shipment_id AND s.order_id = w.order_id
WHERE w.shipment_id IS NULL OR s.shipment_id IS NULL
```

The report lists each problem under one of these names. Each one has its own query in `Checker.java`:

| Problem | Meaning |
|---|---|
| **LOST** | The client was told the order was saved, but it isn't in Postgres |
| **DUPLICATE** | The warehouse has more than one shipment for the order |
| **MISSING** | We have the order, but the warehouse has no shipment for it |
| **UNEXPECTED** | The warehouse has a shipment for an order we don't have |
| **NOT SAVED** | The warehouse has a shipment ID that we haven't saved for that order |
| **NOT FOUND** | We saved a shipment ID that the warehouse doesn't have for that order |
| **NO JOB**, **NOT DONE**, **DONE WITHOUT SHIPMENT** | Queue mode only: an order without a job, an unfinished job, or a finished job without a saved shipment ID |

### Waiting until it's safe to check

```bash file="common.sh"
# A request that's still running could create a shipment after we check, so wait for the queue to
# clear first, and then for the warehouse. If either takes too long, the result is INCOMPLETE.
wait_until_settled() {
  SETTLED=unsettled
  wait_for_zero unfinished_jobs && wait_for_zero active_requests && SETTLED=settled
}
```

In test 5, the second shipment can appear after the job is done. If we checked too early, we could miss it. So the script waits until there are no unfinished jobs, then uses `GET /test/active` to wait for the warehouse's requests to finish. The order matters: a waiting job could still send a new request.

The result also depends on whether the test really happened:

| Result | Meaning |
|---|---|
| **PASS** | Every check passed |
| **FAIL** | The checker found at least one problem. Some tests are meant to fail |
| **INCOMPLETE** | Something was still running after a 60-second wait, so more shipments could still appear |
| **INVALID** | The test didn't really happen. For example, it needed the warehouse to get the request twice, but it didn't |

That last check is important. **One shipment doesn't prove the key worked if the warehouse only got one request.** Some tests need a retry: `during-call`, D, `mid-save` and test 5. They only count if the warehouse got two requests. With the `order` key, both must use the same key.

Two other scripts test the tools themselves. `warehouse-test.sh` uses `curl` to check how the warehouse handles keys. `checker-test.sh` gives the checker made-up records with known problems.

## 10. Questions readers may ask

**Is the warehouse part of our app?**
No. It's a separate server, on port 8119, that stands in for another company. Our app, on port 8111, can only send it HTTP requests. It's in the same Maven project only to make the demo easier to build. See [section 2](#2-whats-running).

**Why is it called "one server" if there are two?**
It means one copy of *our* app. We don't control the warehouse. Phase 2 runs three copies of our app.

**Could we put everything in `saveThenShip` into one transaction?**
That would fix a crash before the call, because nothing would be saved or shipped. But if the app crashed after the warehouse shipped and before we committed, our order would be **rolled back while the parcel still shipped**. If the call timed out, the order would also be rolled back, but the warehouse might still ship it. Each checkout would hold a database connection during the call too. We worked this out from the code and haven't tested it. See [section 7.9](#79-the-two-direct-modes-why-a-queue-is-needed).

**Would this happen if everything were in one monolith?**
It depends on where the shipment is created. If it's just another row in the same database, saved in the same transaction as the order, then no. What matters is **where the transaction ends, not where the service ends**. A monolith has the same problem when it calls an outside API, sends an email or uses a second database. It can even happen with one database, if the two changes are in separate transactions. Our app is already a monolith, with checkout and workers in one process. It still has this problem, because the warehouse is outside its transaction.

**Why doesn't `shipments` allow only one row per order?**
That couldn't stop the warehouse creating a second shipment. It would only stop us recording it. See [section 4](#4-where-the-data-is-kept).

**If the request includes the order ID, why do we need a key?**
This warehouse only records the order ID and doesn't use it to check for duplicates. Section 3 shows `order-0002` shipping twice. Some real APIs may prevent duplicates using your order ID, so check what your provider does.

**Why does the client choose the order ID?**
If it never gets a reply, it can send the same order again with the same ID. In queue mode, checkout recognises the ID and doesn't create a second order. If the server chose the ID, the client wouldn't know it without a reply.

**What if the warehouse doesn't support idempotency keys?**
You need another way to find out whether an order has shipped, such as looking it up by order ID. Even then, a slow request could create a shipment after you check. With neither option, the app can't guarantee exactly one shipment after a timeout: retrying could ship the order twice, and not retrying could mean it never ships.

**What if the warehouse is down?**
Calls fail, so the jobs go back to `waiting` and are retried straight away, with no delay or limit. Phase 3 covers this. We haven't tested it yet.

**What if Postgres is down?**
If Postgres is down when the app starts, the app won't start, because HikariCP tries to connect straight away. If it goes down later, workers treat the database error as unexpected, so in queue mode the whole app stops. Until then, or in the direct modes, checkout returns a 500. Both can wait up to 30 seconds for a connection first, which is HikariCP's default. This is based on our code and HikariCP's source code. We haven't tested it.

**Why not use Kafka?**
Checkout and the workers share one database, so the `jobs` table is enough to pass work between them. Kafka would be useful when separate services have their own databases, which is phase 4. Even then, it can't make the warehouse call part of a transaction, so we'd still need the key.

## 11. What this doesn't cover

- **Real network problems:** everything runs on one machine. Connections dropping partway through a request weren't tested.
- **Crashing with several orders in progress:** crash and timeout tests use one order at a time.
- **Postgres or the warehouse being down, crashing or restarting.** If the warehouse restarted, it would forget its keys.
- **A claim that commits after recovery has run** (section 7.8).
- **How the app handles a 422.** Section 7.4 describes what it does, based on the code. We only tested the warehouse's side.
- **Two checkout requests with the same ID at the same time.** Section 7.2 describes what we expect, based on the Postgres docs.
- **Keys expiring.** The warehouse remembers keys for as long as it's running. Real providers may delete them. For example, Stripe says its [API v1 keys](https://docs.stripe.com/api/idempotent_requests) can be removed once they're at least 24 hours old. Phase 3 covers this.
- **Addresses:** the checker doesn't compare them, so it wouldn't notice a first request sent to the wrong address.

[OBSERVATIONS.md](OBSERVATIONS.md) has more limits and open questions. The links to OpenJDK, Oban and Postgres source code aren't fixed to exact versions, so that code could change.
