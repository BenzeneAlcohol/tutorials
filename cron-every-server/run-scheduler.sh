#!/bin/bash
# Creates 200 jobs (each takes 100 ms of work), then runs 3 LightScheduler servers
# (3 workers each = 9 workers) for 15 seconds, and reports what happened.
#
#   ./run-scheduler.sh <prefetch> <expirySeconds>
#   example: ./run-scheduler.sh 3 5
cd "$(dirname "$0")"
PREFETCH=$1
EXPIRY=$2

mvn -q compile
CLASSPATH="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"
java -cp "$CLASSPATH" demo.CreateJobs 200
echo "200 jobs created (100 ms each). 9 workers could finish them in about 200 x 0.1 s / 9 = 2.2 s"
echo

for s in server-1 server-2 server-3; do
  java -cp "$CLASSPATH" demo.LightScheduler $s "$PREFETCH" "$EXPIRY" &
done
wait

echo
docker compose exec -T postgres psql -U demo -d demo -c "
  SELECT (SELECT count(*) FROM jobs WHERE status = 'DONE')                    AS jobs_done,
         count(*)                                                              AS executions,
         count(*) - count(DISTINCT job_id)                                     AS duplicate_executions,
         round(extract(epoch FROM max(finished_at) - min(started_at))::numeric, 1) AS seconds_to_finish,
         round((100 * sum(extract(epoch FROM finished_at - started_at))
               / (9 * extract(epoch FROM max(finished_at) - min(started_at))))::numeric) AS worker_busy_pct
  FROM job_runs" -c "
  SELECT split_part(worker, '/', 1) AS server, count(*) AS executions
  FROM job_runs GROUP BY 1 ORDER BY 1" -c "
  SELECT round(avg(extract(epoch FROM first_start - j.due_at))::numeric, 2) AS avg_wait_before_start_s,
         round(max(extract(epoch FROM first_start - j.due_at))::numeric, 2) AS worst_wait_before_start_s
  FROM jobs j JOIN (SELECT job_id, min(started_at) AS first_start FROM job_runs GROUP BY job_id) r ON r.job_id = j.id"
