package demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Thrown when we didn't get a shipment ID. After a timeout or a lost connection, the order may still have shipped. */
class WarehouseException extends Exception {
    WarehouseException(String message) {
        super(message);
    }
}

/** Calls the outside warehouse. */
class WarehouseClient {

    static final String URL = "http://localhost:8119/shipments?orderId=";
    static final int LIMIT_SECONDS = 5;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String keyMode;

    WarehouseClient(String keyMode) {
        this.keyMode = keyMode;
    }

    /** Asks the warehouse to ship the order, and returns the warehouse's shipment ID. */
    String createShipment(String orderId, String address, int attempt) throws WarehouseException, InterruptedException {
        HttpResponse<String> response = sendWithinLimit(buildRequest(orderId, address, attempt));
        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new WarehouseException("the warehouse replied " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }

    private HttpRequest buildRequest(String orderId, String address, int attempt) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(URL + orderId))
                .POST(HttpRequest.BodyPublishers.ofString(address));
        if (keyMode.equals("order")) {
            // The same key on every retry. "ship-" keeps it apart from other actions on the order, like a refund.
            request.header("Idempotency-Key", "ship-" + orderId);
        } else if (keyMode.equals("attempt")) {
            // A common mistake: each retry gets a new key, so the warehouse sees a new request
            request.header("Idempotency-Key", "ship-" + orderId + "-attempt-" + attempt);
        }
        return request.build();
    }

    /**
     * Limits the whole call, including the response body. HttpRequest's own timeout isn't enough:
     * Java 21 cancels it when the response headers arrive, so a stalled body could hang forever.
     */
    private HttpResponse<String> sendWithinLimit(HttpRequest request) throws WarehouseException, InterruptedException {
        CompletableFuture<HttpResponse<String>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return call.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);       // we stop waiting, but the warehouse may still create the shipment
            throw new WarehouseException("no reply within " + LIMIT_SECONDS + " s");
        } catch (ExecutionException e) {
            throw new WarehouseException("the call failed: " + e.getCause());
        }
    }
}
