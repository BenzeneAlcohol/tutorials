# Cron job on every server

An app has a scheduled job: *"09:00 on the 1st of the month, email every customer their invoice"*. With one server that's fine. Run 3 instances of the app, and every instance's scheduler fires, so every customer gets 3 invoices.

```
             09:00 on the 1st
   ┌──────────────┬──────────────┬──────────────┐
   ▼              ▼              ▼              │
server-1       server-2       server-3          │  same code, same @Scheduled job
   │              │              │              │
   └──────────────┼──────────────┘              │
                  ▼                             │
     ┌──────────────────────┐   ┌──────────┐    │
     │ Postgres (port 5435) │   │  email   │ ◄──┘ (simulated: 200 ms per email)
     │ customers            │   └──────────┘
     │ invoices_sent        │
     │ job_locks            │
     └──────────────────────┘
```

| File | What it is |
|---|---|
| [InvoiceServer.java](src/main/java/demo/InvoiceServer.java) | One app server with the scheduled job; the mode decides how it avoids duplicates |
| [ResetData.java](src/main/java/demo/ResetData.java) | 5 customers, an empty `invoices_sent` table, a free job lock |
| [three-servers.sh](three-servers.sh) | Starts 3 servers whose schedulers fire at the same moment, then shows invoices per customer |

## Run it
```bash
cd cron-every-server
docker compose up -d                 # Postgres on port 5435

./three-servers.sh naive             # the problem: every server runs the job
./three-servers.sh check             # "check before sending": still duplicates
./three-servers.sh lock              # job lock (lease): only one server runs it
./three-servers.sh lock late         # ...but a server that fires 3 s late runs it again
./three-servers.sh idempotent        # each invoice can only be claimed once
./three-servers.sh idempotent late   # still exactly one invoice each
./three-servers.sh lock crash        # the lock holder crashes midway: 4 customers get nothing
./three-servers.sh idempotent crash  # others finish the job, but one claimed invoice is never sent
```

Results and explanations: [OBSERVATIONS.md](OBSERVATIONS.md).

## Experiment 2: a light database-backed scheduler
Jobs live in a `jobs` table; 3 servers each run 1 poller thread and 3 worker threads ([LightScheduler.java](src/main/java/demo/LightScheduler.java)).
```bash
./run-scheduler.sh <prefetch> <expirySeconds>
./run-scheduler.sh 3 5      # correct but slow: the poller is the bottleneck
./run-scheduler.sh 100 5    # faster, but two servers hoard all the work
./run-scheduler.sh 100 2    # jobs waiting in a local queue "expire" and run twice
```
