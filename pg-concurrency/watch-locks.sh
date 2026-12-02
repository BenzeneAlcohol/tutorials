#!/bin/bash
# Live view of every buyer's database session. Run it in a second terminal during HotWrites.
#   wait_event_type = Lock          -> this session is queued, waiting for another one's row lock
#   wait_event      = transactionid -> it is waiting for the transaction that holds the lock to finish
cd "$(dirname "$0")"
watch -n 0.5 "docker compose exec -T postgres psql -U demo -d demo -c \"
  SELECT pid, state, wait_event_type, wait_event, left(query, 60) AS query
  FROM pg_stat_activity
  WHERE backend_type = 'client backend' AND pid <> pg_backend_pid()
  ORDER BY wait_event_type NULLS FIRST, pid\""
