#!/bin/bash
# Runs 2 copies of StockDemo at the same time against the same database,
# like 2 servers of the same app. Each copy has 20 buyers making 100 purchases.
cd "$(dirname "$0")"

# Compile, and find the Postgres driver jar so we can start Java directly (faster than mvn).
mvn -q compile
CLASSPATH="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout)"

# Reset the stock to 200 (2 instances x 100 purchases).
docker compose exec -T postgres psql -q -U demo -d demo -c "SET client_min_messages = warning;
  CREATE TABLE IF NOT EXISTS products (id INT PRIMARY KEY, name TEXT, stock INT);
  DELETE FROM products;
  INSERT INTO products VALUES (1, 'Headphones', 200);"
echo "Stock before: 200"

# Both instances start buying 2 seconds from now (Java needs a moment to start).
START_AT=$(( $(date +%s%3N) + 2000 ))
java -cp "$CLASSPATH" demo.StockDemo $START_AT | sed -u 's/^/[server 1] /' &
java -cp "$CLASSPATH" demo.StockDemo $START_AT | sed -u 's/^/[server 2] /' &
wait

FINAL=$(docker compose exec -T postgres psql -U demo -d demo -tAc "SELECT stock FROM products WHERE id = 1")
echo
echo "Purchases made : 200"
echo "Stock should be: 0"
echo "Stock actually : $FINAL"
echo "Lost updates   : $FINAL"
