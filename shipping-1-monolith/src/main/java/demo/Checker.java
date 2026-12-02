package demo;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.postgresql.PGConnection;

/**
 * Compares three sets of records: the client's replies, our database, and the warehouse's own files.
 * It doesn't use any of the app's code. Duplicates are counted from the warehouse's records alone,
 * because our database can't know about a shipment whose ID we never saved.
 *
 * Usage: Checker <mode> <folder with the three files> <settled|unsettled>
 *   unsettled : work was still running, so more shipments could appear and the result can't be a pass
 */
public class Checker {

    static final int MAX_EXAMPLES = 10;

    private final Connection db;
    private int problems = 0;

    Checker(Connection db) {
        this.db = db;
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path folder = Path.of(args[1]);
        boolean settled = args[2].equals("settled");
        try (Connection db = DriverManager.getConnection("jdbc:postgresql://localhost:5442/demo", "demo", "demo")) {
            Checker checker = new Checker(db);
            checker.loadRecords(folder);
            checker.printTotals();
            checker.checkShipments();
            if (mode.equals("queue")) {
                checker.checkJobs();
            }
            checker.explainRepeatedRequests();
            checker.printResult(settled);
        }
    }

    /** Copies the client's and the warehouse's files into temporary tables that only this connection can see. */
    private void loadRecords(Path folder) throws SQLException, IOException {
        run("CREATE TEMP TABLE client_replies (order_id TEXT, due_millis BIGINT, reply TEXT, latency_millis BIGINT)");
        run("CREATE TEMP TABLE warehouse_requests (request_number INT, arrived_at TIMESTAMPTZ, order_id TEXT, idempotency_key TEXT)");
        run("CREATE TEMP TABLE warehouse_shipments (shipment_id TEXT, order_id TEXT, idempotency_key TEXT,"
                + " request_number INT, created_at TIMESTAMPTZ)");
        copy(folder.resolve("orders.txt"), "client_replies");
        copy(folder.resolve("requests.txt"), "warehouse_requests");
        copy(folder.resolve("shipments.txt"), "warehouse_shipments");
        // Shipment IDs that only one side has. An ID must also belong to the same order on both sides.
        run("""
                CREATE TEMP TABLE unmatched_shipments AS
                SELECT coalesce(w.order_id, s.order_id) AS order_id,
                       w.shipment_id AS warehouse_has, s.shipment_id AS we_saved
                FROM warehouse_shipments w
                FULL JOIN shipments s ON s.shipment_id = w.shipment_id AND s.order_id = w.order_id
                WHERE w.shipment_id IS NULL OR s.shipment_id IS NULL
                """);
    }

    private void printTotals() throws SQLException {
        System.out.println("Orders confirmed to the client : "
                + number("SELECT count(DISTINCT order_id) FROM client_replies WHERE reply IN ('200', '201')"));
        System.out.println("Orders in Postgres             : " + number("SELECT count(*) FROM orders"));
        System.out.println("Jobs in Postgres               : " + number("SELECT count(*) FROM jobs")
                + "   (highest attempt number: " + number("SELECT coalesce(max(attempt), 0) FROM jobs") + ")");
        System.out.println("Requests to the warehouse      : " + number("SELECT count(*) FROM warehouse_requests"));
        System.out.println("Shipments at the warehouse     : " + number("SELECT count(*) FROM warehouse_shipments"));
        System.out.println("Shipments saved in Postgres    : " + number("SELECT count(*) FROM shipments"));
    }

    private void checkShipments() throws SQLException {
        check("LOST", "confirmed to the client, but not in Postgres", """
                SELECT DISTINCT c.order_id FROM client_replies c
                WHERE c.reply IN ('200', '201')
                  AND NOT EXISTS (SELECT 1 FROM orders o WHERE o.id = c.order_id)
                ORDER BY 1
                """);
        check("DUPLICATE", "the warehouse has more than one shipment for an order", """
                SELECT order_id || ' has ' || count(*) || ' shipments: ' || string_agg(shipment_id, ', ' ORDER BY shipment_id)
                FROM warehouse_shipments
                GROUP BY order_id HAVING count(*) > 1 ORDER BY order_id
                """);
        check("MISSING", "we have the order, but the warehouse has no shipment for it", """
                SELECT o.id FROM orders o
                WHERE NOT EXISTS (SELECT 1 FROM warehouse_shipments w WHERE w.order_id = o.id)
                ORDER BY o.id
                """);
        check("UNEXPECTED", "the warehouse has a shipment for an order we don't have", """
                SELECT w.shipment_id || ' for ' || w.order_id FROM warehouse_shipments w
                WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.id = w.order_id)
                ORDER BY w.shipment_id
                """);
        check("NOT SAVED", "the warehouse has a shipment ID that we haven't saved for that order",
                "SELECT warehouse_has || ' for ' || order_id FROM unmatched_shipments WHERE we_saved IS NULL ORDER BY 1");
        check("NOT FOUND", "we saved a shipment ID that the warehouse doesn't have for that order",
                "SELECT we_saved || ' for ' || order_id FROM unmatched_shipments WHERE warehouse_has IS NULL ORDER BY 1");
    }

    private void checkJobs() throws SQLException {
        check("NO JOB", "an order without a job", """
                SELECT o.id FROM orders o
                WHERE NOT EXISTS (SELECT 1 FROM jobs j WHERE j.order_id = o.id)
                ORDER BY o.id
                """);
        check("NOT DONE", "a job that isn't finished",
                "SELECT order_id || ' is ' || status || ', attempt ' || attempt FROM jobs WHERE status <> 'done' ORDER BY id");
        check("DONE WITHOUT SHIPMENT", "a finished job without a saved shipment ID", """
                SELECT j.order_id FROM jobs j
                WHERE j.status = 'done' AND NOT EXISTS (SELECT 1 FROM shipments s WHERE s.order_id = j.order_id)
                ORDER BY j.id
                """);
    }

    /** Each row the query returns is one problem. */
    private void check(String name, String meaning, String sql) throws SQLException {
        int found = 0;
        String examples = "";
        try (Statement statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                found = found + 1;
                if (found <= MAX_EXAMPLES) {
                    examples = examples + "  " + rows.getString(1) + "\n";
                }
            }
        }
        if (found > 0) {
            System.out.print(name + ": " + found + "   (" + meaning + ")\n" + examples);
        }
        problems = problems + found;
    }

    /** For orders the warehouse was asked about more than once: what each request did, and why any duplicate happened. */
    private void explainRepeatedRequests() throws SQLException {
        String repeated = "SELECT order_id FROM warehouse_requests GROUP BY order_id HAVING count(*) > 1"
                + " ORDER BY order_id LIMIT " + MAX_EXAMPLES;
        try (Statement statement = db.createStatement(); ResultSet orders = statement.executeQuery(repeated)) {
            while (orders.next()) {
                explainOrder(orders.getString(1));
            }
        }
    }

    private void explainOrder(String orderId) throws SQLException {
        System.out.println("Requests for " + orderId + ":");
        String requests = """
                SELECT r.request_number, r.idempotency_key, w.shipment_id, s.shipment_id IS NOT NULL AS saved
                FROM warehouse_requests r
                LEFT JOIN warehouse_shipments w ON w.request_number = r.request_number
                LEFT JOIN shipments s ON s.shipment_id = w.shipment_id AND s.order_id = w.order_id
                WHERE r.order_id = ?
                ORDER BY r.request_number
                """;
        try (PreparedStatement statement = db.prepareStatement(requests)) {
            statement.setString(1, orderId);
            ResultSet request = statement.executeQuery();
            while (request.next()) {
                System.out.println("  request " + request.getInt("request_number")
                        + "   key: " + request.getString("idempotency_key")
                        + "   " + describe(request.getString("shipment_id"), request.getBoolean("saved")));
            }
        }
        printLikelyCause(orderId);
    }

    private static String describe(String shipmentId, boolean saved) {
        if (shipmentId == null) {
            return "didn't create a shipment";
        }
        if (saved) {
            return "created " + shipmentId + ", saved in our database";
        }
        return "created " + shipmentId + ", NOT SAVED in our database";
    }

    private void printLikelyCause(String orderId) throws SQLException {
        String created = "FROM warehouse_shipments WHERE order_id = ?";
        if (number("SELECT count(*) " + created, orderId) < 2) {
            return;
        }
        if (number("SELECT count(*) " + created + " AND idempotency_key = 'none'", orderId) > 0) {
            System.out.println("  Likely cause: the app didn't send a key");
        } else if (number("SELECT count(DISTINCT idempotency_key) " + created, orderId) > 1) {
            System.out.println("  Likely cause: the key changed between attempts");
        } else {
            System.out.println("  Likely cause: the warehouse forgot the key, or its duplicate protection failed");
        }
    }

    /** With no orders and no shipments, every check passes. That must not count as a pass. */
    private boolean nothingToCheck() throws SQLException {
        return number("SELECT (SELECT count(*) FROM client_replies WHERE reply IN ('200', '201'))"
                + " + (SELECT count(*) FROM orders) + (SELECT count(*) FROM warehouse_shipments)") == 0;
    }

    private void printResult(boolean settled) throws SQLException {
        if (nothingToCheck()) {
            System.out.println("RESULT: INVALID (there was nothing to check)");
        } else if (!settled) {
            System.out.println("RESULT: INCOMPLETE (work was still running, so this can't be a pass)");
        } else if (problems > 0) {
            System.out.println("RESULT: FAIL");
        } else {
            System.out.println("RESULT: PASS");
        }
    }

    private void run(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.execute(sql);
        }
    }

    private void copy(Path file, String table) throws SQLException, IOException {
        try (BufferedReader reader = Files.newBufferedReader(file)) {
            db.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY " + table + " FROM STDIN", reader);
        }
    }

    private long number(String sql, String... values) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            ResultSet result = statement.executeQuery();
            result.next();
            return result.getLong(1);
        }
    }
}
