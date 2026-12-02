package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;

/**
 * HOT WRITES: a flash sale. Many buyers, ONE product row.
 * Every buyer keeps buying for 5 seconds. Every mode is correct (no lost updates);
 * they differ in how long the buyers have to wait for each other.
 *
 * Usage: HotWrites <mode> <buyers>
 *   forupdate : SELECT ... FOR UPDATE, then UPDATE, then COMMIT  (the fix from part 1)
 *   atomic    : one single UPDATE ... SET stock = stock - 1      (lock held for less time)
 *   buckets   : stock split over 10 rows, buyer picks a random one (10 locks instead of 1)
 */
public class HotWrites {

    static final String URL = "jdbc:postgresql://localhost:5434/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";

    static final int TEST_SECONDS = 5;
    static final int START_STOCK = 1000000;   // big, so the sale never sells out during the test
    static final int BUCKETS = 10;

    static String mode;
    static long endTime;

    public static void main(String[] args) throws Exception {
        mode = args[0];
        int numberOfBuyers = Integer.parseInt(args[1]);

        Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
        resetStock(conn);
        System.out.println("Mode: " + mode + ", buyers: " + numberOfBuyers + ", buying for " + TEST_SECONDS + " seconds");
        System.out.println();

        endTime = System.currentTimeMillis() + TEST_SECONDS * 1000;
        LockWatcher watcher = new LockWatcher();
        watcher.start();

        FlashSaleBuyer[] buyers = new FlashSaleBuyer[numberOfBuyers];
        for (int i = 0; i < numberOfBuyers; i++) {
            buyers[i] = new FlashSaleBuyer();
            buyers[i].start();
        }
        int purchases = 0;
        for (int i = 0; i < numberOfBuyers; i++) {
            buyers[i].join();
            purchases = purchases + buyers[i].purchases;
        }
        watcher.join();

        int sold = START_STOCK - readTotalStock(conn);
        System.out.println();
        System.out.println("Purchases                 : " + purchases + "  (stock went down by " + sold + ")");
        System.out.printf("Throughput                : %.0f purchases per second%n", purchases / (double) TEST_SECONDS);
        System.out.printf("Avg time per purchase     : %.2f ms%n", numberOfBuyers * TEST_SECONDS * 1000.0 / purchases);
        System.out.printf("Avg sessions waiting for the lock: %.1f of %d%n", watcher.averageWaiting(), numberOfBuyers);
        conn.close();
    }

    /** One product with a big stock, and the same stock split over 10 "bucket" rows. */
    static void resetStock(Connection conn) throws SQLException {
        Statement statement = conn.createStatement();
        statement.execute("CREATE TABLE IF NOT EXISTS products (id INT PRIMARY KEY, name TEXT, stock INT)");
        statement.execute("DELETE FROM products");
        statement.execute("INSERT INTO products VALUES (1, 'Headphones', " + START_STOCK + ")");

        statement.execute("CREATE TABLE IF NOT EXISTS stock_buckets (product_id INT, bucket INT, stock INT, PRIMARY KEY (product_id, bucket))");
        statement.execute("DELETE FROM stock_buckets");
        for (int bucket = 0; bucket < BUCKETS; bucket++) {
            statement.execute("INSERT INTO stock_buckets VALUES (1, " + bucket + ", " + (START_STOCK / BUCKETS) + ")");
        }
    }

    static int readTotalStock(Connection conn) throws SQLException {
        String sql = "SELECT stock FROM products WHERE id = 1";
        if (mode.equals("buckets")) {
            sql = "SELECT sum(stock) FROM stock_buckets WHERE product_id = 1";   // real stock = all buckets added up
        }
        ResultSet result = conn.createStatement().executeQuery(sql);
        result.next();
        return result.getInt(1);
    }
}

/** One buyer: keeps buying until the test time is over. */
class FlashSaleBuyer extends Thread {

    int purchases = 0;
    Random random = new Random();

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(HotWrites.URL, HotWrites.USER, HotWrites.PASSWORD);
            while (System.currentTimeMillis() < HotWrites.endTime) {
                if (HotWrites.mode.equals("forupdate")) {
                    buyWithSelectForUpdate(conn);
                } else if (HotWrites.mode.equals("atomic")) {
                    buyWithAtomicUpdate(conn);
                } else {
                    buyFromRandomBucket(conn);
                }
            }
            conn.close();
        } catch (SQLException e) {
            System.out.println("Buyer failed: " + e.getMessage());
        }
    }

    /** 3 round trips to the database while holding the lock: SELECT, UPDATE, COMMIT. */
    void buyWithSelectForUpdate(Connection conn) throws SQLException {
        conn.setAutoCommit(false);
        Statement statement = conn.createStatement();
        ResultSet result = statement.executeQuery("SELECT stock FROM products WHERE id = 1 FOR UPDATE");  // lock taken
        result.next();
        int stock = result.getInt("stock");
        if (stock > 0) {
            statement.executeUpdate("UPDATE products SET stock = " + (stock - 1) + " WHERE id = 1");
            purchases = purchases + 1;
        }
        conn.commit();                                                                                     // lock released
    }

    /** 1 round trip: the database reads, subtracts and writes in one go, and commits right away. */
    void buyWithAtomicUpdate(Connection conn) throws SQLException {
        conn.setAutoCommit(true);
        int updatedRows = conn.createStatement().executeUpdate(
                "UPDATE products SET stock = stock - 1 WHERE id = 1 AND stock > 0");
        if (updatedRows == 1) {      // 0 rows updated would mean: sold out
            purchases = purchases + 1;
        }
    }

    /** Same single UPDATE, but on one of 10 rows, so up to 10 buyers can go at the same time. */
    void buyFromRandomBucket(Connection conn) throws SQLException {
        conn.setAutoCommit(true);
        int bucket = random.nextInt(HotWrites.BUCKETS);
        int updatedRows = conn.createStatement().executeUpdate(
                "UPDATE stock_buckets SET stock = stock - 1 WHERE product_id = 1 AND bucket = " + bucket + " AND stock > 0");
        if (updatedRows == 1) {
            purchases = purchases + 1;
        }
        // A real shop would try another bucket when this one is empty. Our stock is big enough that it never is.
    }
}

/** Asks Postgres twice a second what every buyer's session is doing right now. */
class LockWatcher extends Thread {

    int samples = 0;
    int totalWaiting = 0;

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(HotWrites.URL, HotWrites.USER, HotWrites.PASSWORD);
            String sql = "SELECT"
                    + "  count(*) FILTER (WHERE wait_event_type = 'Lock'),"
                    + "  count(*) FILTER (WHERE state = 'idle in transaction'),"
                    + "  count(*) FILTER (WHERE state = 'active' AND (wait_event_type IS NULL OR wait_event_type <> 'Lock'))"
                    + " FROM pg_stat_activity"
                    + " WHERE backend_type = 'client backend' AND pid <> pg_backend_pid()";
            Thread.sleep(500);   // let the buyers get going first
            while (System.currentTimeMillis() < HotWrites.endTime - 250) {
                ResultSet result = conn.createStatement().executeQuery(sql);
                result.next();
                int waitingForLock = result.getInt(1);
                int inTransactionWaitingForApp = result.getInt(2);
                int runningInDatabase = result.getInt(3);
                System.out.println("[pg_stat_activity] waiting for the lock: " + waitingForLock
                        + " | in transaction, waiting for the app: " + inTransactionWaitingForApp
                        + " | running in the database: " + runningInDatabase);
                samples = samples + 1;
                totalWaiting = totalWaiting + waitingForLock;
                Thread.sleep(500);
            }
            conn.close();
        } catch (Exception e) {
            System.out.println("Watcher failed: " + e.getMessage());
        }
    }

    double averageWaiting() {
        return totalWaiting / (double) samples;
    }
}
