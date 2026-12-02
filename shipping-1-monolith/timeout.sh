#!/bin/bash
# Test 5: no crash, but the first reply takes longer than the app waits. Did it ship? The app can't tell.
#
#   ./timeout.sh <key>
#     key : none, attempt or order
#
# The first request takes 6 s, and the app gives up after 5 s. The retry takes 100 ms, so it's finished
# before the first request is. The warehouse still handles the first request, although nobody is listening.
[ $# -ge 1 ] || { grep '^#  ' "$0"; exit 1; }
source "$(dirname "$0")/common.sh"
KEY=$1

prepare_run "timeout-$KEY"
echo "=== $RUN"
set_warehouse_delay 6000
start_app app.log queue "$KEY" 4 none
send_order client.txt
wait_for_line "$RUN/requests.txt" order-0001 10 || fail "the warehouse didn't get a request within 10 s"
set_warehouse_delay 100          # the first request keeps its 6 s delay
wait_for_line "$RUN/app.log" "no reply within" 10 || mark_invalid "the app never gave up on the first request"

wait_until_settled
require_repeated_request "$KEY"
run_checker queue
