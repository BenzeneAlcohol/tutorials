# Change data capture from the Postgres WAL

Every change Postgres makes is written to its write-ahead log (WAL) first. With `wal_level=logical`, Postgres can decode the WAL back into row changes and stream them to a client over the replication protocol. That's what Debezium does; this tutorial does it with one small Java program.

```
  psql, an app, a batch job ──► Postgres :5437 ──► WAL
                                                    │  logical decoding (test_decoding plugin)
                                                    ▼
                                   replication slot "watcher_slot"  (remembers how far the watcher has read)
                                                    │  replication protocol
                                                    ▼
                                              Watcher.java  → prints every committed change
```

- [Watcher.java](src/main/java/demo/Watcher.java): creates the replication slot if it's missing, streams changes from it, prints them, and acknowledges each transaction after printing it.

## Step 1: see every change in the terminal

```bash
docker compose up -d
mvn -q compile exec:java -Dexec.mainClass=demo.Watcher    # terminal 1: leave it running
docker compose exec postgres psql -U demo -d demo        # terminal 2: change something
```

Things to try in terminal 2:

```sql
INSERT INTO products VALUES (3, 'Water bottle', 180);
UPDATE products SET price = 101 WHERE id = 1;
DELETE FROM products WHERE id = 2;

BEGIN;
UPDATE products SET price = 102 WHERE id = 1;   -- nothing is printed yet...
COMMIT;                                         -- ...it appears now

BEGIN; UPDATE products SET price = 999 WHERE id = 1; ROLLBACK;   -- never appears

ALTER TABLE products ADD COLUMN stock INT DEFAULT 0;              -- never appears (schema changes aren't row changes)
```

Then stop the watcher (Ctrl+C), make a change, and start it again: it prints only the change it missed.

A second watcher on the same slot is refused (`replication slot "watcher_slot" is active for PID ...`). To run a second, independent watcher, give it its own slot, and drop that slot when you're done:

```bash
mvn -q exec:java -Dexec.mainClass=demo.Watcher -Dexec.args=second_slot
docker compose exec postgres psql -U demo -d demo -c "SELECT pg_drop_replication_slot('second_slot')"
```

Look at the slot:

```sql
SELECT slot_name, active, confirmed_flush_lsn, pg_current_wal_lsn() FROM pg_replication_slots;
```

The slot keeps every WAL record the watcher hasn't acknowledged, even while the watcher isn't running. Remove it when you're done:

```bash
docker compose exec postgres psql -U demo -d demo -c "SELECT pg_drop_replication_slot('watcher_slot')"
docker compose down -v      # -v also deletes the database volume
```
