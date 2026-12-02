#!/bin/bash
# bad-order-id.sh <name>: sends an order whose ID isn't valid in a URL ("a b"), then a normal order, and restarts the app if it stops.
source "$(dirname "$0")/../../common.sh"
build
check_ports_free
start_postgres
new_run_folder "bad-order-id/$1"
empty_tables
start_warehouse
{
  start_app app-1.log queue order 4 none
  echo "PUT /orders/a%20b        -> $(curl -s -o /dev/null -w '%{http_code}' -X PUT --data '1 Main St' http://localhost:8111/orders/a%20b)"
  echo "GET /orders/from-a-get   -> $(curl -s -o /dev/null -w '%{http_code}' http://localhost:8111/orders/from-a-get)"
  echo "PUT /orders/order-0001   -> $(curl -s -o /dev/null -w '%{http_code}' -X PUT --data '1 Main St' http://localhost:8111/orders/order-0001)"
  sleep 2
  for restart in 1 2; do
    if kill -0 "$APP_PID" 2>/dev/null; then echo "the app is still running"; break; fi
    wait "$APP_PID" 2>/dev/null; APP_PID=""
    echo "the app had STOPPED. Restart $restart:"
    java -cp "$CLASSPATH" demo.App queue order 4 none > "$RUN/app-restart-$restart.log" 2>&1 &
    APP_PID=$!
    sleep 3
  done
  kill -0 "$APP_PID" 2>/dev/null && echo "at the end, the app is running" || echo "at the end, the app has STOPPED again"
  echo "orders and jobs (order | status | attempt):"
  sql "SELECT o.id, j.status, j.attempt FROM orders o LEFT JOIN jobs j ON j.order_id = o.id ORDER BY j.id"
  echo "why it stopped:"; grep -h "IllegalArgument\|Illegal char" "$RUN"/app-*.log | sort | uniq -c
} > "$RUN/output.txt" 2>&1      # not "| tee": that would run the block in a subshell, which loses the app's process ID
cat "$RUN/output.txt"
