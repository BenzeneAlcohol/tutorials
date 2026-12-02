package demo;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;

/**
 * The shop: one process with a checkout API and, in queue mode, the workers that ship the orders.
 *
 * Usage: App <mode> <key> <workers> <pausePoint>
 *   mode       : save-first, ship-first or queue (see CheckoutHandler)
 *   key        : none, attempt or order          (see WarehouseClient)
 *   workers    : how many workers to start. Only used in queue mode
 *   pausePoint : none, or where to stop so a script can kill the app (see PausePoint)
 */
public class App {

    static final int PORT = 8111;
    static final int CHECKOUT_THREADS = 20;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String keyMode = args[1];
        int workers = Integer.parseInt(args[2]);
        PausePoint.chosen = args[3];
        // Without this, a typo in the key setting would quietly send no key, and orders could ship twice
        requireOneOf(mode, "save-first", "ship-first", "queue");
        requireOneOf(keyMode, "none", "attempt", "order");

        // 1. Take the port first. If another copy of the app is running on this machine,
        //    this line fails before we touch any of its jobs.
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", PORT), 0);

        Database database = new Database();
        WarehouseClient warehouse = new WarehouseClient(keyMode);
        if (mode.equals("queue")) {
            // 2. Nothing else is running, so any job still marked as running was left behind by a crash
            System.out.println("Jobs recovered: " + database.recoverRunningJobs());
            // 3. Start the workers
            for (int i = 0; i < workers; i++) {
                new Worker(database, warehouse).start();
            }
        }

        // 4. Only now start handling orders. When all 20 threads are busy, new requests wait in an unlimited queue
        server.createContext("/orders/", new CheckoutHandler(mode, database, warehouse));
        server.setExecutor(Executors.newFixedThreadPool(CHECKOUT_THREADS));
        server.start();
        System.out.println("READY app, mode " + mode + ", key " + keyMode + ", " + workers + " workers");
    }

    private static void requireOneOf(String setting, String... allowed) {
        for (String option : allowed) {
            if (option.equals(setting)) {
                return;
            }
        }
        throw new IllegalArgumentException(setting + " must be one of: " + String.join(", ", allowed));
    }
}
