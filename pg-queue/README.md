# Postgres as a job queue, and a poison message

Background jobs ("email this customer their invoice", "send the order confirmation") are often kept in a plain Postgres table: no extra infrastructure, and a job can be added in the same transaction as the order that needs it. Workers take the oldest pending job, do it, and mark it done. Two things decide whether that works: **how a worker takes a job** (so two workers never do the same one) and **what happens to a job that always fails**.

```
   ┌──────────────────────────────────────────────┐
   │ Postgres (port 5438)                         │
   │   jobs         the queue: one row per job    │
   │   emails_sent  what the jobs really did      │
   └──────────────────────────────────────────────┘
          ▲            ▲                  ▲
          │   take the oldest pending job, do it, mark it done
          │            │                  │
      worker-1     worker-2    ...    worker-N     threads in one JVM, each with its own connection
```

| File | What it is |
|---|---|
| [QueueDemo.java](src/main/java/demo/QueueDemo.java) | 10 workers, 200 jobs, 20 ms each. The mode decides how a worker takes a job |
| [PoisonDemo.java](src/main/java/demo/PoisonDemo.java) | 3 workers, 100 jobs, 50 ms each. Job 3's payload is `ORD-3` instead of `3`, and parsing it crashes the worker |
| [init.sql](init.sql) | The `jobs` and `emails_sent` tables. Each demo empties and refills them at the start of a run |

## Run it

```bash
cd pg-queue
docker compose up -d        # Postgres on port 5438
mvn -q compile
```

### Experiment 1: how a worker takes a job

```bash
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=nolock       # SELECT, then mark running: duplicates
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=forupdate    # FOR UPDATE: correct, 10 workers as fast as 1
mvn -q exec:java -Dexec.mainClass=demo.QueueDemo -Dexec.args=skiplocked   # FOR UPDATE SKIP LOCKED: correct and parallel
```

### Experiment 2: a poison message

```bash
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=healthy        # no bad job: how fast the queue drains
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=retry-forever  # the bad job crashes every worker, forever
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=limit-in-tx    # a retry limit that the crash rolls back
mvn -q exec:java -Dexec.mainClass=demo.PoisonDemo -Dexec.args=dlq            # count at claim time, dead letter after 3
```

`retry-forever` and `limit-in-tx` never finish on their own, so the demo stops them after 15 s.

Look at the queue while a demo runs, or afterwards:

```sql
-- docker compose exec postgres psql -U demo -d demo
SELECT status, count(*) FROM jobs GROUP BY status;
SELECT id, payload, status, attempts FROM jobs WHERE status <> 'done' ORDER BY id LIMIT 5;
SELECT job_id, count(*) FROM emails_sent GROUP BY job_id HAVING count(*) > 1;              -- jobs that ran twice
SELECT count(*) FROM pg_stat_activity WHERE datname = 'demo' AND wait_event_type = 'Lock';  -- workers waiting on a lock
```

Results and explanations: [OBSERVATIONS.md](OBSERVATIONS.md). Clean up with `docker compose down -v`.
