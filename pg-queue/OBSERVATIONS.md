# Observations: Postgres as a job queue, and a poison message

Two experiments on one `jobs` table:
1. **How a worker takes a job:** no lock, `FOR UPDATE`, and `FOR UPDATE SKIP LOCKED`.
2. **A poison message:** one job that crashes every worker that takes it, and what a retry limit needs to actually work.

The runs were done on 2026-11-29.

## Setup

| | |
|---|---|
| Database | Postgres 17 in Docker on port 5438, default settings, `READ COMMITTED` |
| Machine | 12-core laptop (WSL2). The app and the database share the same CPUs |
| App | Java 21 with the plain JDBC driver (`DriverManager`). Each worker is a thread with its own connection; to Postgres that looks the same as separate worker processes |
| Tables | `jobs (id, payload, status, worker, attempts, locked_until)`: the queue. `emails_sent (job_id, worker)`: one row per email actually sent, so a job that ran twice shows up twice |

Why teams use Postgres as a queue: there's nothing extra to run, and a job can be inserted **in the same transaction** as the business change that needs it (the order and its "send confirmation" job commit together, or neither does). Rails 8's default job backend, [Solid Queue](https://github.com/rails/solid_queue), works this way, and so do [River](https://brandur.org/river) (Go) and [Oban](https://elixirforum.com/t/oban-reliable-and-observable-job-processing/22449/13) (Elixir). All three take jobs with `FOR UPDATE SKIP LOCKED`.

---

# Experiment 1: how a worker takes a job

[QueueDemo.java](src/main/java/demo/QueueDemo.java): 200 jobs ("email customer N their invoice"), 10 workers, 20 ms per email. 10 workers could do it in 200 × 20 ms / 10 = **0.4 s**. Each worker loops until the queue is empty:

| Mode | How a worker takes the next job |
|---|---|
| `nolock` | Autocommit. `SELECT id FROM jobs WHERE status = 'pending' ORDER BY id LIMIT 1`, then `UPDATE jobs SET status = 'running'`, send, mark done |
| `forupdate` | One transaction per job: `SELECT ... ORDER BY id LIMIT 1 FOR UPDATE`, send, mark done, `COMMIT` (which releases the lock) |
| `skiplocked` | The same, with `FOR UPDATE SKIP LOCKED` |

"Waiting on a lock" is sampled from `pg_stat_activity` every 10 ms (`wait_event_type = 'Lock'`) and averaged over the run.

## Results (4 runs each with the final code; `nolock` duplicates are from 8 runs)

| Mode | Total time | Jobs/s | Emails for 200 jobs | Time to claim a job (avg / worst) | Workers waiting on a lock (avg) | Workers that got any job |
|---|---|---|---|---|---|---|
| `nolock` | 670–876 ms | 228–298 | **262–382** (62–182 duplicates) | 1.4–1.5 ms / 10–12 ms | 0.0–0.1 of 10 | 10 of 10 |
| `forupdate` | **4,458–4,515 ms** | **44** | 200 | **58–110 ms / 0.8–4.1 s** | **8.9–9.0 of 10** | **5–7 of 10** |
| `skiplocked` | 509–530 ms | 377–392 | 200 | 0.4–0.7 ms / 1–8 ms | 0.0 of 10 | 10 of 10, 20 jobs each |

A `nolock` run:
```
Emails sent          : 308 for 200 jobs   (108 duplicates)
For example:
  customer-1 got 10 emails, from worker-7, worker-5, worker-6, worker-8, worker-1, worker-9, worker-2, worker-10, worker-3, worker-4
  customer-2 got 2 emails, from worker-7, worker-5
```
A `forupdate` run:
```
Workers waiting on a lock, on average (pg_stat_activity): 9.0 of 10
Emails per worker    : 51, 37, 36, 28, 21, 20, 7   (3 workers sent none)
```

## What the numbers show

1. **Without a lock, jobs run more than once, and the queue table doesn't show it.** Every run sent 31–91% more emails than there were jobs. Customer 1 got between 4 and 10 emails in the runs I printed, because all 10 workers start at the same moment, all read job 1, and only then mark it `running`. Marking the job is a separate statement after the read, so it's the same read-then-write gap as the lost update in `pg-concurrency`. The worst part: afterwards the `jobs` table said exactly what you'd hope, 200 jobs, all `done`. The duplicates were visible only in the side effect (`emails_sent`), which in production is a customer's inbox. It was also slower than `skiplocked`, because the duplicate emails were wasted work.

2. **`FOR UPDATE` stops the duplicates but makes 10 workers as fast as 1.** 4.5 s instead of 0.5 s, and in every sample 9 of the 10 workers were waiting on a lock. Every worker asks for "the oldest pending job", which is the same row, so they all queue on that row's lock. When the holder commits, the waiters re-check the row, see it's `done`, move on to the next one and collide there again. It's the hot row from `pg-concurrency` experiment 2, except the hot row moves down the table. One job at a time × 200 jobs × ~22 ms ≈ 4.4 s, as measured. Solid Queue's README warns about exactly this: without `SKIP LOCKED`, "you might run into lock waits if you run multiple workers for the same queue".

3. **`FOR UPDATE` is also unfair: 3 to 5 of the 10 workers never got a single job.** The worst wait for a job was 0.8–4.1 s, while the average was 58–110 ms. Each commit starts a race for the next row, and the waiting workers aren't served in turn; some lose every race. From the outside, those workers look busy (they're running a query), but they never do any work.

4. **`SKIP LOCKED` is correct and parallel.** 510–530 ms, no duplicates, claims under a millisecond, and exactly 20 jobs per worker in every run. It's still a `FOR UPDATE`, so a locked job can't be taken twice. The only difference is that a worker that finds a locked row skips it and takes the next one, instead of waiting. The lock *is* the "this job is taken" mark, so taking a job and marking it are one atomic step, with no gap like in `nolock`. The extra 0.1 s over the ideal 0.4 s is each job's claim and commit round trips.

5. **The price of this design is a transaction that stays open while the job runs.** Each running job holds a connection and a row lock until it commits. In return, a worker that dies has its transaction rolled back by Postgres, and its job is immediately available to the others, with no timeout to tune. That same property is what turns a poison message into an outage in experiment 2.

---

# Experiment 2: a poison message

[PoisonDemo.java](src/main/java/demo/PoisonDemo.java): 100 jobs ("send the confirmation for order N", payload = the order id), 3 workers using the `skiplocked` claim from experiment 1, 50 ms per email. Job 3 comes from a new version of the checkout service that writes `ORD-3` instead of `3`. `Integer.parseInt("ORD-3")` throws, nothing catches it, and **the worker process crashes**.

The crash is simulated: the worker's top-level loop plays Kubernetes. It closes the worker's connection, which makes Postgres roll back its open transaction just as it would for a dead process. It runs none of the worker's code, then starts the worker again after **1 s**. Real restarts are slower: a new JVM takes seconds, and Kubernetes' CrashLoopBackOff waits 10 s, then 20 s, 40 s, … up to 5 minutes ([KEP-4603](https://www.kubernetes.dev/resources/keps/4603/)).

| Mode | What happens to a job that crashes the worker |
|---|---|
| `healthy` | No bad job: the baseline |
| `retry-forever` | The rollback puts it back in the queue. No limit |
| `limit-in-tx` | Inside the job's transaction, `UPDATE jobs SET attempts = attempts + 1`, and dead-letter the job once attempts > 3 |
| `dlq` | One autocommit statement claims the job **and** counts the attempt: `UPDATE jobs SET status = 'running', attempts = attempts + 1, locked_until = now() + 2 s WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING ...`. A job whose lease ran out can be claimed again. More than 3 attempts → `status = 'dead'` (the dead letter queue) and an alert |

## Results (3 runs each; the runs matched to within a few ms)

| Mode | Good jobs done | Worker crashes | Job 3 afterwards | Dead letter queue |
|---|---|---|---|---|
| `healthy` | 100 of 100 in **1.86 s** | 0 | – | 0 |
| `retry-forever` | **3 of 99 after 15 s** (gave up) | **45** | `pending`, attempts 0 (not counted) | 0 |
| `limit-in-tx` | **3 of 99 after 15 s** (gave up) | **45** | `pending`, **attempts 0** | 0 |
| `dlq` | 99 of 99 in **2.17–2.23 s** | 3 | `dead`, attempts 4 | **1** (after about 6 s) |

What `retry-forever` printed every second (the same 3 crash lines in between, every second):
```
  worker-3 crashed: java.lang.NumberFormatException: For input string: "ORD-3"   (restarting in 1000 ms)
  worker-2 crashed: java.lang.NumberFormatException: For input string: "ORD-3"   (restarting in 1000 ms)
  worker-1 crashed: java.lang.NumberFormatException: For input string: "ORD-3"   (restarting in 1000 ms)
   4 s   done   3   waiting  97   dead 0   oldest waiting: job 3   crashes so far 12
```
And `dlq`:
```
  worker-2 crashed: java.lang.NumberFormatException: For input string: "ORD-3"   (restarting in 1000 ms)
   1 s   done  36   waiting  64   dead 0   oldest waiting: job 3   crashes so far 1
   2 s   done  89   waiting  11   dead 0   oldest waiting: job 3   crashes so far 1
  worker-1 crashed: ...
   3 s   done  99   waiting   1   dead 0   oldest waiting: job 3   crashes so far 2
  worker-1 crashed: ...
   6 s   done  99   waiting   1   dead 0   oldest waiting: job 3   crashes so far 3
ALERT: job 3 (payload "ORD-3") failed 3 times, moved to the dead letter queue
```

### Extra test: retry straight away instead of crashing

With the restart delay set to 0 (close to "catch the exception, roll back, take the next job"), `retry-forever` did drain the good jobs, in **3.4–3.7 s** (twice the healthy time). But job 3 failed **4,173–4,266 times in 15 s**, about 280 times a second, and would have gone on forever.

## What the numbers show

6. **One bad job stopped the whole queue, even with `SKIP LOCKED` and 3 workers.** 3 of 99 good jobs in 15 s, against all 100 in 1.9 s without it. There were 45 crashes, exactly 3 per second: every worker crashed once per restart, every time. The crash rolls back the claim, so job 3 is unlocked and is again the oldest pending job. `SKIP LOCKED` only skips a job *while someone holds it*, and the bad job is held only for the millisecond between being claimed and crashing the worker. So every restarted worker takes job 3 first. The only good jobs done were 1, 2 and 4, taken in the first instant before the loop set in. A FIFO queue keeps a poison message at its head, and everything behind it waits. With real restart times of 10 s to 5 minutes, the same loop would just be slower to show up.

7. **The symptoms were all there, but none of them named the job.** The `done` count stopped moving, `waiting` stayed at 97, the oldest waiting job was job 3 for the full 15 s, the same exception appeared every second in the logs, and the restart count kept climbing. But nothing in the table said "job 3 has failed 45 times", because nothing had counted.

8. **Counting attempts inside the job's transaction doesn't work: after 45 crashes, job 3 still had `attempts 0`.** The `attempts + 1` was part of the transaction the crash rolled back, so the record of the failure disappeared together with the failure. The retry limit in `limit-in-tx` is correct code that can never trigger. Incrementing the counter in a `catch` block after the rollback would work for exceptions, but not for real crashes (out of memory, `kill -9`, a node going away), where no code of the worker runs at all.

9. **Counting the attempt when the job is claimed, in its own commit, fixes it.** The good jobs were all done in 2.2 s (vs. 1.86 s healthy), there were 3 crashes instead of an endless loop, and job 3 sat in the dead letter queue with `attempts 4`: 3 deliveries that crashed, and a 4th that set it aside without running it. Brokers count the same way, on delivery rather than on failure: SQS moves a message to its dead-letter queue when its receive count exceeds `maxReceiveCount` ([AWS docs](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-dead-letter-queues.html)). RabbitMQ quorum queues count a consumer crash or lost connection as a failed delivery, and since 4.0 drop or dead-letter a message after 20 by default ([RabbitMQ docs](https://www.rabbitmq.com/docs/quorum-queues)).

10. **Counting at claim time needs a lease, and the lease also slowed the retries down.** Because the claim commits straight away, no lock is left to be released when the worker crashes; the job comes back only when its 2 s lease runs out. That's why the other jobs got through: job 3 could crash a worker at most once every 2 s (at about 0, 2 and 4 s, dead at 6 s), and the remaining time went to real work. The 0.3 s over the healthy run is one worker out for 1 s after the first crash. The cost: a job that runs longer than its lease is taken by a second worker while the first is still running it (see `cron-every-server` observation 10).

11. **Retrying immediately hides a poison message instead of exposing it.** In the extra test, the queue drained and would look roughly healthy on a dashboard. But one worker's worth of capacity went to failing job 3 about 280 times a second, flooding the logs and the database, forever. A retry limit with a delay between attempts is what turns that into a single alert.

---

## Production tradeoffs

**What to configure**
- Take jobs with `FOR UPDATE SKIP LOCKED`, one job (or a small batch) per worker. Not a plain `SELECT` then `UPDATE`, and not a plain `FOR UPDATE`.
- Decide where the attempt is counted. If a job can crash its worker, the count must be committed *before* the job runs, which means claim-and-commit with a lease (`locked_until`) instead of a lock held for the whole job. Check where your job library increments its attempt counter.
- A maximum number of attempts with a growing delay between them. Too low, and a 30-second SMTP outage sends good jobs to the dead letter queue. Too high, and a poison job keeps eating capacity. Errors that can never succeed (a payload that doesn't parse) can be dead-lettered on the first failure.
- A lease longer than the slowest job, or a heartbeat that extends it. Otherwise live jobs get taken twice.
- If the lock is held while the job runs: one connection per running job (size the pool for it), and keep jobs short, since a long open transaction also holds back vacuum.
- Keep the jobs table small: delete or archive finished jobs, and consider a partial index `WHERE status = 'pending'`.

**What can go wrong**
- Without a lock, duplicates that only show up downstream (experiment 1, observation 1).
- With a plain `FOR UPDATE`, workers that queue behind each other, and some that never get work.
- A poison job at the head of a FIFO queue stopping everything behind it.
- A retry counter that the crash rolls back.
- A dead letter queue that nobody looks at, which is just a slower way to lose the job.
- Jobs are delivered at least once with any of these designs (a worker can send the email and crash before marking the job done), so the job itself has to be safe to run twice. That's the at-least-once item in the roadmap.

**What to monitor**
- Queue depth and the age of the oldest pending job. Depth alone looks normal during a slow drain; a stuck head of the queue shows up as an age that keeps growing. SQS publishes this as `ApproximateAgeOfOldestMessage`.
- Dead letter queue size above 0: alert a person.
- Worker restarts (Kubernetes restart count, `CrashLoopBackOff`) and the same error repeating in the logs.
- Lock waits: `SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'`. Steadily high means workers are queueing on rows (`FOR UPDATE` without `SKIP LOCKED`).

## Takeaway

Take jobs with `FOR UPDATE SKIP LOCKED`. Without a lock, jobs run twice and the queue table won't tell you. With a plain `FOR UPDATE`, ten workers do the work of one. And give every queue a retry limit and a dead letter queue with an alert on it, counting the attempt when the job is taken, in a commit of its own, because a crash rolls back anything written in the job's own transaction, including the count meant to stop it.

## Caveats

- Workers are threads in one JVM, each with its own connection. The crash is simulated by closing the connection and waiting 1 s. That's what Postgres sees when a process dies, but a real crash also loses in-memory state, and real restarts take much longer.
- Everything ran on one machine with no network latency. Over a real network, the gap between `SELECT` and `UPDATE` in `nolock` is longer, which probably means more duplicates (not measured).
- All jobs were inserted before the workers started. In production jobs arrive continuously, so the "oldest job" age is a more useful signal there than here.
- The dead letter queue is simply `status = 'dead'` in the same table. A separate table works just as well.
- In a few early `skiplocked` runs, a single 10 ms sample caught up to 7 sessions waiting on a `transactionid` lock. It didn't happen again in 18 later runs, and claims stayed under 8 ms throughout.

## Open questions

- Why exactly does `FOR UPDATE` starve some workers: which worker wins the next row after a commit?
- What were the rare `transactionid` waits under `SKIP LOCKED`?
- How do the results change with jobs that take seconds instead of milliseconds, and with a lease extended by a heartbeat?
- Splitting permanent from temporary errors: dead-letter a parse error at once, retry a timeout with backoff. How much capacity does that save?

## How to reproduce

```bash
cd pg-queue
docker compose up -d
mvn -q compile

# Experiment 1 (run each more than once)
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=nolock
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=forupdate
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=skiplocked

# Experiment 2
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=healthy
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=retry-forever
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=limit-in-tx
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=dlq

# Extra test: set RESTART_MILLIS = 0 in PoisonDemo.java, then run retry-forever again
```
