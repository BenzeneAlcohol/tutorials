package demo;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Random;

/**
 * Busy traffic on ONE product: 10 readers and 2 writers at the same time.
 * (In production these would be requests on different servers; threads behave the same,
 *  because the race is between Postgres and Redis, which every server shares.)
 *
 *   RaceDemo update-cache
 *   RaceDemo write-through    (same writes as update-cache, but the cached price never expires)
 *   RaceDemo delete-before
 *   RaceDemo delete-after
 *   RaceDemo delete-twice
 *
 * Each ROUND starts with the correct price (100) in Postgres AND in the cache.
 * Then 300 ms of reads + writes. Then the writes stop, but customers keep reading for
 * another 200 ms (like real traffic). Then we compare the cache with the database.
 * At the end we also print how fast the reads and writes were.
 */
public class RaceDemo {

    static final int ROUNDS = 20;
    static final int READERS = 10;
    static final int WRITERS = 2;
    static final int ROUND_MILLIS = 300;

    static String strategy;
    // volatile: every thread sees the change immediately when we flip it
    static volatile boolean readersRunning;
    static volatile boolean writersRunning;
    static int nextPrice = 100;

    // measurements from all rounds
    static ArrayList<Double> allReadTimes = new ArrayList<>();
    static ArrayList<Double> allWriteTimes = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        strategy = args[0];
        if (strategy.equals("write-through")) {
            Shop.cacheTtlSeconds = 0;     // the cache is where reads come from, so entries never expire
        }
        Connection checker = Shop.connectToDatabase();
        int staleRounds = 0;

        System.out.println("Write strategy: " + strategy);
        for (int round = 1; round <= ROUNDS; round++) {
            Shop.writePriceToDatabase(checker, 100);
            Shop.cacheSet(100);           // start in the normal state: the right price is already cached

            // start the traffic
            readersRunning = true;
            writersRunning = true;
            Thread[] threads = new Thread[READERS + WRITERS];
            for (int i = 0; i < READERS; i++) {
                threads[i] = new Reader();
            }
            for (int i = 0; i < WRITERS; i++) {
                threads[READERS + i] = new Writer();
            }
            for (int i = 0; i < threads.length; i++) {
                threads[i].start();
            }

            // let it run; then stop the writers, but keep the readers going a bit longer
            Thread.sleep(ROUND_MILLIS);
            writersRunning = false;
            for (int i = READERS; i < threads.length; i++) {
                threads[i].join();
            }
            Thread.sleep(200);
            readersRunning = false;
            for (int i = 0; i < READERS; i++) {
                threads[i].join();
            }

            // everything is quiet now: does the cache agree with the database?
            String cached = Shop.cacheGet();
            int truth = Shop.priceInDatabase(checker);
            if (cached != null && Integer.parseInt(cached) != truth) {
                staleRounds = staleRounds + 1;
                long secondsLeft = Shop.cacheSecondsLeft();
                String howLong = (secondsLeft == -1) ? "FOREVER (no TTL)" : "for the next " + secondsLeft + " s";
                System.out.printf("round %2d: STALE  cache=%s  database=%d  (wrong %s)%n", round, cached, truth, howLong);
            } else {
                System.out.printf("round %2d: ok     cache=%s  database=%d%n", round, cached, truth);
            }
        }

        System.out.println();
        System.out.println("Rounds that ended with a STALE cache: " + staleRounds + " of " + ROUNDS);
        System.out.println();
        int reads = allReadTimes.size();
        int writes = allWriteTimes.size();
        double readSeconds = ROUNDS * (ROUND_MILLIS + 200) / 1000.0;   // how long readers were running in total
        System.out.printf("Reads : %d  (%.0f per second),  of which went to the database: %d (%.2f%%)%n",
                reads, reads / readSeconds, Shop.databaseReads, 100.0 * Shop.databaseReads / reads);
        System.out.printf("        read time  avg %.2f ms   p99 %.2f ms   reads slower than 10 ms: %d%n",
                average(allReadTimes), percentile(allReadTimes, 99), countSlowerThan(allReadTimes, 10));
        System.out.printf("Writes: %d,  database queries caused per price change: %.1f%n",
                writes, (double) Shop.databaseReads / writes);
        System.out.printf("        write time avg %.2f ms%n", average(allWriteTimes));
        checker.close();
    }

    static synchronized int newPrice() {
        nextPrice = nextPrice + 1;
        return nextPrice;
    }

    static synchronized void addResults(ArrayList<Double> readTimes, ArrayList<Double> writeTimes) {
        allReadTimes.addAll(readTimes);
        allWriteTimes.addAll(writeTimes);
    }

    /** A customer looking at the product page, again and again. */
    static class Reader extends Thread {
        @Override
        public void run() {
            try {
                Connection db = Shop.connectToDatabase();
                ArrayList<Double> readTimes = new ArrayList<>();
                while (readersRunning) {
                    long start = System.nanoTime();
                    Shop.getPrice(db);
                    readTimes.add((System.nanoTime() - start) / 1_000_000.0);
                }
                db.close();
                addResults(readTimes, new ArrayList<Double>());
            } catch (Exception e) {
                System.out.println("reader failed: " + e.getMessage());
            }
        }
    }

    /** An admin (or a pricing job) changing the price every few milliseconds. */
    static class Writer extends Thread {
        @Override
        public void run() {
            try {
                Connection db = Shop.connectToDatabase();
                Random random = new Random();
                ArrayList<Double> writeTimes = new ArrayList<>();
                while (writersRunning) {
                    long start = System.nanoTime();
                    Shop.updatePrice(db, newPrice(), strategy);
                    writeTimes.add((System.nanoTime() - start) / 1_000_000.0);
                    Thread.sleep(5 + random.nextInt(25));            // 5–30 ms between price changes
                }
                db.close();
                addResults(new ArrayList<Double>(), writeTimes);
            } catch (Exception e) {
                System.out.println("writer failed: " + e.getMessage());
            }
        }
    }

    static double average(ArrayList<Double> times) {
        double total = 0;
        for (double t : times) {
            total = total + t;
        }
        return total / times.size();
    }

    static int countSlowerThan(ArrayList<Double> times, double millis) {
        int count = 0;
        for (double t : times) {
            if (t > millis) {
                count = count + 1;
            }
        }
        return count;
    }

    static double percentile(ArrayList<Double> times, int percent) {
        ArrayList<Double> sorted = new ArrayList<>(times);
        Collections.sort(sorted);
        return sorted.get((int) (sorted.size() * percent / 100.0));
    }
}
