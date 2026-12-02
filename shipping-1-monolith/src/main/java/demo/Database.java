package demo;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** What happened when we tried to save an order. */
enum SavedOrder {
    NEW, ALREADY_SAVED, DIFFERENT_ADDRESS
}

/**
 * All of the app's SQL. Each method borrows a connection and gives it back before it returns,
 * so nothing holds one during a warehouse call. If a transaction isn't committed,
 * HikariCP rolls it back when the connection is closed.
 */
class Database {

    static final int POOL_SIZE = 10;

    private final HikariDataSource pool;

    Database() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://localhost:5442/demo");
        config.setUsername("demo");
        config.setPassword("demo");
        config.setMaximumPoolSize(POOL_SIZE);
        pool = new HikariDataSource(config);
    }

    /** Only safe while no other copy of the app is running: it takes back every running job. */
    int recoverRunningJobs() throws SQLException {
        try (Connection connection = pool.getConnection()) {
            return update(connection, "UPDATE jobs SET status = 'waiting' WHERE status = 'running'");
        }
    }

    // ---------------------------------------------------------------- checkout

    /** queue: the order and its job are saved together, or not at all. */
    SavedOrder saveOrderAndJob(String orderId, String address) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            SavedOrder saved = insertOrder(connection, orderId, address);
            if (saved == SavedOrder.NEW) {
                update(connection, "INSERT INTO jobs (order_id) VALUES (?)", orderId);
            }
            PausePoint.reach("before-commit", orderId);
            connection.commit();
            return saved;
        }
    }

    /** save-first, step 1. */
    SavedOrder saveOrder(String orderId, String address) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            return insertOrder(connection, orderId, address);
        }
    }

    /** save-first, step 3. */
    void saveShipment(String shipmentId, String orderId) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            insertShipment(connection, shipmentId, orderId);
        }
    }

    /** ship-first, step 2. */
    SavedOrder saveOrderAndShipment(String orderId, String address, String shipmentId) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            SavedOrder saved = insertOrder(connection, orderId, address);
            insertShipment(connection, shipmentId, orderId);
            connection.commit();
            return saved;
        }
    }

    private static SavedOrder insertOrder(Connection connection, String orderId, String address) throws SQLException {
        int added = update(connection,
                "INSERT INTO orders (id, address) VALUES (?, ?) ON CONFLICT (id) DO NOTHING", orderId, address);
        if (added == 1) {
            return SavedOrder.NEW;
        }
        // A separate statement, so it can see an order that another request has only just committed
        try (PreparedStatement select = connection.prepareStatement("SELECT address FROM orders WHERE id = ?")) {
            select.setString(1, orderId);
            ResultSet existing = select.executeQuery();
            existing.next();
            return existing.getString("address").equals(address)
                    ? SavedOrder.ALREADY_SAVED : SavedOrder.DIFFERENT_ADDRESS;
        }
    }

    // ---------------------------------------------------------------- workers

    /**
     * Claims the oldest waiting job, or returns null if there isn't one. It's one statement in autocommit,
     * so the claim and the new attempt number are saved before the warehouse is called.
     * MATERIALIZED makes sure the LIMIT 1 part runs only once, so only one job can be claimed.
     */
    Job claimJob() throws SQLException {
        String claim = """
                WITH next_job AS MATERIALIZED (
                    SELECT id, order_id FROM jobs
                    WHERE status = 'waiting'
                    ORDER BY id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE jobs
                SET status = 'running', attempt = attempt + 1
                FROM next_job JOIN orders ON orders.id = next_job.order_id
                WHERE jobs.id = next_job.id
                RETURNING jobs.id, jobs.order_id, orders.address, jobs.attempt
                """;
        try (Connection connection = pool.getConnection();
             PreparedStatement statement = connection.prepareStatement(claim)) {
            ResultSet job = statement.executeQuery();
            if (!job.next()) {
                return null;
            }
            return new Job(job.getLong("id"), job.getString("order_id"), job.getString("address"), job.getInt("attempt"));
        }
    }

    /**
     * Saves the shipment ID and finishes the job together. It only checks the job's ID,
     * which is only safe while no other worker can have taken the same job.
     */
    void finishJob(Job job, String shipmentId) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            insertShipment(connection, shipmentId, job.orderId());
            PausePoint.reach("mid-save", job.orderId());
            update(connection, "UPDATE jobs SET status = 'done' WHERE id = ?", job.id());
            connection.commit();
        }
    }

    void putJobBack(Job job) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            update(connection, "UPDATE jobs SET status = 'waiting' WHERE id = ?", job.id());
        }
    }

    // ---------------------------------------------------------------- shared

    /** The same ID again changes nothing. A different ID for the same order adds a row, so we can see the duplicate. */
    private static void insertShipment(Connection connection, String shipmentId, String orderId) throws SQLException {
        update(connection, "INSERT INTO shipments (shipment_id, order_id) VALUES (?, ?)"
                + " ON CONFLICT (shipment_id) DO NOTHING", shipmentId, orderId);
    }

    private static int update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            return statement.executeUpdate();
        }
    }
}
