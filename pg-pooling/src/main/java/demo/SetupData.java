package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Fills the database with test data: a "products" table with 100,000 rows.
 * Run this once before running Monolith.
 */
public class SetupData {

    public static void main(String[] args) throws Exception {
        Connection conn = DriverManager.getConnection(Monolith.URL, Monolith.USER, Monolith.PASSWORD);
        Statement statement = conn.createStatement();

        System.out.println("Creating table 'products'...");
        statement.execute("DROP TABLE IF EXISTS products");
        statement.execute("CREATE TABLE products ("
                + " id       SERIAL PRIMARY KEY,"
                + " name     TEXT,"
                + " category TEXT,"
                + " price    NUMERIC(10, 2)"
                + ")");

        System.out.println("Inserting 100,000 products in 50 categories...");
        // generate_series(1, 100000) is a Postgres function that produces the numbers 1..100000,
        // so this single statement inserts 100,000 rows.
        statement.execute("INSERT INTO products (name, category, price)"
                + " SELECT 'Product ' || n,"
                + "        'category-' || (n % 50),"
                + "        round((random() * 1000)::numeric, 2)"
                + " FROM generate_series(1, 100000) AS n");

        System.out.println("Creating an index on 'category' (so lookups by category are fast)...");
        statement.execute("CREATE INDEX products_category_idx ON products (category)");
        statement.execute("ANALYZE products");

        ResultSet result = statement.executeQuery("SELECT count(*) FROM products");
        result.next();
        System.out.println("Done. Table 'products' now has " + result.getInt(1) + " rows.");

        conn.close();
    }
}
