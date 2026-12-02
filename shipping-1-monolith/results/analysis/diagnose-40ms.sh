#!/bin/bash
# diagnose.sh <default|nodelay>: 20 s of direct orders with a 3 s warehouse. Only the warehouse's TCP_NODELAY setting changes.
source "$(dirname "$0")/../../common.sh"
OPTIONS=""
[ "$1" = nodelay ] && OPTIONS="-Dsun.net.httpserver.nodelay=true"
start_postgres
new_run_folder "diagnosis-40ms/$1"
empty_tables
java $OPTIONS -cp "$CLASSPATH" demo.FakeWarehouse "$RUN" > "$RUN/warehouse.log" 2>&1 &
WAREHOUSE_PID=$!
wait_for_line "$RUN/warehouse.log" READY 10 || fail "no warehouse"
echo "warehouse options: ${OPTIONS:-none}" > "$RUN/settings.txt"
set_warehouse_delay 3000
start_app app.log save-first order 4 none
java -cp "$CLASSPATH" demo.OrderClient 10 20 20 "$RUN/orders.txt" > "$RUN/client.txt" 2>&1
wait_until_settled
run_checker save-first > /dev/null
echo "$1 $(basename $RUN): $(tail -1 $RUN/checker.txt)"
