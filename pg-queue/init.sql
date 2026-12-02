-- The queue: one row per job. Workers take the oldest job that is still pending.
CREATE TABLE jobs (
  id           SERIAL PRIMARY KEY,
  payload      TEXT NOT NULL,                     -- what the job is about: a customer, or an order id
  status       TEXT NOT NULL DEFAULT 'pending',   -- pending -> running -> done, or dead
  worker       TEXT,                              -- who took it
  attempts     INT  NOT NULL DEFAULT 0,           -- PoisonDemo: how many times it was tried
  locked_until TIMESTAMPTZ                        -- PoisonDemo dlq mode: the worker's lease on the job
);

-- What the jobs actually did: one row per email sent. A job done twice shows up here twice.
CREATE TABLE emails_sent (
  job_id  INT,
  worker  TEXT,
  sent_at TIMESTAMPTZ DEFAULT clock_timestamp()
);
