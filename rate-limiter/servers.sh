#!/bin/bash
# Start or stop the app servers. Each server is a separate Java process (a separate "machine").
#   ./servers.sh start 3 memory   -> 3 servers on ports 8081, 8082, 8083, limiter mode "memory"
#   ./servers.sh stop
pkill -f "demo.Server " 2>/dev/null   # always stop the old servers first
sleep 0.5
if [ "$1" = "stop" ]; then echo "Servers stopped."; exit 0; fi

COUNT=$2
MODE=$3
mvn -q compile dependency:copy-dependencies -DoutputDirectory=target/lib
for i in $(seq 1 $COUNT); do
  PORT=$((8080 + i))
  java -cp "target/classes:target/lib/*" demo.Server $PORT $MODE > target/server-$PORT.log 2>&1 &
done
sleep 1.5
echo "Started $COUNT server(s), mode=$MODE, ports 8081..$((8080 + COUNT))"
