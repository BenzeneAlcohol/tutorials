package demo;

import java.sql.Connection;

/**
 * Slow motion: ONE reader and ONE price change, with every step printed and timed.
 *
 *   TraceDemo delete-before warm 0    -> cache starts with the price in it; the write takes as long as one UPDATE
 *   TraceDemo delete-before warm 10   -> same, but the write's transaction does 10 ms of other work first
 *   TraceDemo delete-after  warm 0
 *   TraceDemo delete-after  cold 0    -> cache starts empty, so the reader is in the middle of its slow query
 *
 * The reader asks for the price again and again (like a busy product page).
 * After 20 ms, the writer changes the price from 100 to 101.
 */
public class TraceDemo {

    static long startNanos;

    public static void main(String[] args) throws Exception {
        String strategy = args[0];
        boolean warm = args[1].equals("warm");
        int transactionWorkMillis = Integer.parseInt(args[2]);

        Connection readerDb = Shop.connectToDatabase();
        Connection writerDb = Shop.connectToDatabase();
        Shop.writePriceToDatabase(writerDb, 100);
        Shop.priceInDatabase(readerDb);              // first query on a connection is slower; get it out of the way
        Shop.cacheDelete();
        if (warm) {
            Shop.cacheSet(100);
        }

        startNanos = System.nanoTime();
        Thread reader = new ReaderThread(readerDb);
        Thread writer = new WriterThread(writerDb, strategy, transactionWorkMillis);
        reader.start();
        writer.start();
        reader.join();
        writer.join();

        String cached = Shop.cacheGet();
        int truth = Shop.priceInDatabase(writerDb);
        System.out.println();
        System.out.println("Finally: Redis = " + cached + ", Postgres = " + truth
                + (String.valueOf(truth).equals(cached) ? "   ok" : "   STALE for the next " + Shop.cacheSecondsLeft() + " s"));
    }

    static synchronized void log(String who, String what) {
        double millis = (System.nanoTime() - startNanos) / 1_000_000.0;
        System.out.printf("%7.1f ms  %-7s %s%n", millis, who, what);
    }

    /** Asks for the price non-stop for 120 ms. Cache hits are counted, not printed one by one. */
    static class ReaderThread extends Thread {
        Connection db;
        ReaderThread(Connection db) { this.db = db; }

        @Override
        public void run() {
            try {
                int hitsInARow = 0;
                String lastHit = null;
                while (System.nanoTime() - startNanos < 120_000_000L) {
                    String cached = Shop.cacheGet();
                    if (cached != null) {
                        hitsInARow = hitsInARow + 1;
                        lastHit = cached;
                        continue;
                    }
                    if (hitsInARow > 0) {
                        log("reader", hitsInARow + " cache hits, all returned price " + lastHit);
                        hitsInARow = 0;
                    }
                    log("reader", "GET -> cache MISS");
                    log("reader", "SELECT price ... (slow query starts)");
                    int price = Shop.readPriceFromDatabase(db);
                    log("reader", "SELECT finished, Postgres returned " + price);
                    Shop.cacheSet(price);
                    log("reader", "SET cache = " + price);
                }
                if (hitsInARow > 0) {
                    log("reader", hitsInARow + " cache hits, all returned price " + lastHit);
                }
            } catch (Exception e) {
                System.out.println("reader failed: " + e.getMessage());
            }
        }
    }

    /** Waits 20 ms, then changes the price to 101 using the chosen strategy. */
    static class WriterThread extends Thread {
        Connection db;
        String strategy;
        int transactionWorkMillis;
        WriterThread(Connection db, String strategy, int transactionWorkMillis) {
            this.db = db;
            this.strategy = strategy;
            this.transactionWorkMillis = transactionWorkMillis;
        }

        @Override
        public void run() {
            try {
                Thread.sleep(20);
                if (strategy.equals("delete-before")) {
                    Shop.cacheDelete();
                    log("writer", "DEL cache");
                    if (transactionWorkMillis > 0) {
                        // Real write transactions do more than one UPDATE: validation, other queries, an audit row...
                        // Until the COMMIT, everyone else still sees the old price.
                        log("writer", "transaction busy for " + transactionWorkMillis + " ms (other queries), not committed yet");
                        Thread.sleep(transactionWorkMillis);
                    }
                    Shop.writePriceToDatabase(db, 101);
                    log("writer", "UPDATE price = 101, committed");
                } else {
                    Shop.writePriceToDatabase(db, 101);
                    log("writer", "UPDATE price = 101, committed");
                    Shop.cacheDelete();
                    log("writer", "DEL cache");
                }
            } catch (Exception e) {
                System.out.println("writer failed: " + e.getMessage());
            }
        }
    }
}
