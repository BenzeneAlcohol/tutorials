package demo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Random;

/**
 * One user of our web app. Runs in its own thread and sends read requests one after another.
 * It writes down how long each part of every request took.
 */
public class SimulatedUser extends Thread {

    ArrayList<Double> connectTimes = new ArrayList<>();  // ms to get a connection
    ArrayList<Double> queryTimes = new ArrayList<>();    // ms to run the query
    ArrayList<Double> requestTimes = new ArrayList<>();  // ms for the whole request
    int failedRequests = 0;
    String lastError = null;

    Random random = new Random();

    @Override
    public void run() {
        for (int i = 0; i < Monolith.REQUESTS_PER_USER; i++) {
            handleOneRequest();
        }
    }

    /** One request, e.g. "show me the 10 most expensive products in category X". */
    void handleOneRequest() {
        long start = System.nanoTime();
        Connection conn = null;
        try {
            // Step 1: get a connection
            conn = Monolith.getConnection();
            long gotConnection = System.nanoTime();

            // Step 2: run the read query
            String category = "category-" + random.nextInt(50);
            if (Monolith.QUERY_MODE.equals("same")) {
                category = "category-7";        // every request asks for the same rows
            }
            String sql = "SELECT id, name, price FROM products WHERE category = ? ORDER BY price DESC LIMIT 10";
            if (Monolith.QUERY_MODE.equals("unique-sql")) {
                // A different SQL text every time, like SQL glued together from strings.
                // Neither the driver nor Postgres can reuse a prepared statement or a plan.
                sql = "/* request " + random.nextInt(1000000000) + " */ " + sql;
            }
            PreparedStatement query = conn.prepareStatement(sql);
            query.setString(1, category);
            ResultSet rows = query.executeQuery();
            while (rows.next()) {
                // A real app would turn each row into JSON/HTML here.
            }
            query.close();
            long queryDone = System.nanoTime();

            // Step 3: release the connection.
            //   No pool -> the connection is really closed (the Postgres process exits).
            //   Pool    -> the connection is just handed back to the pool for the next request.
            conn.close();
            conn = null;
            long end = System.nanoTime();

            connectTimes.add((gotConnection - start) / 1_000_000.0);
            queryTimes.add((queryDone - gotConnection) / 1_000_000.0);
            requestTimes.add((end - start) / 1_000_000.0);
        } catch (SQLException e) {
            failedRequests = failedRequests + 1;
            lastError = e.getMessage();
        } finally {
            if (conn != null) {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                    // nothing we can do
                }
            }
        }
    }
}
