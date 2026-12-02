package demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * Sends requests for ONE user, spread over the servers in turn (round robin),
 * exactly like a load balancer would.
 *
 *   Client 3 30 one-by-one   -> 3 servers, 30 requests, one after another
 *   Client 3 30 together     -> 3 servers, 30 requests, all at the same moment
 */
public class Client {

    static HttpClient http = HttpClient.newHttpClient();
    static String user = "user" + (System.currentTimeMillis() % 100000); // a new user every run
    static int numberOfServers;
    static int allowed = 0;
    static int rejected = 0;
    static int errors = 0;

    public static void main(String[] args) throws Exception {
        numberOfServers = Integer.parseInt(args[0]);
        int requests = Integer.parseInt(args[1]);
        boolean together = args[2].equals("together");

        System.out.println("User '" + user + "' sends " + requests + " requests ("
                + (together ? "all at the same moment" : "one after another") + ")");

        if (together) {
            RequestThread[] threads = new RequestThread[requests];
            for (int i = 0; i < requests; i++) {
                threads[i] = new RequestThread(i);
            }
            for (int i = 0; i < requests; i++) {
                threads[i].start();
            }
            for (int i = 0; i < requests; i++) {
                threads[i].join();
            }
        } else {
            for (int i = 0; i < requests; i++) {
                sendRequest(i);
            }
        }

        System.out.println();
        System.out.println("Allowed : " + allowed + "   <-- the limit is " + Server.LIMIT + " per minute");
        System.out.println("Rejected: " + rejected + "   (429 Too Many Requests)");
        System.out.println("Errors  : " + errors + "   (500, the server itself failed)");
    }

    static void sendRequest(int requestNumber) throws Exception {
        int port = 8081 + (requestNumber % numberOfServers);   // round robin: 8081, 8082, 8083, 8081, ...
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api?user=" + user)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

        System.out.printf("request %2d -> %d %s%n", requestNumber + 1, response.statusCode(), response.body());
        countResult(response.statusCode());
    }

    static synchronized void countResult(int status) {
        if (status == 200) {
            allowed = allowed + 1;
        } else if (status == 429) {
            rejected = rejected + 1;
        } else {
            errors = errors + 1;
        }
    }

    static class RequestThread extends Thread {
        int requestNumber;

        RequestThread(int requestNumber) {
            this.requestNumber = requestNumber;
        }

        @Override
        public void run() {
            try {
                sendRequest(requestNumber);
            } catch (Exception e) {
                System.out.println("request failed: " + e.getMessage());
            }
        }
    }
}
