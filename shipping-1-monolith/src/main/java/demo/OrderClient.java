package demo;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;

/**
 * Sends orders on a fixed schedule, even when replies are slow (an open loop, like real customers).
 * Latency is measured from when each order was DUE, so a late start counts too.
 *
 * Usage: OrderClient <orders per second> <seconds> <latency seconds> <output file>
 *   latency seconds : latency is reported for orders due in this first part of the run
 *   output file     : order ID, when it was due (ms), reply, latency (ms). A 200 or 201 means confirmed
 */
public class OrderClient {

    public static void main(String[] args) throws Exception {
        int ordersPerSecond = Integer.parseInt(args[0]);
        int orderCount = ordersPerSecond * Integer.parseInt(args[1]);
        int latencySeconds = Integer.parseInt(args[2]);
        OrderResults results = new OrderResults(Path.of(args[3]));

        ArrayList<OrderRequest> requests = new ArrayList<>();
        System.out.println("STARTED");
        long start = System.nanoTime();
        for (int i = 0; i < orderCount; i++) {
            long dueMillis = i * 1000L / ordersPerSecond;
            sleepUntil(start, dueMillis);
            OrderRequest request = new OrderRequest(i + 1, start, dueMillis, results);
            request.start();
            requests.add(request);
        }
        for (OrderRequest request : requests) {
            request.join();
        }
        results.printSummary(latencySeconds);
    }

    static void sleepUntil(long start, long dueMillis) throws InterruptedException {
        long waitMillis = dueMillis - millisSince(start);
        if (waitMillis > 0) {
            Thread.sleep(waitMillis);
        }
    }

    static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}

/** One order, sent on its own thread so a slow reply doesn't delay the next order. */
class OrderRequest extends Thread {

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static final Duration REPLY_LIMIT = Duration.ofSeconds(60);

    private final String orderId;
    private final String address;
    private final long start;
    private final long dueMillis;
    private final OrderResults results;

    OrderRequest(int number, long start, long dueMillis, OrderResults results) {
        this.orderId = String.format("order-%04d", number);
        this.address = number + " Main Street";
        this.start = start;
        this.dueMillis = dueMillis;
        this.results = results;
    }

    @Override
    public void run() {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8111/orders/" + orderId))
                .timeout(REPLY_LIMIT)
                .PUT(HttpRequest.BodyPublishers.ofString(address))
                .build();
        String reply;
        try {
            reply = String.valueOf(HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        } catch (IOException | InterruptedException e) {
            reply = "no reply (" + e.getClass().getSimpleName() + ")";
        }
        results.add(new OrderResult(orderId, dueMillis, reply, OrderClient.millisSince(start) - dueMillis));
    }
}

record OrderResult(String orderId, long dueMillis, String reply, long latencyMillis) {

    boolean confirmed() {
        return reply.equals("200") || reply.equals("201");
    }
}

/** Collects the results. Each one is written to the file as soon as it arrives. */
class OrderResults {

    private final Path file;
    private final ArrayList<OrderResult> results = new ArrayList<>();

    OrderResults(Path file) {
        this.file = file;
    }

    synchronized void add(OrderResult result) {
        results.add(result);
        String line = result.orderId() + "\t" + result.dueMillis() + "\t" + result.reply() + "\t"
                + result.latencyMillis() + "\n";
        try {
            Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new RuntimeException("couldn't save the result of " + result.orderId(), e);
        }
    }

    synchronized void printSummary(int latencySeconds) {
        int confirmed = 0;
        int unansweredAtEnd = 0;
        String exampleFailure = "none";
        ArrayList<Long> latencies = new ArrayList<>();
        for (OrderResult result : results) {
            if (result.confirmed()) {
                confirmed = confirmed + 1;
            } else {
                exampleFailure = result.orderId() + ": " + result.reply();
            }
            boolean inLatencyWindow = result.dueMillis() < latencySeconds * 1000L;
            if (inLatencyWindow && result.confirmed()) {
                latencies.add(result.latencyMillis());
            }
            if (inLatencyWindow && result.dueMillis() + result.latencyMillis() > latencySeconds * 1000L) {
                unansweredAtEnd = unansweredAtEnd + 1;
            }
        }
        System.out.println("Orders confirmed: " + confirmed + " of " + results.size());
        System.out.println("Example failure: " + exampleFailure);
        System.out.println("Unanswered " + latencySeconds + " s after the start: " + unansweredAtEnd);
        printLatencies(latencies, latencySeconds);
    }

    private static void printLatencies(ArrayList<Long> latencies, int latencySeconds) {
        if (latencies.isEmpty()) {
            return;
        }
        Collections.sort(latencies);
        long total = 0;
        for (long latency : latencies) {
            total = total + latency;
        }
        System.out.println("Latency of the " + latencies.size() + " confirmed orders due in the first "
                + latencySeconds + " s (ms): average " + total / latencies.size()
                + ", p95 " + percentile(latencies, 95) + ", p99 " + percentile(latencies, 99)
                + ", worst " + latencies.get(latencies.size() - 1));
    }

    private static long percentile(ArrayList<Long> sorted, int percent) {
        int position = (int) Math.ceil(sorted.size() * percent / 100.0);
        return sorted.get(position - 1);
    }
}
