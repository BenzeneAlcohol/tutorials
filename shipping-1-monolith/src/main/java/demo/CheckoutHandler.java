package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * PUT /orders/{id}, with the address as the body. The client chooses the ID, so it can repeat the request.
 *
 *   save-first : save the order, then call the warehouse     (a crash in between: the order never ships)
 *   ship-first : call the warehouse, then save the order     (a crash in between: a shipment without an order)
 *   queue      : save the order and a job together, and let a worker call the warehouse
 *
 * Replies: 201 saved, 200 already saved, 409 that ID has a different address,
 *          400 the ID isn't allowed, 405 not a PUT (neither saves anything),
 *          500 unknown: the order may have been saved, so the client should retry with the same ID.
 * Only queue mode handles those retries safely.
 */
class CheckoutHandler implements HttpHandler {

    /**
     * The ID goes into the warehouse's URL and the idempotency key, so it must be safe in both.
     * Otherwise its job would stop the app, and stop it again after every restart.
     */
    static final String ALLOWED_ORDER_ID = "[A-Za-z0-9-]{1,64}";

    private final String mode;
    private final Database database;
    private final WarehouseClient warehouse;

    CheckoutHandler(String mode, Database database, WarehouseClient warehouse) {
        this.mode = mode;
        this.database = database;
        this.warehouse = warehouse;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        int status;
        try {
            status = handleRequest(exchange);
        } catch (Exception e) {
            System.out.println(exchange.getRequestURI() + " failed: " + e);
            status = 500;
        }
        exchange.sendResponseHeaders(status, -1);      // -1: no body
        exchange.close();
    }

    private int handleRequest(HttpExchange exchange) throws Exception {
        if (!exchange.getRequestMethod().equals("PUT")) {
            return 405;
        }
        String orderId = exchange.getRequestURI().getPath().substring("/orders/".length());
        if (!orderId.matches(ALLOWED_ORDER_ID)) {
            return 400;
        }
        String address = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return checkout(orderId, address);
    }

    private int checkout(String orderId, String address) throws Exception {
        if (mode.equals("save-first")) {
            return saveThenShip(orderId, address);
        }
        if (mode.equals("ship-first")) {
            return shipThenSave(orderId, address);
        }
        SavedOrder saved = database.saveOrderAndJob(orderId, address);
        PausePoint.reach("before-reply", orderId);
        return statusFor(saved);
    }

    private int saveThenShip(String orderId, String address) throws Exception {
        SavedOrder saved = database.saveOrder(orderId, address);
        if (saved != SavedOrder.NEW) {
            return statusFor(saved);
        }
        PausePoint.reach("between-steps", orderId);
        String shipmentId = warehouse.createShipment(orderId, address, 1);
        database.saveShipment(shipmentId, orderId);
        return 201;
    }

    private int shipThenSave(String orderId, String address) throws Exception {
        String shipmentId = warehouse.createShipment(orderId, address, 1);
        PausePoint.reach("between-steps", orderId);
        return statusFor(database.saveOrderAndShipment(orderId, address, shipmentId));
    }

    private static int statusFor(SavedOrder saved) {
        return switch (saved) {
            case NEW -> 201;
            case ALREADY_SAVED -> 200;
            case DIFFERENT_ADDRESS -> 409;
        };
    }
}
