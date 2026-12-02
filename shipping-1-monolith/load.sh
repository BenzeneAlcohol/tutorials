#!/bin/bash
# Sends 10 orders a second on a fixed schedule, and measures checkout (and the queue, in queue mode).
#
#   ./load.sh <mode> <delayMs> <seconds> [normalAfterSeconds]
#     mode               : save-first, ship-first or queue
#     delayMs            : how long the warehouse takes (100 = normal, 3000 = slow)
#     seconds            : how long to keep sending orders
#     normalAfterSeconds : after this long, the warehouse goes back to 100 ms
#
# Checkout latency is reported for orders due in the first 60 seconds, so runs of different lengths can be compared.
[ $# -ge 3 ] || { grep '^#  ' "$0"; exit 1; }
source "$(dirname "$0")/common.sh"
MODE=$1
DELAY=$2
ORDER_SECONDS=$3
NORMAL_AFTER=${4:-}
LATENCY_SECONDS=60

# seconds since the first order | waiting | running | done | age of the oldest job never claimed (s)
QUEUE_QUERY="
  SELECT round(extract(epoch FROM now() - (SELECT min(created_at) FROM orders))::numeric, 1),
         count(*) FILTER (WHERE status = 'waiting'),
         count(*) FILTER (WHERE status = 'running'),
         count(*) FILTER (WHERE status = 'done'),
         round(coalesce(extract(epoch FROM max(now() - created_at) FILTER (WHERE attempt = 0)), 0)::numeric, 1)
  FROM jobs"

record_queue() {
  while true; do
    sql "$QUEUE_QUERY" >> "$RUN/queue.txt"
    sleep 1
  done
}

prepare_run "load-$MODE-${DELAY}ms${NORMAL_AFTER:+-then-normal}"
set_warehouse_delay "$DELAY"
start_app app.log "$MODE" order 4 none
echo "=== $RUN: $MODE, $DELAY ms warehouse, orders for $ORDER_SECONDS s${NORMAL_AFTER:+, 100 ms warehouse after $NORMAL_AFTER s}"

if [ "$MODE" = queue ]; then
  record_queue &
  RECORDER_PID=$!
fi

java -cp "$CLASSPATH" demo.OrderClient 10 "$ORDER_SECONDS" $LATENCY_SECONDS "$RUN/orders.txt" > "$RUN/client.txt" 2>&1 &
CLIENT_PID=$!
wait_for_line "$RUN/client.txt" STARTED 10 || fail "the client didn't start, see $RUN/client.txt"
if [ -n "$NORMAL_AFTER" ]; then
  sleep "$NORMAL_AFTER"
  set_warehouse_delay 100
fi
wait $CLIENT_PID
CLIENT_PID=""
cat "$RUN/client.txt"
ORDERS=$((10 * ORDER_SECONDS))
grep -q "Orders confirmed: $ORDERS of $ORDERS" "$RUN/client.txt" || mark_invalid "not every order was confirmed"
wait_until_settled
run_checker "$MODE"
