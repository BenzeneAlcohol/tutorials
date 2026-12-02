#!/bin/bash
# Functions shared by the test scripts. Each script loads this file; don't run it directly.
set -u
cd "$(dirname "${BASH_SOURCE[0]}")"
CLASSPATH="target/classes:target/lib/*"
WAREHOUSE_URL="http://localhost:8119"

# Only processes this script started are ever stopped. An ID is cleared once its process has
# gone, because Linux may give the same ID to a different process later.
APP_PID=""
WAREHOUSE_PID=""
RECORDER_PID=""
CLIENT_PID=""

fail() { echo "ERROR: $1" >&2; exit 1; }

stop_everything() {
  for pid in $RECORDER_PID $CLIENT_PID $APP_PID $WAREHOUSE_PID; do
    kill "$pid" 2>/dev/null
  done
  wait 2>/dev/null
}
trap stop_everything EXIT

build() {
  mvn -q compile dependency:copy-dependencies -DoutputDirectory=target/lib || fail "the build failed"
}

# Checked before the tables are emptied, so this can't wipe the data of a test that's still running.
check_ports_free() {
  for port in 8111 8119; do
    # Bash's own connection test, so it doesn't depend on another tool being installed
    if (exec 3<> "/dev/tcp/localhost/$port") 2>/dev/null; then
      fail "port $port is already in use. Is another test running?"
    fi
  done
}

start_postgres() { docker compose up -d --wait 2>/dev/null || fail "Postgres didn't start"; }

sql() { docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -q -U demo -d demo -tAc "$1"; }

empty_tables() { sql "TRUNCATE shipments, jobs, orders RESTART IDENTITY" || fail "couldn't empty the tables"; }

# Each run gets a new folder, so earlier results are never overwritten.
new_run_folder() {
  local number=1
  while [ -e "results/$1/run-$number" ]; do number=$((number + 1)); done
  RUN="results/$1/run-$number"
  mkdir -p "$RUN"
}

# prepare_run <results folder>: empty tables and a new warehouse with empty files
prepare_run() {
  build
  check_ports_free
  start_postgres
  new_run_folder "$1"
  empty_tables
  start_warehouse
}

# wait_for_line <file> <text> <seconds>
wait_for_line() {
  for _ in $(seq $(($3 * 10))); do
    grep -q "$2" "$1" 2>/dev/null && return 0
    sleep 0.1
  done
  return 1
}

# Without nodelay, Java's HttpServer added about 40 ms to each call in the 3-second tests (see OBSERVATIONS.md).
start_warehouse() {
  java -Dsun.net.httpserver.nodelay=true -cp "$CLASSPATH" demo.FakeWarehouse "$RUN" > "$RUN/warehouse.log" 2>&1 &
  WAREHOUSE_PID=$!
  wait_for_line "$RUN/warehouse.log" READY 10 || fail "the warehouse didn't start, see $RUN/warehouse.log"
}

set_warehouse_delay() {
  curl -sf -X PUT "$WAREHOUSE_URL/test/delay?millis=$1" > /dev/null || fail "couldn't change the warehouse delay"
}

# start_app <log file> <mode> <key> <workers> <pausePoint>
start_app() {
  local log="$RUN/$1"
  shift
  java -cp "$CLASSPATH" demo.App "$@" > "$log" 2>&1 &
  APP_PID=$!
  wait_for_line "$log" READY 15 || fail "the app didn't start, see $log"
}

# kill -9 gives the app no chance to clean up, just like a real crash.
crash_app() {
  kill -9 "$APP_PID"
  wait "$APP_PID" 2>/dev/null
  APP_PID=""
}

# send_order <output file>: sends one order, order-0001
send_order() {
  java -cp "$CLASSPATH" demo.OrderClient 1 1 1 "$RUN/orders.txt" > "$RUN/$1" 2>&1
}

unfinished_jobs() { sql "SELECT count(*) FROM jobs WHERE status <> 'done'"; }
active_requests() { curl -s "$WAREHOUSE_URL/test/active"; }

# wait_for_zero <command>: waits up to 60 seconds for the command to print 0
wait_for_zero() {
  local deadline=$((SECONDS + 60))
  while [ $SECONDS -lt $deadline ]; do
    [ "$($1)" = "0" ] && return 0
    sleep 0.5
  done
  return 1
}

# A request that's still running could create a shipment after we check, so wait for the queue to
# clear first, and then for the warehouse. If either takes too long, the result is INCOMPLETE.
wait_until_settled() {
  SETTLED=unsettled
  wait_for_zero unfinished_jobs && wait_for_zero active_requests && SETTLED=settled
}

# mark_invalid <reason>: the test didn't really happen, so stop before the checker can report a pass.
mark_invalid() {
  echo "INVALID RUN: $1" | tee "$RUN/checker.txt"
  echo "RESULT: INVALID" | tee -a "$RUN/checker.txt"
  exit 1
}

# require_repeated_request <key setting>: one shipment only proves the key worked if the warehouse
# really got the request twice and, with the order key, both requests had the same key.
require_repeated_request() {
  local requests keys
  requests=$(wc -l < "$RUN/requests.txt")
  keys=$(cut -f4 "$RUN/requests.txt" | sort -u | wc -l)
  [ "$requests" -eq 2 ] || mark_invalid "expected 2 warehouse requests, got $requests"
  if [ "$1" = order ] && [ "$keys" -ne 1 ]; then
    mark_invalid "the two requests used different keys"
  fi
  echo "Valid run: the warehouse received the request twice"
}

# run_checker <mode>, after wait_until_settled
run_checker() {
  java -cp "$CLASSPATH" demo.Checker "$1" "$RUN" "$SETTLED" > "$RUN/checker.txt" 2>&1
  cat "$RUN/checker.txt"
}

# expect <what> <expected> <actual>: used by the scripts that test the tools
FAILURES=0
expect() {
  if [ "$2" = "$3" ]; then
    echo "ok    $1: $3"
  else
    echo "WRONG $1: expected $2, got $3"
    FAILURES=$((FAILURES + 1))
  fi
}

print_failures() {
  echo "Output saved in $RUN"
  [ "$FAILURES" -eq 0 ] && echo "RESULT: PASS" || echo "RESULT: FAIL ($FAILURES wrong)"
  [ "$FAILURES" -eq 0 ]
}
