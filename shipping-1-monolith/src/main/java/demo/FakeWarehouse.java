package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.concurrent.Executors;

/**
 * Stands in for an outside warehouse company. It runs as its own process and keeps its own records,
 * so the app can't grade its own work.
 *
 * requests.txt  : one line for each request, written when it arrives
 * shipments.txt : one line for each shipment. Writing the line IS creating the shipment.
 *
 * Usage: FakeWarehouse <folder for the two files>
 */
public class FakeWarehouse {

    static final int PORT = 8119;

    public static void main(String[] args) throws Exception {
        WarehouseRecords records = new WarehouseRecords(Path.of(args[0]));

        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", PORT), 0);
        server.createContext("/shipments", new ShipmentHandler(records));
        server.createContext("/test/", new WarehouseTestHandler(records));
        // A thread for each request, so slow requests don't make the other requests queue
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("READY warehouse on port " + PORT);
    }

    static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}

/** A shipment the warehouse has created, and the details it was created with. */
record Shipment(String shipmentId, String orderId, String address) {
}

/** An HTTP status and the text to send with it. */
record WarehouseReply(int status, String text) {
}

/** Everything the warehouse knows. Methods that change records are synchronized, so they run one at a time. */
class WarehouseRecords {

    volatile long delayMillis = 100;

    private final Path requestsFile;
    private final Path shipmentsFile;
    private final HashMap<String, Shipment> shipmentsByKey = new HashMap<>();
    private int requestCount = 0;
    private int shipmentCount = 0;
    private int activeRequests = 0;

    WarehouseRecords(Path folder) throws IOException {
        requestsFile = Files.createFile(folder.resolve("requests.txt"));     // fails if the file already exists
        shipmentsFile = Files.createFile(folder.resolve("shipments.txt"));
    }

    /** Writes the request down as soon as it arrives, whatever happens to it later. */
    synchronized int requestArrived(String orderId, String key) throws IOException {
        requestCount = requestCount + 1;
        activeRequests = activeRequests + 1;
        addLine(requestsFile, requestCount + "\t" + Instant.now() + "\t" + orderId + "\t" + key);
        return requestCount;
    }

    synchronized void requestFinished() {
        activeRequests = activeRequests - 1;
    }

    synchronized int activeRequests() {
        return activeRequests;
    }

    /**
     * Looks up the key and creates the shipment as one step. Two requests with the same key
     * can't both find it missing, even if they arrive together.
     */
    synchronized WarehouseReply findOrCreateShipment(int requestNumber, String orderId, String address, String key)
            throws IOException {
        Shipment original = shipmentsByKey.get(key);
        if (original == null) {
            Shipment created = createShipment(requestNumber, orderId, address, key);
            return new WarehouseReply(201, created.shipmentId());
        }
        if (original.orderId().equals(orderId) && original.address().equals(address)) {
            return new WarehouseReply(200, original.shipmentId());
        }
        return new WarehouseReply(422, "this key was already used with different details");
    }

    private Shipment createShipment(int requestNumber, String orderId, String address, String key) throws IOException {
        shipmentCount = shipmentCount + 1;
        Shipment shipment = new Shipment(String.format("SHP-%04d", shipmentCount), orderId, address);
        // Written before the reply is sent: from here on, the shipment exists whether or not the app finds out
        addLine(shipmentsFile, shipment.shipmentId() + "\t" + orderId + "\t" + key + "\t" + requestNumber
                + "\t" + Instant.now());
        if (!key.equals(ShipmentHandler.NO_KEY)) {
            shipmentsByKey.put(key, shipment);
        }
        return shipment;
    }

    private static void addLine(Path file, String line) throws IOException {
        Files.writeString(file, line + "\n", StandardOpenOption.APPEND);
    }
}

/** POST /shipments?orderId=order-0001, with the address as the body and an optional Idempotency-Key header. */
class ShipmentHandler implements HttpHandler {

    static final String NO_KEY = "none";

    private final WarehouseRecords records;

    ShipmentHandler(WarehouseRecords records) {
        this.records = records;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String orderId = exchange.getRequestURI().getQuery().substring("orderId=".length());
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null) {
            key = NO_KEY;
        }
        int requestNumber = records.requestArrived(orderId, key);
        try {
            String address = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Thread.sleep(records.delayMillis);
            WarehouseReply reply = records.findOrCreateShipment(requestNumber, orderId, address, key);
            FakeWarehouse.reply(exchange, reply.status(), reply.text());
        } catch (InterruptedException e) {
            throw new IOException(e);
        } finally {
            records.requestFinished();
        }
    }
}

/** Only for the tests: PUT /test/delay?millis=3000 changes the delay, GET /test/active counts requests still running. */
class WarehouseTestHandler implements HttpHandler {

    private final WarehouseRecords records;

    WarehouseTestHandler(WarehouseRecords records) {
        this.records = records;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (exchange.getRequestURI().getPath().equals("/test/active")) {
            FakeWarehouse.reply(exchange, 200, String.valueOf(records.activeRequests()));
            return;
        }
        records.delayMillis = Long.parseLong(exchange.getRequestURI().getQuery().substring("millis=".length()));
        System.out.println("The delay is now " + records.delayMillis + " ms");
        FakeWarehouse.reply(exchange, 200, "ok");
    }
}
