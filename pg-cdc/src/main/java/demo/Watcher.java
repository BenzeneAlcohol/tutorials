package demo;

import org.postgresql.PGConnection;
import org.postgresql.replication.LogSequenceNumber;
import org.postgresql.replication.PGReplicationStream;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

/**
 * Change data capture, step 1: print every change made in Postgres, as it happens.
 *
 * Postgres writes every change to its write-ahead log (WAL) before it changes the table itself.
 * With wal_level=logical, Postgres can decode the WAL back into row changes and stream them
 * to a client, the same way a replica receives them. This program is that client.
 */
public class Watcher {

    static final String URL = "jdbc:postgresql://localhost:5437/demo";
    // Which slot to read from. A slot has one reader at a time; give a second watcher its own slot name.
    static String slot = "watcher_slot";

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            slot = args[0];
        }
        createSlotIfMissing();

        // A replication connection, not a normal one. The replication protocol only accepts
        // "simple" queries, and the driver needs to know the server supports it (9.4+).
        Connection replication = DriverManager.getConnection(
                URL + "?replication=database&preferQueryMode=simple&assumeMinServerVersion=9.4", "demo", "demo");

        PGReplicationStream stream = replication.unwrap(PGConnection.class)
                .getReplicationAPI()
                .replicationStream()
                .logical()
                .withSlotName(slot)
                .withSlotOption("skip-empty-xacts", true)     // don't print transactions that changed no rows
                .withStatusInterval(1, TimeUnit.SECONDS)      // report our position to Postgres every second
                .start();

        System.out.println("Watching for changes. Make one in psql...");
        while (true) {
            ByteBuffer message = stream.read();              // waits until Postgres sends the next change
            String change = StandardCharsets.UTF_8.decode(message).toString();
            String now = LocalTime.now().format(CLOCK);

            if (change.startsWith("COMMIT")) {
                // Acknowledge whole transactions: "I've handled everything up to here."
                // Postgres may then delete that part of the WAL, and if this program restarts,
                // it continues after this transaction instead of starting from the beginning.
                LogSequenceNumber position = stream.getLastReceiveLSN();
                stream.setAppliedLSN(position);
                stream.setFlushedLSN(position);
                System.out.println(now + "  " + change + "   (WAL position " + position.asString() + ", acknowledged)");
            } else {
                System.out.println(now + "  " + change);
            }
        }
    }

    static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    /**
     * A replication slot is Postgres's bookmark for one consumer. It remembers how far that consumer
     * has read, and keeps every WAL record after that point until the consumer confirms it.
     * test_decoding is an output plugin that ships with Postgres and turns WAL records into readable text.
     */
    static void createSlotIfMissing() throws Exception {
        Connection db = DriverManager.getConnection(URL, "demo", "demo");
        PreparedStatement check = db.prepareStatement("SELECT 1 FROM pg_replication_slots WHERE slot_name = ?");
        check.setString(1, slot);
        ResultSet found = check.executeQuery();
        if (!found.next()) {
            PreparedStatement create = db.prepareStatement("SELECT pg_create_logical_replication_slot(?, 'test_decoding')");
            create.setString(1, slot);
            create.executeQuery();
            System.out.println("Created replication slot " + slot);
        }
        db.close();
    }
}
