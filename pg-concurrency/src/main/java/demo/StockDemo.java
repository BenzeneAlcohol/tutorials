package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * A shop has 100 items in stock. 20 buyers each buy 5 items at the same time.
 * Every purchase does: READ the stock, SUBTRACT 1, WRITE it back.
 *
 * 20 buyers x 5 purchases = 100 purchases, so the stock should end at 0.
 */
public class StockDemo {

    static final String URL = "jdbc:postgresql://localhost:5434/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";

    static final int START_STOCK = 100;
    static final int BUYERS = 20;
    static final int PURCHASES_PER_BUYER = 5;

    static final Object lock_obj = new Object();

    public static void main(String[] args) throws Exception {
        // Started by two-instances.sh? Then the script resets and checks the stock,
        // and tells us WHEN to start, so both instances buy at the same moment.
        if (args.length > 0) {
            long startAt = Long.parseLong(args[0]);
            while (System.currentTimeMillis() < startAt) {
                Thread.sleep(1);
            }
            Buyer[] buyers = new Buyer[BUYERS];
            for (int i = 0; i < BUYERS; i++) {
                buyers[i] = new Buyer(i + 1);
                buyers[i].start();
            }
            for (int i = 0; i < BUYERS; i++) {
                buyers[i].join();
            }
            return;
        }

        // 1. Get a Postgres connection
        Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
        Statement statement = conn.createStatement();

        // Create the table (first run only) and reset the stock to 100
        statement.execute("CREATE TABLE IF NOT EXISTS products (id INT PRIMARY KEY, name TEXT, stock INT)");
        statement.execute("DELETE FROM products");
        statement.execute("INSERT INTO products VALUES (1, 'Headphones', " + START_STOCK + ")");

        // 2. Read the stock
        System.out.println("Stock before: " + readStock(conn));
        System.out.println();

        // 3. Start 20 buyers at the same time, and wait until they are all done
        Buyer[] buyers = new Buyer[BUYERS];
        for (int i = 0; i < BUYERS; i++) {
            buyers[i] = new Buyer(i + 1);
            buyers[i].start();
        }
        for (int i = 0; i < BUYERS; i++) {
            buyers[i].join();
        }

        int finalStock = readStock(conn);
        int purchases = BUYERS * PURCHASES_PER_BUYER;
        System.out.println();
        System.out.println("Purchases made : " + purchases);
        System.out.println("Stock should be: " + (START_STOCK - purchases));
        System.out.println("Stock actually : " + finalStock);
        System.out.println("Lost updates   : " + (finalStock - (START_STOCK - purchases)));

        conn.close();
    }

    static int readStock(Connection conn) throws SQLException {
        synchronized (lock_obj) {
            Statement statement = conn.createStatement();
            ResultSet result = statement.executeQuery("SELECT stock FROM products WHERE id = 1 FOR UPDATE");
            result.next();
            return result.getInt("stock");
        }
    }

    static void writeStock(Connection conn, int newStock) throws SQLException {
        synchronized (lock_obj) {
            Statement statement = conn.createStatement();
            statement.executeUpdate("UPDATE products SET stock = " + newStock + " WHERE id = 1");
        }
    }
}

/**
 * One buyer. Runs in its own thread, with its own connection (like a separate
 * user of the app).
 */
class Buyer extends Thread {

    int buyerNumber;

    Buyer(int buyerNumber) {
        this.buyerNumber = buyerNumber;
    }

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(StockDemo.URL, StockDemo.USER, StockDemo.PASSWORD);
            conn.setAutoCommit(false);
            for (int i = 0; i < StockDemo.PURCHASES_PER_BUYER; i++) {
                synchronized (StockDemo.class) {
                    int stock = StockDemo.readStock(conn); // READ
                    int newStock = stock - 1; // SUBTRACT 1
                    StockDemo.writeStock(conn, newStock); // WRITE
                    conn.commit(); 
                    System.out.println("Buyer " + buyerNumber + ": read " + stock + ", wrote " + newStock);
                }

            }

            conn.close();
        } catch (SQLException e) {
            System.out.println("Buyer " + buyerNumber + " failed: " + e.getMessage());
        }
    }
}
