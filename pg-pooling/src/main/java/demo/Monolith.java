package demo;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;

/**
 * MONOLITH DEMO: one application, many users sending read requests at the same time.
 *
 * Usage:
 *   Monolith nopool 15   -> 15 users, every request opens a brand-new connection
 *   Monolith pool 15     -> 15 users, all requests share a pool of 5 connections
 *   Monolith pool 15 10  -> same, but with a pool of 10 connections
 *
 * Every simulated user (a thread) sends REQUESTS_PER_USER read requests, one after another.
 * For every request we measure:
 *   - how long it took to GET a connection   (open a new one, or borrow one from the pool)
 *   - how long the actual SQL query took
 */
public class Monolith {

    static final String URL = "jdbc:postgresql://localhost:5433/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";

    static final int REQUESTS_PER_USER = 200;
    static int POOL_SIZE = 5;   // default; can be changed with a 3rd argument

    // Which query each request sends; can be changed with a 4th argument:
    //   random     : a random category of the 50 (default)
    //   same       : always the same category
    //   unique-sql : random category, and a different SQL text every time
    static String QUERY_MODE = "random";

    // Only used in "pool" mode. Stays null in "nopool" mode.
    static HikariDataSource pool = null;

    public static void main(String[] args) throws Exception {
        String mode = args[0];                        // "nopool" or "pool"
        int numberOfUsers = Integer.parseInt(args[1]);
        if (args.length > 2) {
            POOL_SIZE = Integer.parseInt(args[2]);    // optional: "pool 15 10" = pool of 10
        }
        if (args.length > 3) {
            QUERY_MODE = args[3];                     // optional: "pool 15 5 same"
        }

        System.out.println("Mode: " + mode + ",  users at the same time: " + numberOfUsers
                + ",  requests per user: " + REQUESTS_PER_USER + ",  queries: " + QUERY_MODE);

        // Ask Postgres how many connections have ever been opened to it (so far).
        int sessionsBefore = countSessionsOpenedSoFar();

        if (mode.equals("pool")) {
            long poolStart = System.nanoTime();
            pool = createPool();
            System.out.printf("Pool of %d connections created in %.0f ms (happens ONCE, when the app starts)%n",
                    POOL_SIZE, millisSince(poolStart));
        }

        // Create one thread per user, start them all, and wait until all are finished.
        SimulatedUser[] users = new SimulatedUser[numberOfUsers];
        for (int i = 0; i < numberOfUsers; i++) {
            users[i] = new SimulatedUser();
        }

        long testStart = System.nanoTime();
        for (int i = 0; i < numberOfUsers; i++) {
            users[i].start();
        }
        for (int i = 0; i < numberOfUsers; i++) {
            users[i].join();
        }
        double testMillis = millisSince(testStart);

        if (pool != null) {
            pool.close();
        }
        int sessionsAfter = countSessionsOpenedSoFar();

        // Collect all measurements from all users into one list each.
        ArrayList<Double> connectTimes = new ArrayList<>();
        ArrayList<Double> queryTimes = new ArrayList<>();
        ArrayList<Double> requestTimes = new ArrayList<>();
        int failed = 0;
        String exampleError = null;
        for (int i = 0; i < numberOfUsers; i++) {
            connectTimes.addAll(users[i].connectTimes);
            queryTimes.addAll(users[i].queryTimes);
            requestTimes.addAll(users[i].requestTimes);
            failed = failed + users[i].failedRequests;
            if (users[i].lastError != null) {
                exampleError = users[i].lastError;
            }
        }
        int succeeded = requestTimes.size();

        // ---- Print the report ----
        System.out.println();
        System.out.printf("Total time for the whole test   : %.2f seconds%n", testMillis / 1000);
        System.out.printf("Successful requests             : %d%n", succeeded);
        System.out.printf("Failed requests                 : %d%n", failed);
        if (exampleError != null) {
            System.out.println("   example error: " + exampleError);
        }
        System.out.printf("Throughput                      : %.0f requests per second%n", succeeded / (testMillis / 1000));
        System.out.println();
        System.out.println("Per request (in milliseconds)       average    slowest 5%    worst");
        printRow("  getting a connection           ", connectTimes);
        printRow("  running the SELECT query       ", queryTimes);
        printRow("  whole request (what user feels)", requestTimes);
        System.out.println();
        System.out.printf("Share of request time spent just getting a connection: %.0f%%%n",
                100 * sum(connectTimes) / sum(requestTimes));
        System.out.println("New connections Postgres had to open: " + (sessionsAfter - sessionsBefore - 1)
                + "  (each one = a new process started on the database server)");
    }

    /** Get a connection: either open a brand-new one, or borrow one from the pool. */
    static Connection getConnection() throws SQLException {
        if (pool == null) {
            // No pool: TCP connect + login + Postgres starts a new process for us. Every time.
            return DriverManager.getConnection(URL, USER, PASSWORD);
        } else {
            // Pool: hand out an already-open connection. If all 5 are busy, wait for one.
            return pool.getConnection();
        }
    }

    static HikariDataSource createPool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(URL);
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        config.setMaximumPoolSize(POOL_SIZE);   // never more than 5 connections
        config.setMinimumIdle(POOL_SIZE);       // open all 5 right away and keep them open
        config.setConnectionTimeout(10000);     // a request may wait up to 10 s for a free connection
        HikariDataSource dataSource = new HikariDataSource(config);

        // Wait until the pool has actually opened all its connections, so the test is fair.
        while (dataSource.getHikariPoolMXBean().getTotalConnections() < POOL_SIZE) {
            sleep(10);
        }
        return dataSource;
    }

    /** Postgres keeps a counter of every connection ("session") ever opened to a database. */
    static int countSessionsOpenedSoFar() throws SQLException {
        sleep(1000); // Postgres updates its statistics with a small delay
        Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
        Statement statement = conn.createStatement();
        ResultSet result = statement.executeQuery(
                "SELECT sessions FROM pg_stat_database WHERE datname = 'demo'");
        result.next();
        int sessions = result.getInt(1);
        conn.close();
        return sessions;
    }

    static void printRow(String label, ArrayList<Double> times) {
        if (times.isEmpty()) {
            System.out.println(label + "     -");
            return;
        }
        ArrayList<Double> sorted = new ArrayList<>(times);
        Collections.sort(sorted);
        double average = sum(sorted) / sorted.size();
        double slowest5Percent = sorted.get((int) (sorted.size() * 0.95)); // the "p95"
        double worst = sorted.get(sorted.size() - 1);
        System.out.printf("%s   %7.2f      %7.2f    %7.2f%n", label, average, slowest5Percent, worst);
    }

    static double sum(ArrayList<Double> numbers) {
        double total = 0;
        for (double n : numbers) {
            total = total + n;
        }
        return total;
    }

    static double millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            // ignore
        }
    }
}
