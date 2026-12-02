package demo;

import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * DEMO 4: Doing slow work while holding a connection.
 *
 * Every request: read a product from the DB, then call a slow "payment API" (50 ms).
 *
 *   HoldingConnection inside  5   -> API call happens INSIDE the transaction (connection held)
 *   HoldingConnection outside 5   -> API call happens AFTER the connection is given back
 *   HoldingConnection inside  15  -> the "fix" people try first: a bigger pool
 */
public class HoldingConnection {

    static final int USERS = 15;
    static final int REQUESTS_PER_USER = 20;
    static final int API_CALL_MILLIS = 50;

    static HikariDataSource pool;
    static boolean callInsideTransaction;

    public static void main(String[] args) throws Exception {
        callInsideTransaction = args[0].equals("inside");
        Monolith.POOL_SIZE = Integer.parseInt(args[1]);
        pool = Monolith.createPool();

        User[] users = new User[USERS];
        long start = System.nanoTime();
        for (int i = 0; i < USERS; i++) {
            users[i] = new User();
            users[i].start();
        }
        double totalWait = 0;
        for (int i = 0; i < USERS; i++) {
            users[i].join();
            totalWait = totalWait + users[i].waitMillis;
        }
        double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
        pool.close();

        int requests = USERS * REQUESTS_PER_USER;
        System.out.printf("API call %s the transaction, pool of %d%n",
                callInsideTransaction ? "INSIDE" : "OUTSIDE", Monolith.POOL_SIZE);
        System.out.printf("  Total time                       : %.2f s%n", seconds);
        System.out.printf("  Throughput                       : %.0f requests/s%n", requests / seconds);
        System.out.printf("  Avg time per request             : %.1f ms%n", USERS * seconds * 1000 / requests);
        System.out.printf("  Avg time waiting for a connection: %.1f ms%n", totalWait / requests);
    }

    static class User extends Thread {
        double waitMillis = 0;

        @Override
        public void run() {
            try {
                for (int i = 0; i < REQUESTS_PER_USER; i++) {
                    handleRequest();
                }
            } catch (Exception e) {
                System.out.println("Request failed: " + e.getMessage());
            }
        }

        void handleRequest() throws Exception {
            long start = System.nanoTime();
            Connection conn = pool.getConnection();
            waitMillis = waitMillis + (System.nanoTime() - start) / 1_000_000.0;

            conn.setAutoCommit(false);              // start a transaction, like Spring's @Transactional
            PreparedStatement query = conn.prepareStatement("SELECT name, price FROM products WHERE id = ?");
            query.setInt(1, 1 + (int) (Math.random() * 100000));
            ResultSet product = query.executeQuery();
            product.next();

            if (callInsideTransaction) {
                callPaymentApi();                   // BAD: the connection sits idle, but nobody else can use it
                conn.commit();
                conn.close();
            } else {
                conn.commit();
                conn.close();                       // GOOD: give the connection back first...
                callPaymentApi();                   // ...then do the slow work
            }
        }
    }

    /** Pretend to call another service over the network. */
    static void callPaymentApi() throws InterruptedException {
        Thread.sleep(API_CALL_MILLIS);
    }
}
