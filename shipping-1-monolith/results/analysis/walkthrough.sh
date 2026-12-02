#!/bin/bash
# walkthrough.sh: sends one order through the real system, and prints what each part holds after each step.
# WALKTHROUGH.md uses its output.
source "$(dirname "$0")/../../common.sh"

# call <method> <URL> [curl options]: prints the request, then the status and body of the reply
call() {
  local method=$1 url=$2
  shift 2
  local status
  status=$(curl -s -o "$RUN/body.txt" -w '%{http_code}' -X "$method" "$@" "$url")
  echo "$method $url"
  echo "  -> $status $(cat "$RUN/body.txt")"
}

show_data() {
  docker compose exec -T postgres psql -q -U demo -d demo -P footer=off \
    -c "SELECT id, address FROM orders" \
    -c "SELECT id, order_id, status, attempt FROM jobs" \
    -c "SELECT shipment_id, order_id FROM shipments"
  echo "warehouse requests.txt:";  sed 's/^/  /' "$RUN/requests.txt"
  echo "warehouse shipments.txt:"; sed 's/^/  /' "$RUN/shipments.txt"
}

run_steps() {
  local app=http://localhost:8111/orders warehouse=$WAREHOUSE_URL

  start_app app-1.log queue order 0 none
  echo "=== 1. The processes (the app has no workers yet, so nothing can ship)"
  ps -o pid=,args= -p "$APP_PID,$WAREHOUSE_PID" | sed "s/-cp [^ ]* /-cp ... /"

  echo; echo "=== 2. Checkout: calls to the app on port 8111"
  call PUT $app/order-0001 --data "1 Main Street"
  call PUT $app/order-0001 --data "1 Main Street"
  call PUT $app/order-0001 --data "99 Other Street"
  call PUT $app/a%20b --data "1 Main Street"
  call GET $app/order-0001
  echo; echo "=== 3. After checkout"
  show_data

  # Restart with workers, and a slow warehouse so we can look while the call is still running
  kill "$APP_PID"; wait "$APP_PID" 2>/dev/null; APP_PID=""
  set_warehouse_delay 3000
  start_app app-2.log queue order 4 none
  wait_for_line "$RUN/requests.txt" order-0001 10 || fail "the warehouse didn't get a request"
  sleep 0.5
  echo; echo "=== 4. While the warehouse is handling the request"
  show_data
  call GET $warehouse/test/active

  wait_until_settled
  echo; echo "=== 5. After the job is finished"
  show_data

  echo; echo "=== 6. Calling the warehouse directly on port 8119, without the app"
  call PUT "$warehouse/test/delay?millis=100"
  call POST "$warehouse/shipments?orderId=order-0001" -H "Idempotency-Key: ship-order-0001" --data "1 Main Street"
  call POST "$warehouse/shipments?orderId=order-0001" -H "Idempotency-Key: ship-order-0001" --data "99 Other Street"
  call POST "$warehouse/shipments?orderId=order-0002" --data "2 Main Street"
  call POST "$warehouse/shipments?orderId=order-0002" --data "2 Main Street"
  call GET $warehouse/test/active
}

prepare_run walkthrough
run_steps > "$RUN/output.txt" 2>&1
cat "$RUN/output.txt"
