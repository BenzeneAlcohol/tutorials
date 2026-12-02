package demo;

import java.sql.*;

/**
 * STEP 1 — Why pool at all?
 * Opening a Postgres connection = TCP handshake + (TLS) + SCRAM auth + Postgres
 * fork()ing a brand-new backend process. Compare that to just reusing one.
 */
public class ConnectionCost {
    static final int N = 100;

    public static void main(String[] args) throws Exception {
        // warm-up (JIT, class loading) so we measure the DB, not the JVM
        try (Connection c = DriverManager.getConnection(Db.DIRECT_URL, Db.USER, Db.PASS)) { quick(c); }

        long t0 = System.nanoTime();
        for (int i = 0; i < N; i++) {
            try (Connection c = DriverManager.getConnection(Db.DIRECT_URL, Db.USER, Db.PASS)) { // NEW conn every time
                quick(c);
            }
        }
        double fresh = ms(t0) / N;

        long t1 = System.nanoTime();
        try (Connection c = DriverManager.getConnection(Db.DIRECT_URL, Db.USER, Db.PASS)) {   // ONE conn, reused
            for (int i = 0; i < N; i++) quick(c);
        }
        double reused = ms(t1) / N;

        System.out.printf("new connection per query : %6.2f ms/query%n", fresh);
        System.out.printf("reused connection        : %6.2f ms/query%n", reused);
        System.out.printf("=> connecting costs ~%.0fx the query itself%n", fresh / reused);
    }

    static void quick(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) { st.execute("SELECT 1"); }
    }
    static double ms(long start) { return (System.nanoTime() - start) / 1e6; }
}
