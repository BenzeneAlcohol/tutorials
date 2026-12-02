package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.concurrent.Executors;

/**
 * One app server with a rate limiter: each user may make LIMIT requests per minute.
 *
 *   java demo.Server 8081 memory       -> counter in this server's memory (a HashMap)
 *   java demo.Server 8081 redis-naive  -> counter in Redis, read it, check it, write it back
 *   java demo.Server 8081 redis        -> counter in Redis, increased in ONE atomic step (INCR)
 *
 * Endpoint: GET /api?user=alice
 *   200 = allowed, 429 = too many requests
 */
public class Server {

    static final int LIMIT = 10;              // 10 requests...
    static final int WINDOW_SECONDS = 60;     // ...per minute
    static final boolean FAIL_OPEN = true;    // what to do when Redis is down: true = allow, false = reject

    static int port;
    static String mode;
    static HashMap<String, Integer> memoryCounters = new HashMap<>();
    static JedisPool redis = new JedisPool("localhost", 6380);

    public static void main(String[] args) throws Exception {
        port = Integer.parseInt(args[0]);
        mode = args[1];

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api", new ApiHandler());
        server.setExecutor(Executors.newFixedThreadPool(20)); // handle 20 requests at the same time, like a real server
        server.start();
        System.out.println("Server on port " + port + ", rate limiter mode: " + mode);
    }

    /** Runs for every request to /api. */
    static class ApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) {
            checkLimit(exchange);
        }
    }

    static void checkLimit(HttpExchange exchange) {
        try {
            String user = exchange.getRequestURI().getQuery().replace("user=", "");

            // Fixed window: one counter per user per minute, e.g. "ratelimit:alice:29012345".
            // When the next minute starts, the key changes, so the count starts again at 0.
            long currentMinute = System.currentTimeMillis() / 1000 / WINDOW_SECONDS;
            String key = "ratelimit:" + user + ":" + currentMinute;

            int count;
            if (mode.equals("memory")) {
                count = countInMemory(key);
            } else if (mode.equals("redis-naive")) {
                count = countInRedisNaive(key);
            } else {
                count = countInRedisAtomic(key);
            }

            if (count <= LIMIT) {
                reply(exchange, 200, "allowed   server=" + port + "  count=" + count + "/" + LIMIT);
            } else {
                reply(exchange, 429, "REJECTED  server=" + port + "  count=" + count + "/" + LIMIT);
            }
        } catch (Exception e) {
            reply(exchange, 500, "error: " + e.getMessage());
        }
    }

    /** Counter lives in THIS server's memory. Other servers have their own HashMap and never see it. */
    static synchronized int countInMemory(String key) {
        Integer count = memoryCounters.get(key);
        if (count == null) {
            count = 0;
        }
        count = count + 1;
        memoryCounters.put(key, count);
        return count;
    }

    /** Shared counter, but three separate steps: two servers can read the same value at the same time. */
    static int countInRedisNaive(String key) {
        Jedis jedis = redis.getResource();
        try {
            String value = jedis.get(key);                      // step 1: read
            int count = 0;
            if (value != null) {
                count = Integer.parseInt(value);
            }
            count = count + 1;                                  // step 2: add one (in our memory)
            jedis.setex(key, WINDOW_SECONDS, String.valueOf(count)); // step 3: write back
            return count;
        } finally {
            jedis.close();
        }
    }

    /** Shared counter, increased by Redis itself in one step. No two requests can get the same number. */
    static int countInRedisAtomic(String key) {
        Jedis jedis = null;
        try {
            jedis = redis.getResource();           // connecting is INSIDE the try: if Redis is down, this line fails
            long count = jedis.incr(key);          // read + add one + write, as ONE atomic command
            if (count == 1) {
                jedis.expire(key, WINDOW_SECONDS); // first request of this minute: delete the key later
            }
            return (int) count;
        } catch (Exception redisIsDown) {
            if (FAIL_OPEN) {
                // Let the request through. The site stays up, but nobody is rate limited until Redis is back.
                System.out.println("Redis unreachable -> FAIL OPEN, allowing request");
                return 0;
            } else {
                // Reject the request. Nobody can abuse the API, but the API is down for everyone.
                System.out.println("Redis unreachable -> FAIL CLOSED, rejecting request");
                return LIMIT + 1;
            }
        } finally {
            if (jedis != null) {
                jedis.close();
            }
        }
    }

    static void reply(HttpExchange exchange, int status, String body) {
        try {
            byte[] bytes = body.getBytes();
            exchange.sendResponseHeaders(status, bytes.length);
            OutputStream out = exchange.getResponseBody();
            out.write(bytes);
            out.close();
        } catch (Exception ignored) {
            // client went away; nothing to do
        }
    }
}
