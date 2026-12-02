#!/bin/bash
# Kills the app at one exact point, restarts it, and checks what happened to the order.
#
#   ./crash.sh <mode> <key> <point> [resend]
#     mode   : save-first, ship-first or queue
#     key    : none, attempt or order
#     point  : between-steps (direct modes), or in queue mode: before-commit (A), before-reply (B),
#              before-call (C), during-call, after-shipment (D), mid-save, after-done (E)
#     resend : after the restart, send the same order again, as if the client never got a reply
#
# The app pauses itself at the point, which makes the timing repeatable. The crash is a real kill -9.
# during-call doesn't need a pause: the script waits until the warehouse has recorded the request.
[ $# -ge 3 ] || { grep '^#  ' "$0"; exit 1; }
source "$(dirname "$0")/common.sh"
MODE=$1
KEY=$2
POINT=$3
RESEND=${4:-}

wait_for_crash_point() {
  if [ "$POINT" = during-call ]; then
    wait_for_line "$RUN/requests.txt" order-0001 10 || fail "the warehouse didn't get a request within 10 s"
  else
    wait_for_line "$RUN/app-1.log" "PAUSED at $POINT" 10 || fail "the app didn't pause at $POINT within 10 s"
  fi
}

prepare_run "crash-$MODE-$KEY-$POINT${RESEND:+-resend}"
echo "=== $RUN${RESEND:+ (the order is sent again after the restart)}"
if [ "$POINT" = during-call ]; then
  set_warehouse_delay 3000       # long enough for the retry to arrive while the first request is still running
fi

# At A and B, checkout is paused. A worker could take the order at the same moment, so the number
# of warehouse requests would vary between runs. Start without workers to keep it the same.
WORKERS=4
if [ "$POINT" = before-commit ] || [ "$POINT" = before-reply ]; then
  WORKERS=0
fi

start_app app-1.log "$MODE" "$KEY" $WORKERS "$POINT"
send_order client-1.txt &
CLIENT=$!
wait_for_crash_point
echo "kill -9 at $(date +%T.%3N), app process $APP_PID" | tee "$RUN/crash.txt"
crash_app
wait $CLIENT

start_app app-2.log "$MODE" "$KEY" 4 none
if [ "$RESEND" = resend ]; then
  send_order client-2.txt
  grep -q "Orders confirmed: 1 of 1" "$RUN/client-2.txt" || mark_invalid "the order sent after the restart wasn't confirmed"
fi

wait_until_settled
case "$POINT" in
  during-call | after-shipment | mid-save) require_repeated_request "$KEY" ;;
esac
run_checker "$MODE"
