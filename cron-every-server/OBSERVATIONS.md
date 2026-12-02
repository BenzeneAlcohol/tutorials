# Observations: a cron job on every server

Run on 2026-11-23, twice per case.

## Setup
- **Database:** Postgres 17 in Docker on port 5435, with 5 customers.
- **App:** 3 separate Java processes running the same app code ([InvoiceServer.java](src/main/java/demo/InvoiceServer.java)). Each has the same scheduled job, like Spring's `@Scheduled(cron = "0 0 9 1 * *")`: email every customer their invoice for 2026-12.
- **Timing:** [three-servers.sh](three-servers.sh) makes all 3 schedulers fire at the same moment. With `late`, server-3 fires 3 seconds after the others.
- **Email:** simulated, taking 200 ms per email. Each email sent is recorded in `invoices_sent`, so the database itself shows the duplicates.

## Results

| Mode | What each server does | Emails sent (correct = 5) |
|---|---|---|
| `naive` | Runs the job | **15, 15**: every customer got 3 invoices |
| `check` | Before each email: "is there already a row for this customer and month?" | **15, 15** |
| `lock` | Tries to take a job lock first; skips the job if it's taken | **5, 5**, all sent by the one server holding the lock |
| `lock late` | Same, but server-3 fires 3 s late | **10, 10**: server-3 found the lock free again and re-ran the whole job |
| `idempotent` | Every server runs the job, but claims each invoice with `INSERT ... ON CONFLICT DO NOTHING` (unique on customer + month) *before* sending | **5, 5**, shared across the servers |
| `idempotent late` | Same, server-3 fires 3 s late | **5, 5**: server-3 found every invoice already claimed |
| `lock crash` | server-1 takes the lock, sends 1 email, then crashes (`halt`, like `kill -9`) | **1, 1**: the others saw the lock taken and skipped; 4 customers got nothing, and nobody retried |
| `idempotent crash` | server-1 claims alice and sends, claims bob, then crashes before sending | **4, 4**: the others sent carol, dave and erin; **bob is recorded as sent but never got an email** |

What the database showed after `naive`:
```
       email       | invoices_sent |           sent_by
-------------------+---------------+------------------------------
 alice@example.com |             3 | server-2, server-1, server-3
 bob@example.com   |             3 | server-2, server-1, server-3
 ...
```

## What the numbers show

1. **A scheduler inside the app runs once per instance.** `@Scheduled`, `setInterval`, Quartz in memory and Celery beat inside each pod all work this way: every copy of the app has its own scheduler, and none knows the others exist. With 3 instances, the job ran 3 times. It looked correct with one server, so this usually appears the day the app is scaled out.

2. **"Check before sending" doesn't help: 15 emails, the same as doing nothing.** All 3 servers checked customer 1 at the same moment, all saw "not sent yet", and all sent. It's the same check-then-act race as the lost update in `pg-concurrency`. The check and the action aren't one atomic step, so the gap between them is where the duplicates come from.

3. **A job lock lets only one server run the job.** The lock is a row in `job_locks` with an expiry time (a *lease*), taken with one atomic `UPDATE ... WHERE locked_until < now()`, the way ShedLock works. Exactly one `UPDATE` succeeded; the other servers updated 0 rows and skipped the job. The expiry uses the **database's** clock (`now()`), so the servers' own clocks don't matter.

4. **A lock only stops jobs that run *at the same time*.** In `lock late`, server-2 finished in about 1 s, and the 2-second lease ran out before server-3's scheduler fired. Server-3 took the free lock and sent all 5 invoices again. The lock prevents overlap, not a second run. The same thing happens if:
   - the lease is shorter than the job (ShedLock's `lockAtMostFor` set too low),
   - a server restarts and its scheduler "catches up" a missed run,
   - someone re-triggers the job by hand.

5. **Making each invoice impossible to send twice fixed every case.** The unique constraint on `(customer_id, month)` means that, for each invoice, only one server's `INSERT` succeeds; the others insert 0 rows and skip that customer. It held when servers ran at the same time and when one fired late. It didn't need a lock at all.

6. **A crash in the middle shows what each approach does when the job is half-finished.**
   - **Lock:** the crashed server still "held" the lock, because the lease runs out on its own and no cleanup code ran. The other two servers had already fired, seen the lock taken, and skipped. Result: 1 of 5 invoices, and **no one retries**. The lease expiring 2 s later doesn't help, because the schedulers won't fire again until next month. A lock without an expiry would be worse: it would stay taken forever, and the job would never run again.
   - **Idempotent:** the other servers carried on and sent everything that was still unclaimed (4 of 5). The one invoice the crashed server had *claimed but not yet sent* (bob) is lost, and the table **wrongly says it was sent**. This is the at-most-once tradeoff from the table below, now measured.
   - Neither approach recovers on its own. Recovery needs a record of *what was finished*, plus something that retries the rest (see "Production tradeoffs").

7. **Bonus: the idempotent version spreads the work.** Different servers sent different invoices (alice by server-1, bob by server-2, carol by server-3, ...), because each server claims whichever invoice is still free.

## Solutions: normal → good → best

| Level | Solution | Why it works | What it costs / where it breaks |
|---|---|---|---|
| Not a fix | Check before acting | — | Race: still 3× (measured) |
| **Normal** | Enable the job on **one** server only (a config flag, or a separate deployment with 1 replica) | Only one scheduler exists | *(not demoed)* A single point of failure: if that instance is down or being deployed at 09:00, **nobody** sends invoices. Easy to misconfigure when all instances share one config. During a rolling deploy, the old and new instance may both run |
| **Good** | A **job lock** in a shared store: a lease row (ShedLock), `pg_try_advisory_lock`, or Redis `SET NX PX` | Any server can run the job, but only one at a time, so losing one server is fine | Only prevents *overlap*: a late or re-triggered run repeats the whole job (measured: 10 emails). The lease length is a guess: too short and two run; too long and a crashed holder blocks the next run |
| **Best** | **Make the work idempotent**: record a unique key per unit of work (customer + month) *before* doing it, enforced by the database | Duplicates are impossible however many times, or wherever, the job runs | Needs a natural key per unit of work. Claim-then-send is **at-most-once**: if a server crashes after claiming but before sending, that customer gets nothing (see the tradeoffs below) |

In production, "best" is usually **idempotent work plus one scheduler**:
- Keep a single trigger to avoid wasted work: a Kubernetes `CronJob` with `concurrencyPolicy: Forbid`, a cloud scheduler (EventBridge, Cloud Scheduler), or a lock as above.
- **Rely on idempotency for correctness.** Even Kubernetes documents that a CronJob may occasionally create two Jobs, or none, for one scheduled time, and asks that jobs be idempotent.
- For large jobs, the scheduler only **enqueues** one message per customer (Kafka or a queue). Workers process them with the same idempotency key, which gives parallelism and retries for free.

## Production tradeoffs
- **Claim first or send first?**
  - *Claim, then send* (this demo) is at-most-once: a crash between the two loses that email.
  - *Send, then record* is at-least-once: a crash between the two sends it again.

  Real systems use a status column (`claimed` → `sent`), plus a sweeper that retries claims stuck in `claimed` for too long. Where the provider supports it, they also pass an idempotency key to the email service, so a retry doesn't send twice. True "exactly once" across two systems (database + email) doesn't exist; you pick one side and add deduplication.
- **Lock leases:** set "lock at least for" longer than any expected start-time difference between servers, and "lock at most for" longer than the longest job run. Monitor how long the job actually takes.
- **What to monitor:**
  - the job's runs per schedule (should be 1)
  - the count of units processed against the units expected
  - duplicate keys (`GROUP BY customer_id, month HAVING count(*) > 1`)
  - for "normal", an alert when the job did **not** run

## Takeaway
A scheduler inside a horizontally scaled app runs on **every** instance. Locks reduce duplicate *runs*; only idempotent work, with a unique key enforced by the database, prevents duplicate *effects*. Use a single trigger for efficiency and idempotency for correctness.

## Caveats
- The email is simulated with a sleep; a real email service adds its own retries and failures.
- The lease is 2 seconds and the "late" delay 3 seconds, to keep the demo short. In production the lease would be minutes, so the failure needs a bigger delay (a restart and catch-up, a re-trigger, a long GC pause), but the mechanism is the same.
- The "normal" option (one designated server) is explained, not demoed.
- The 3 servers are 3 processes on one machine, not 3 hosts. For the database they behave the same.

## Open questions
- Demo the fix for crashes: a `status` column (`claimed` → `sent`) with a claim time, and a retry that re-sends claims stuck in `claimed` (the crash itself is demoed: `lock crash`, `idempotent crash`).
- Move the job to a Kubernetes-style single scheduler that enqueues one Kafka message per customer, in the production lab.

## How to reproduce
```bash
cd cron-every-server
docker compose up -d
./three-servers.sh naive
./three-servers.sh check
./three-servers.sh lock
./three-servers.sh lock late
./three-servers.sh idempotent
./three-servers.sh idempotent late
./three-servers.sh lock crash
./three-servers.sh idempotent crash
```

---

# Experiment 2: a light database-backed scheduler

[LightScheduler.java](src/main/java/demo/LightScheduler.java): instead of a timer in each server, the **jobs live in a table** and every server asks the table what's due. Each of 3 servers runs:
- **1 poller thread:** every 0.5 s it claims available jobs with one atomic `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n) RETURNING id`, and puts them in a local `BlockingQueue`.
- **3 worker threads:** `queue.take()` (parked until there's work), run the job (100 ms), then mark it `DONE` *only if this server still owns it* (`WHERE picked_by = me`).

A job is **available** when `status = 'PENDING' AND time_at < now()`, or `status = 'PICKED' AND now() - time_at > expiry` (its picker looks dead).

[run-scheduler.sh](run-scheduler.sh) creates **200 jobs of 100 ms each**. 9 workers could finish them in 200 × 0.1 s / 9 ≈ **2.2 s**. Every execution is recorded in `job_runs`, so duplicates are visible.

## Results (2 runs each; the runs matched closely)

| Prefetch (jobs a server may hold) | Expiry | Time to finish | Workers busy | Executions (200 = correct) | Executions per server |
|---|---|---|---|---|---|
| 3 | 5 s | **11.2 s, 11.2 s** | **20%** | 200 | 66 / 66 / 68 |
| 100 | 5 s | 3.6 s, 3.6 s | 63% | 200 | **100 / 100 / 0** |
| 100 | 2 s | 6.1 s, 6.2 s | 55–59% | **315, 303** (103–115 duplicates) | e.g. 100 / 100 / 115 |

With prefetch 3, the average job waited 5.9 s after it was due before starting (worst 11.7 s).

## What the numbers show

8. **With a small prefetch, the poller is the bottleneck, not the workers or the database.** Each server can hand out at most 3 jobs per poll and polls every 0.5 s. So the whole system can start at most 3 servers × 3 jobs / 0.5 s = **18 jobs/s**, while 9 workers could do 90 jobs/s. 200 jobs ÷ 18/s ≈ 11 s, exactly as measured. The workers sat idle 80% of the time, waiting on `queue.take()`.

9. **A bigger prefetch removes that limit but lets the first pollers hoard the work.** With prefetch 100, the first two servers to poll claimed 100 jobs each. The third found nothing in all 30 of its polls, so its 3 workers did nothing at all. Throughput was then limited by 6 workers instead of 9 (200 × 0.1 / 6 ≈ 3.3 s; measured 3.6 s).

10. **Prefetch plus a short expiry causes duplicates.** The claim time (`time_at`) is set when the **poller** claims the job, but the job only *starts* when a worker takes it from the local queue, which can be seconds later. With 100 jobs queued for 3 workers, jobs at the back waited about 3 s. That's longer than the 2 s expiry, so other servers saw them as "picker looks dead" and claimed them again, while the original server still had them in memory and ran them anyway. Result: about 50% duplicate executions, and slower overall, because the duplicates are wasted work. The `WHERE picked_by = me` check on `DONE` detected it, but only after the work had already been done twice.

11. **Most polls find nothing.** Even in the fast runs, 27–30 of each server's 30 polls returned no jobs. Every poll is a database query, and every claim is an `UPDATE` (a new row version that vacuum must clean up). Database load grows with servers × poll frequency, **whether or not there's work**.

## What this means for the design
- **Throughput limit** ≈ servers × jobs per poll ÷ poll interval. Polling faster helps throughput but costs database queries, even when idle.
- **The expiry must cover the time a job waits in the local queue, plus its run time.** Otherwise live jobs look dead.
- **Prefetch trades throughput against fairness and duplicates.**

The usual fixes, explained here but not yet built:
- **Claim only for idle workers, and poll again straight away when a poll found jobs.** Sleep only after an empty poll.
- **Or let each worker claim its own job** (`LIMIT 1 ... SKIP LOCKED`), with no local queue, so claim time ≈ start time.
- **Refresh `time_at` when work starts, plus a heartbeat** for long jobs, so expiry measures "silent for too long", not "claimed long ago".
- **Wake pollers on new work** with Postgres `LISTEN/NOTIFY` instead of a fixed interval.
- **Keep the table small**, with a partial index `WHERE status <> 'DONE'` or by moving finished jobs out, since pollers scan for available rows.

Reproduce: `./run-scheduler.sh 3 5`, `./run-scheduler.sh 100 5`, `./run-scheduler.sh 100 2`.
