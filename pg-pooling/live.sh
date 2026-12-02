#!/bin/bash
# Live views for the video. Run in a second terminal next to the demos.
#
#   ./live.sh processes   -> every Postgres connection process (one line per connection)
#   ./live.sh states      -> connections grouped by what they are doing right now
#
# Every 0.5 s a timestamped snapshot is printed on screen AND appended to a log file
# in logs/. Stop with Ctrl+C, then read the log, for example:
#   less logs/processes-160401.log

VIEW=${1:-processes}
mkdir -p logs
LOG="logs/$VIEW-$(date +%H%M%S).log"

# Look up the Postgres container once ("docker exec" is faster than "docker compose exec").
DB=$(docker compose ps -q postgres)

echo "Saving snapshots to $LOG  (Ctrl+C to stop)"

while true; do
  if [ "$VIEW" = "processes" ]; then
    LINES=$(docker exec "$DB" ps aux | grep "postgres: demo")
    COUNT=$(echo -n "$LINES" | grep -c "postgres: demo")
    echo "===== $(date +%H:%M:%S.%3N)   $COUNT connection processes ====="
    echo "$LINES"
  else
    echo "===== $(date +%H:%M:%S.%3N) ====="
    docker exec "$DB" psql -U demo -d demo -tA -F ': ' -c \
      "SELECT coalesce(state, '?'), count(*) FROM pg_stat_activity
       WHERE backend_type = 'client backend' AND pid <> pg_backend_pid()
       GROUP BY 1 ORDER BY 2 DESC"
  fi
  echo
  sleep 0.5
done | tee -a "$LOG"
