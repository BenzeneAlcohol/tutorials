#!/bin/bash
# Checks the fake warehouse on its own, with curl, before we trust it to judge the app.
source "$(dirname "$0")/common.sh"

# ship <order ID> <address> <output file> [key]     prints the HTTP status
ship() {
  if [ -n "${4:-}" ]; then
    curl -s -o "$3" -w "%{http_code}" -X POST -H "Idempotency-Key: $4" --data "$2" "$WAREHOUSE_URL/shipments?orderId=$1"
  else
    curl -s -o "$3" -w "%{http_code}" -X POST --data "$2" "$WAREHOUSE_URL/shipments?orderId=$1"
  fi
}

shipments_for() { cut -f2 "$RUN/shipments.txt" | grep -cx "$1"; }
requests_for() { cut -f3 "$RUN/requests.txt" | grep -cx "$1"; }

run_checks() {
  echo "Two requests at once, with the same key"
  ship same-key "1 Main St" "$RUN/a.txt" key-1 > "$RUN/a.status" & FIRST=$!
  ship same-key "1 Main St" "$RUN/b.txt" key-1 > "$RUN/b.status" & SECOND=$!
  wait $FIRST $SECOND
  expect "requests recorded" 2 "$(requests_for same-key)"
  expect "shipments created" 1 "$(shipments_for same-key)"
  expect "both replies have the same shipment ID" "$(cat "$RUN/a.txt")" "$(cat "$RUN/b.txt")"
  expect "statuses" "200 201" "$(printf '%s\n%s\n' "$(cat "$RUN/a.status")" "$(cat "$RUN/b.status")" | sort | xargs)"

  echo "Two requests at once, without a key"
  ship no-key "1 Main St" "$RUN/c.txt" > /dev/null & FIRST=$!
  ship no-key "1 Main St" "$RUN/d.txt" > /dev/null & SECOND=$!
  wait $FIRST $SECOND
  expect "requests recorded" 2 "$(requests_for no-key)"
  expect "shipments created" 2 "$(shipments_for no-key)"

  echo "The same key with a different address"
  BEFORE=$(wc -l < "$RUN/shipments.txt")
  expect "status" 422 "$(ship same-key "2 Other St" "$RUN/e.txt" key-1)"
  expect "shipments in total haven't changed" "$BEFORE" "$(wc -l < "$RUN/shipments.txt")"

  echo "Counting requests that are still running, with a 1 s delay"
  set_warehouse_delay 1000
  ship active "1 Main St" "$RUN/f.txt" > /dev/null & FIRST=$!
  sleep 0.5
  expect "active during the request" 1 "$(curl -s "$WAREHOUSE_URL/test/active")"
  wait $FIRST
  expect "active afterwards" 0 "$(curl -s "$WAREHOUSE_URL/test/active")"
}

build
check_ports_free
new_run_folder warehouse-test
start_warehouse
run_checks > "$RUN/output.txt"
cat "$RUN/output.txt"
print_failures
