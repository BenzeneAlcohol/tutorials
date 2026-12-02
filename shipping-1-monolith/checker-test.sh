#!/bin/bash
# Checks the checker. It gets made-up records with known problems, and must report exactly those.
# If it missed a duplicate here, we couldn't trust it when it says there are none.
source "$(dirname "$0")/common.sh"

# count <problem name>: the number the checker reported, or 0 if it didn't report that problem
count() {
  local number
  number=$(grep "^$1: " "$RUN/checker.txt" | sed "s/^$1: \([0-9]*\).*/\1/")
  echo "${number:-0}"
}
cause_of() { sed -n "/^Requests for $1:/,/Likely cause/p" "$RUN/checker.txt" | grep -o "Likely cause: .*"; }

NOW="2026-11-30T12:00:00Z"
reply() { printf '%s\t0\t%s\t5\n' "$1" "$2" >> "$RUN/orders.txt"; }                              # order, reply
request() { printf '%s\t%s\t%s\t%s\n' "$1" "$NOW" "$2" "$3" >> "$RUN/requests.txt"; }            # number, order, key
shipment() { printf '%s\t%s\t%s\t%s\t%s\n' "$1" "$2" "$3" "$4" "$NOW" >> "$RUN/shipments.txt"; } # ID, order, key, request

start_case() {
  new_run_folder "checker-test/$1"
  empty_tables
  touch "$RUN/orders.txt" "$RUN/requests.txt" "$RUN/shipments.txt"
}

check_records() {
  java -cp "$CLASSPATH" demo.Checker queue "$RUN" "$1" > "$RUN/checker.txt" 2>&1
}

correct_order() {
  sql "INSERT INTO orders VALUES ('order-ok', '1 Main St');
       INSERT INTO jobs (order_id, status, attempt) VALUES ('order-ok', 'done', 1);
       INSERT INTO shipments VALUES ('SHP-01', 'order-ok')"
  reply order-ok 201
  request 1 order-ok ship-order-ok
  shipment SHP-01 order-ok ship-order-ok 1
}

problem_orders() {
  # Three duplicates, each with a different cause. Every ID is saved, so only DUPLICATE should be reported for them.
  sql "INSERT INTO orders VALUES ('dup-no-key', 'x'), ('dup-changed-key', 'x'), ('dup-same-key', 'x');
       INSERT INTO jobs (order_id, status, attempt) VALUES
         ('dup-no-key', 'done', 2), ('dup-changed-key', 'done', 2), ('dup-same-key', 'done', 2);
       INSERT INTO shipments VALUES ('SHP-02', 'dup-no-key'), ('SHP-03', 'dup-no-key'),
         ('SHP-04', 'dup-changed-key'), ('SHP-05', 'dup-changed-key'),
         ('SHP-06', 'dup-same-key'), ('SHP-07', 'dup-same-key')"
  request 2 dup-no-key none;           shipment SHP-02 dup-no-key none 2
  request 3 dup-no-key none;           shipment SHP-03 dup-no-key none 3
  request 4 dup-changed-key attempt-1; shipment SHP-04 dup-changed-key attempt-1 4
  request 5 dup-changed-key attempt-2; shipment SHP-05 dup-changed-key attempt-2 5
  request 6 dup-same-key same;         shipment SHP-06 dup-same-key same 6
  request 7 dup-same-key same;         shipment SHP-07 dup-same-key same 7

  # MISSING and NOT DONE: we have the order, but its job is still waiting
  sql "INSERT INTO orders VALUES ('missing', 'x'); INSERT INTO jobs (order_id) VALUES ('missing')"

  # NOT SAVED and DONE WITHOUT SHIPMENT: it shipped, but we never saved the ID
  sql "INSERT INTO orders VALUES ('not-saved', 'x');
       INSERT INTO jobs (order_id, status, attempt) VALUES ('not-saved', 'done', 1)"
  request 8 not-saved k8; shipment SHP-08 not-saved k8 8

  # NOT FOUND: as well as the real ID, we saved one the warehouse has never heard of
  sql "INSERT INTO orders VALUES ('not-found', 'x');
       INSERT INTO jobs (order_id, status, attempt) VALUES ('not-found', 'done', 1);
       INSERT INTO shipments VALUES ('SHP-09', 'not-found'), ('SHP-99', 'not-found')"
  request 9 not-found k9; shipment SHP-09 not-found k9 9

  # UNEXPECTED, and NOT SAVED because we don't have the order to save it against
  request 10 unexpected k10; shipment SHP-10 unexpected k10 10

  # LOST: checkout confirmed it, but it isn't in Postgres
  reply lost 201

  # NO JOB: the order shipped, but has no job
  sql "INSERT INTO orders VALUES ('no-job', 'x'); INSERT INTO shipments VALUES ('SHP-11', 'no-job')"
  request 11 no-job k11; shipment SHP-11 no-job k11 11

  # Not a problem: checkout never confirmed this order, and it wasn't saved
  reply never-confirmed 500
}

test_problems() {
  echo "One correct order, and every kind of problem"
  start_case problems
  correct_order
  problem_orders
  check_records settled
  expect "LOST" 1 "$(count LOST)"
  expect "DUPLICATE" 3 "$(count DUPLICATE)"
  expect "MISSING" 1 "$(count MISSING)"
  expect "UNEXPECTED" 1 "$(count UNEXPECTED)"
  expect "NOT SAVED" 2 "$(count 'NOT SAVED')"
  expect "NOT FOUND" 1 "$(count 'NOT FOUND')"
  expect "NO JOB" 1 "$(count 'NO JOB')"
  expect "NOT DONE" 1 "$(count 'NOT DONE')"
  expect "DONE WITHOUT SHIPMENT" 1 "$(count 'DONE WITHOUT SHIPMENT')"
  expect "cause without a key" "Likely cause: the app didn't send a key" "$(cause_of dup-no-key)"
  expect "cause with a changed key" "Likely cause: the key changed between attempts" "$(cause_of dup-changed-key)"
  expect "cause with the same key" "Likely cause: the warehouse forgot the key, or its duplicate protection failed" "$(cause_of dup-same-key)"
  expect "times the correct order is reported" 0 "$(grep -c order-ok "$RUN/checker.txt")"
  expect "times the unconfirmed order is reported" 0 "$(grep -c never-confirmed "$RUN/checker.txt")"
  expect "result" "RESULT: FAIL" "$(tail -1 "$RUN/checker.txt")"
}

test_wrong_order() {
  echo "We saved the right shipment ID, but for the wrong order"
  start_case wrong-order
  correct_order
  sql "INSERT INTO orders VALUES ('order-b', 'x');
       INSERT INTO jobs (order_id, status, attempt) VALUES ('order-b', 'done', 1);
       INSERT INTO shipments VALUES ('SHP-20', 'order-ok')"
  request 2 order-b kb; shipment SHP-20 order-b kb 2
  check_records settled
  expect "NOT SAVED" 1 "$(count 'NOT SAVED')"
  expect "NOT FOUND" 1 "$(count 'NOT FOUND')"
  expect "DUPLICATE" 0 "$(count DUPLICATE)"
}

test_correct() {
  echo "Only the correct order"
  start_case correct
  correct_order
  check_records settled
  expect "result" "RESULT: PASS" "$(tail -1 "$RUN/checker.txt")"

  echo "The same records, while work is still running"
  check_records unsettled
  expect "result" "RESULT: INCOMPLETE (work was still running, so this can't be a pass)" "$(tail -1 "$RUN/checker.txt")"
}

test_nothing() {
  echo "No records at all, as if the test never ran"
  start_case nothing
  check_records settled
  expect "result" "RESULT: INVALID (there was nothing to check)" "$(tail -1 "$RUN/checker.txt")"
}

build
check_ports_free
start_postgres
new_run_folder checker-test/output
OUTPUT_FOLDER=$RUN
{ test_problems; test_wrong_order; test_correct; test_nothing; } > "$OUTPUT_FOLDER/output.txt"
RUN=$OUTPUT_FOLDER
cat "$RUN/output.txt"
print_failures
