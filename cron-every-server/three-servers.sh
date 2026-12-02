#!/bin/bash
# Runs 3 copies of the app at the same moment, like 3 instances behind a load balancer.
# Every copy has the same scheduled job, so all 3 schedulers fire at "09:00".
#
#   ./three-servers.sh <mode>        modes: naive | check | lock | idempotent
#   ./three-servers.sh <mode> late   server-3's scheduler fires 3 seconds late
#                                    (a slow start, a busy JVM, or a clock that is off)
#   ./three-servers.sh <mode> crash  server-1 fires first and crashes midway through the job
cd "$(dirname "$0")"
MODE=$1
LATE=0
OTHERS_DELAY=0
CRASH=""
if [ "$2" = "late" ]; then LATE=3000; fi
if [ "$2" = "crash" ]; then CRASH="crash"; OTHERS_DELAY=300; fi   # server-1 goes first, so it gets the lock

mvn -q compile
CLASSPATH="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
java -cp "$CLASSPATH" demo.ResetData "$MODE"

START_AT=$(( $(date +%s%3N) + 2000 ))      # 2 s from now, so all 3 JVMs are ready
LOG=target/run.log
rm -f $LOG
java -cp "$CLASSPATH" demo.InvoiceServer server-1 "$MODE" $START_AT $CRASH | tee -a $LOG &
java -cp "$CLASSPATH" demo.InvoiceServer server-2 "$MODE" $(( START_AT + OTHERS_DELAY )) | tee -a $LOG &
java -cp "$CLASSPATH" demo.InvoiceServer server-3 "$MODE" $(( START_AT + OTHERS_DELAY + LATE )) | tee -a $LOG &
wait

echo
echo "Emails actually sent: $(grep -c 'EMAIL SENT' $LOG)"
echo "Rows in invoices_sent per customer (should be 1 each, 5 in total):"
docker compose exec -T postgres psql -U demo -d demo -c "
  SELECT c.email, count(i.customer_id) AS invoices_sent, string_agg(i.sent_by, ', ') AS sent_by
  FROM customers c LEFT JOIN invoices_sent i ON i.customer_id = c.id
  GROUP BY c.id, c.email ORDER BY c.id"
