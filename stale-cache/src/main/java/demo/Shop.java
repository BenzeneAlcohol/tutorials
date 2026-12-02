package demo;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Random;

/**
 * The application code: reading and changing the price of product 1.
 * Postgres is the source of truth. Redis is a cache in front of it ("cache-aside").
 */
public class Shop {

    static final String CACHE_KEY = "product:1:price";
    static int cacheTtlSeconds = 60;                 // how long a cached price lives; 0 = forever
    static JedisPool redis = new JedisPool(poolWithConnections(20), "localhost", 6381);
    static Random random = new Random();
    static int databaseReads = 0;                    // how many times the slow query ran (for the demos)

    /** Jedis' default pool has only 8 connections. Give every demo thread its own, so nobody waits for Redis. */
    static JedisPoolConfig poolWithConnections(int count) {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(count);
        return config;
    }

    static Connection connectToDatabase() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://localhost:5436/demo", "demo", "demo");
    }

    // ------------------------------------------------------------------ READ

    /** Cache-aside read: try Redis first; on a miss, read Postgres and put the result in Redis. */
    static int getPrice(Connection db) throws SQLException {
        String cached = cacheGet();
        if (cached != null) {
            return Integer.parseInt(cached);     // cache hit: fast, no database
        }

        int price = readPriceFromDatabase(db);   // cache miss: slow query (50 ms)

        // Put it in the cache for the next request.
        // DANGER: this price was read 50 ms ago. It may already be out of date.
        cacheSet(price);
        return price;
    }

    /** Pretend this is the heavy query (joins, aggregations) that we cache to avoid. pg_sleep makes it take 50 ms. */
    static int readPriceFromDatabase(Connection db) throws SQLException {
        countDatabaseRead();
        PreparedStatement query = db.prepareStatement("SELECT price, pg_sleep(0.05) FROM products WHERE id = 1");
        ResultSet row = query.executeQuery();
        row.next();
        int price = row.getInt("price");
        query.close();
        return price;
    }

    static synchronized void countDatabaseRead() {
        databaseReads = databaseReads + 1;
    }

    // ------------------------------------------------------------------ WRITE

    /**
     * Change the price. The strategy decides what happens to the cache:
     *   update-cache   : write the database, then write the new price into the cache
     *   write-through  : the same steps as update-cache; the demo also turns off the TTL, so readers
     *                    always find the price in the cache and never go to the database
     *   delete-before  : delete the cache entry, then write the database
     *   delete-after   : write the database, then delete the cache entry       (the usual advice)
     *   delete-twice   : like delete-after, then delete AGAIN a moment later   ("delayed double delete")
     */
    static void updatePrice(Connection db, int newPrice, String strategy) throws Exception {
        if (strategy.equals("update-cache") || strategy.equals("write-through")) {
            writePriceToDatabase(db, newPrice);
            smallDelay();
            cacheSet(newPrice);

        } else if (strategy.equals("delete-before")) {
            cacheDelete();
            smallDelay();
            writePriceToDatabase(db, newPrice);

        } else if (strategy.equals("delete-after")) {
            writePriceToDatabase(db, newPrice);
            smallDelay();
            cacheDelete();

        } else if (strategy.equals("delete-twice")) {
            writePriceToDatabase(db, newPrice);
            smallDelay();
            cacheDelete();
            // A slow reader may have read the OLD price just before our write, and may put it back
            // into the cache after our delete. Wait longer than the slowest read, then delete again.
            // (In a real app this second delete runs in the background, not in the request.)
            Thread.sleep(100);
            cacheDelete();
        }
    }

    static void writePriceToDatabase(Connection db, int newPrice) throws SQLException {
        PreparedStatement update = db.prepareStatement("UPDATE products SET price = ? WHERE id = 1");
        update.setInt(1, newPrice);
        update.executeUpdate();
        update.close();
    }

    /**
     * In real systems there is always some time between the two steps of a write:
     * a network round trip to Redis, a GC pause, other work in the same request.
     * Here: a random 0–20 ms, the same for every strategy.
     */
    static void smallDelay() throws InterruptedException {
        Thread.sleep(random.nextInt(21));
    }

    // ------------------------------------------------------------------ REDIS
    // Each method borrows a Redis connection for ONE command and gives it back right away.
    // (Holding it during the slow database query would make other requests wait for a free one.)

    static String cacheGet() {
        Jedis cache = redis.getResource();
        try {
            return cache.get(CACHE_KEY);
        } finally {
            cache.close();
        }
    }

    static void cacheSet(int price) {
        Jedis cache = redis.getResource();
        try {
            if (cacheTtlSeconds > 0) {
                cache.setex(CACHE_KEY, cacheTtlSeconds, String.valueOf(price));
            } else {
                cache.set(CACHE_KEY, String.valueOf(price));   // no expiry: stays until someone deletes it
            }
        } finally {
            cache.close();
        }
    }

    static void cacheDelete() {
        Jedis cache = redis.getResource();
        try {
            cache.del(CACHE_KEY);
        } finally {
            cache.close();
        }
    }

    static long cacheSecondsLeft() {
        Jedis cache = redis.getResource();
        try {
            return cache.ttl(CACHE_KEY);
        } finally {
            cache.close();
        }
    }

    /** Read the database directly, without pg_sleep (used only to check results). */
    static int priceInDatabase(Connection db) throws SQLException {
        PreparedStatement query = db.prepareStatement("SELECT price FROM products WHERE id = 1");
        ResultSet row = query.executeQuery();
        row.next();
        int price = row.getInt(1);
        query.close();
        return price;
    }
}
