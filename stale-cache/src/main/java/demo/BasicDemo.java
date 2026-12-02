package demo;

import java.sql.Connection;
import java.sql.PreparedStatement;

/**
 * Demos that need no concurrency.
 *
 *   BasicDemo normal         -> cache-aside working as intended
 *   BasicDemo forgotten 10   -> someone changes the price with plain SQL; cache TTL 10 s
 *   BasicDemo forgotten 0    -> the same, but cache entries never expire
 */
public class BasicDemo {

    public static void main(String[] args) throws Exception {
        Connection db = Shop.connectToDatabase();
        Shop.writePriceToDatabase(db, 100);   // start every demo from the same state
        Shop.cacheDelete();

        if (args[0].equals("normal")) {
            normal(db);
        } else {
            Shop.cacheTtlSeconds = Integer.parseInt(args[1]);
            forgottenWritePath(db);
        }
        db.close();
    }

    static void normal(Connection db) throws Exception {
        read(db, "1st read (cache is empty)");
        read(db, "2nd read");
        read(db, "3rd read");
        System.out.println("-- the app changes the price to 120 (write database, then delete the cache entry)");
        Shop.updatePrice(db, 120, "delete-after");
        read(db, "read after update");
        read(db, "next read");
    }

    static void forgottenWritePath(Connection db) throws Exception {
        read(db, "app reads the price");
        System.out.println("-- a batch job / admin runs plain SQL: UPDATE products SET price = 80 (cache not touched)");
        PreparedStatement update = db.prepareStatement("UPDATE products SET price = 80 WHERE id = 1");
        update.executeUpdate();

        for (int second = 1; second <= 12; second++) {
            Thread.sleep(1000);
            int shown = Shop.getPrice(db);
            int truth = Shop.priceInDatabase(db);
            String verdict = (shown == truth) ? "ok" : "STALE";
            System.out.printf("after %2d s: customers see %d, database says %d   %s%n", second, shown, truth, verdict);
        }
        System.out.println("Seconds left before the cached price expires: " + Shop.cacheSecondsLeft()
                + "   (-1 = never, -2 = no cached price)");
    }

    static void read(Connection db, String label) throws Exception {
        boolean wasCached = Shop.cacheGet() != null;
        long start = System.nanoTime();
        int price = Shop.getPrice(db);
        double millis = (System.nanoTime() - start) / 1_000_000.0;
        System.out.printf("%-28s price=%d   %6.2f ms   from %s%n", label, price, millis, wasCached ? "CACHE" : "DATABASE");
    }
}
