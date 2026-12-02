package lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.Executors;

/**
 * The web app. Terraform runs several copies of it (app-1, app-2, ...) behind nginx.
 * Everything it needs (database addresses, Redis, Kafka) comes from environment variables,
 * which Terraform sets.
 *
 *   GET  /         -> which instance answered (shows the load balancer at work)
 *   GET  /health   -> "ok"
 *   GET  /product  -> stock of product 1: from Redis if cached, otherwise from the read replica
 *   POST /buy      -> buy one: update on the primary, clear the cache, publish an event to Kafka
 */
public class App {

    static String instanceName = System.getenv("INSTANCE_NAME");
    static HikariDataSource primary;   // all writes go here
    static HikariDataSource replica;   // reads go here
    static JedisPool redis;
    static KafkaProducer<String, String> kafka;

    public static void main(String[] args) throws Exception {
        primary = createPool(System.getenv("DB_PRIMARY_URL"));
        replica = createPool(System.getenv("DB_REPLICA_URL"));
        redis = new JedisPool(System.getenv("REDIS_HOST"), Integer.parseInt(System.getenv("REDIS_PORT")));
        kafka = createKafkaProducer();

        HttpServer server = HttpServer.create(new InetSocketAddress(8000), 0);
        server.createContext("/", new HelloHandler());
        server.createContext("/health", new HealthHandler());
        server.createContext("/product", new ProductHandler());
        server.createContext("/buy", new BuyHandler());
        server.setExecutor(Executors.newFixedThreadPool(20));   // up to 20 requests at the same time
        server.start();
        System.out.println(instanceName + " listening on port 8000");
    }

    static HikariDataSource createPool(String url) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("DB_USER"));
        config.setPassword(System.getenv("DB_PASSWORD"));
        config.setMaximumPoolSize(5);
        return new HikariDataSource(config);
    }

    static KafkaProducer<String, String> createKafkaProducer() {
        Properties props = new Properties();
        props.put("bootstrap.servers", System.getenv("KAFKA_BOOTSTRAP"));
        props.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        props.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        return new KafkaProducer<>(props);
    }

    static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes();
        exchange.sendResponseHeaders(status, bytes.length);
        OutputStream out = exchange.getResponseBody();
        out.write(bytes);
        out.close();
    }

    static int readStock(Connection conn) throws SQLException {
        ResultSet result = conn.createStatement().executeQuery("SELECT stock FROM products WHERE id = 1");
        result.next();
        return result.getInt(1);
    }
}

class HelloHandler implements HttpHandler {
    public void handle(HttpExchange exchange) throws IOException {
        App.reply(exchange, 200, "Hello from " + App.instanceName + "\n");
    }
}

class HealthHandler implements HttpHandler {
    public void handle(HttpExchange exchange) throws IOException {
        App.reply(exchange, 200, "ok\n");
    }
}

class ProductHandler implements HttpHandler {
    public void handle(HttpExchange exchange) throws IOException {
        try {
            Jedis jedis = App.redis.getResource();
            String stock = jedis.get("product:1:stock");
            String source = "redis cache";
            if (stock == null) {
                // Cache miss: read from the replica, then keep the answer in Redis for 5 seconds
                Connection conn = App.replica.getConnection();
                stock = String.valueOf(App.readStock(conn));
                conn.close();
                jedis.setex("product:1:stock", 5, stock);
                source = "read replica";
            }
            jedis.close();
            App.reply(exchange, 200, "stock=" + stock + "  (from " + source + ", served by " + App.instanceName + ")\n");
        } catch (Exception e) {
            App.reply(exchange, 500, "error: " + e.getMessage() + "\n");
        }
    }
}

class BuyHandler implements HttpHandler {
    public void handle(HttpExchange exchange) throws IOException {
        try {
            Connection conn = App.primary.getConnection();
            ResultSet result = conn.createStatement().executeQuery(
                    "UPDATE products SET stock = stock - 1 WHERE id = 1 AND stock > 0 RETURNING stock");
            if (!result.next()) {
                conn.close();
                App.reply(exchange, 409, "sold out\n");
                return;
            }
            int stockLeft = result.getInt(1);
            conn.close();

            Jedis jedis = App.redis.getResource();
            jedis.del("product:1:stock");          // the cached stock is now wrong, so remove it
            jedis.close();

            String event = "order: product 1, stock left " + stockLeft + ", taken by " + App.instanceName;
            App.kafka.send(new ProducerRecord<>("orders", "product-1", event));

            App.reply(exchange, 200, "bought! stock left=" + stockLeft + "  (served by " + App.instanceName + ")\n");
        } catch (Exception e) {
            App.reply(exchange, 500, "error: " + e.getMessage() + "\n");
        }
    }
}
