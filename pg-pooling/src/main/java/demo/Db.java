package demo;

import java.sql.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared settings + helpers used by all three demos. */
public final class Db {
    public static final String USER = "demo", PASS = "demo";

    /** Straight to Postgres. */
    public static final String DIRECT_URL  = "jdbc:postgresql://localhost:5433/demo";

    /** Through PgBouncer. prepareThreshold=0 disables server-side prepared statements,
     *  the classic gotcha with transaction-mode poolers (your next statement may land
     *  on a different server connection that never saw the PREPARE). */
    public static final String BOUNCER_URL = "jdbc:postgresql://localhost:6432/demo?prepareThreshold=0";

    /** What one "web request" does in the DB: a query that takes ~50 ms. */
    public static void handleRequest(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SELECT pg_sleep(0.05)");
        }
    }

    /**
     * Polls pg_stat_activity (directly on Postgres) to count how many REAL server
     * connections exist right now. Each one is a separate OS process on the DB host.
     */
    public static final class Watcher implements AutoCloseable {
        private final AtomicInteger peak = new AtomicInteger();
        private volatile boolean running = true;
        private final Thread thread;

        public Watcher() throws SQLException {
            Connection c = DriverManager.getConnection(DIRECT_URL, USER, PASS); // grab our slot first
            thread = Thread.ofPlatform().daemon().start(() -> {
                try (c; PreparedStatement ps = c.prepareStatement("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = 'demo' AND backend_type = 'client backend'
                          AND pid <> pg_backend_pid()""")) {
                    while (running) {
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            peak.accumulateAndGet(rs.getInt(1), Math::max);
                        }
                        Thread.sleep(20);
                    }
                } catch (Exception ignored) { }
            });
        }
        public int peak() { return peak.get(); }
        @Override public void close() throws InterruptedException { running = false; thread.join(); }
    }

    private Db() { }
}
