package demo;

import com.zaxxer.hikari.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * STEP 3 — Distributed: N app replicas (think: 6 pods behind a load balancer).
 * Each replica has its OWN HikariCP pool; pools don't know about each other.
 * Replicas boot one after another (like a rolling deploy / autoscaler adding pods),
 * and each pool opens its 5 connections at startup, as HikariCP does by default.
 * (They live in one JVM here for convenience — to Postgres it's identical to
 *  6 separate JVMs, because each HikariDataSource owns its own sockets.)
 *
 *   direct  : 6 replicas x 5 conns = 30 real conns  -> exceeds max_connections=20
 *   bouncer : 6 replicas x 5 conns = 30 conns to PgBouncer, which multiplexes
 *             them onto <=10 real Postgres connections
 */
public class Distributed {
    static final int REPLICAS = 6, POOL_PER_REPLICA = 5, REQUESTS_PER_REPLICA = 30;

    public static void main(String[] args) throws Exception {
        boolean viaBouncer = args.length > 0 && args[0].equals("bouncer");
        String url = viaBouncer ? Db.BOUNCER_URL : Db.DIRECT_URL;

        try (Db.Watcher watcher = new Db.Watcher()) {
            List<HikariDataSource> pools = new ArrayList<>();
            for (int r = 0; r < REPLICAS; r++) {
                HikariConfig cfg = new HikariConfig();
                cfg.setPoolName("replica-" + r);
                cfg.setJdbcUrl(url);
                cfg.setUsername(Db.USER);
                cfg.setPassword(Db.PASS);
                cfg.setMaximumPoolSize(POOL_PER_REPLICA);
                cfg.setConnectionTimeout(3_000);
                cfg.setInitializationFailTimeout(-1); // start even if DB refuses us (so we can watch it fail)
                pools.add(new HikariDataSource(cfg));
                Thread.sleep(500);                    // next pod boots a bit later
            }

            long t0 = System.nanoTime();
            List<Thread> replicas = new ArrayList<>();
            List<String> report = Collections.synchronizedList(new ArrayList<>());
            for (int r = 0; r < REPLICAS; r++) {
                HikariDataSource ds = pools.get(r);
                int id = r;
                replicas.add(Thread.ofPlatform().start(() -> report.add(runReplica(id, ds))));
            }
            for (Thread t : replicas) t.join();
            double secs = (System.nanoTime() - t0) / 1e9;

            report.stream().sorted().forEach(System.out::println);
            System.out.printf("mode=%s  time=%.2fs  app-side conns=%d  peak REAL postgres conns=%d%n",
                    viaBouncer ? "bouncer" : "direct", secs, REPLICAS * POOL_PER_REPLICA, watcher.peak());
            pools.forEach(HikariDataSource::close);
        }
    }

    /** One replica: 10 concurrent request threads sharing that replica's pool. */
    static String runReplica(int id, HikariDataSource ds) {
        AtomicInteger ok = new AtomicInteger(), failed = new AtomicInteger();
        Set<String> errs = ConcurrentHashMap.newKeySet();
        ExecutorService workers = Executors.newFixedThreadPool(10);
        for (int i = 0; i < REQUESTS_PER_REPLICA; i++) {
            workers.submit(() -> {
                try (Connection c = ds.getConnection()) {
                    Db.handleRequest(c);
                    ok.incrementAndGet();
                } catch (SQLException e) {
                    failed.incrementAndGet();
                    String root = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
                    errs.add(root.split("\n")[0]);
                }
            });
        }
        workers.shutdown();
        try { workers.awaitTermination(5, TimeUnit.MINUTES); } catch (InterruptedException ignored) { }
        return String.format("  replica-%d  ok=%3d  failed=%3d %s", id, ok.get(), failed.get(),
                errs.isEmpty() ? "" : errs);
    }
}
