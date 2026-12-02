package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * Prepares the database before each run: 5 customers, no invoices sent yet, the job lock free.
 * Usage: ResetData <mode>
 */
public class ResetData {

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Connection conn = DriverManager.getConnection(InvoiceServer.URL, InvoiceServer.USER, InvoiceServer.PASSWORD);
        Statement statement = conn.createStatement();

        statement.execute("DROP TABLE IF EXISTS customers, invoices_sent, job_locks");

        statement.execute("CREATE TABLE customers (id INT PRIMARY KEY, email TEXT)");
        statement.execute("INSERT INTO customers VALUES (1, 'alice@example.com'), (2, 'bob@example.com'),"
                + " (3, 'carol@example.com'), (4, 'dave@example.com'), (5, 'erin@example.com')");

        // One row per invoice email sent
        statement.execute("CREATE TABLE invoices_sent (customer_id INT, month TEXT, sent_by TEXT)");
        if (mode.equals("idempotent")) {
            // THE fix for "best": the database refuses a second invoice for the same customer and month
            statement.execute("ALTER TABLE invoices_sent ADD UNIQUE (customer_id, month)");
        }

        // The job lock used by the "lock" mode: free (locked_until is in the past)
        statement.execute("CREATE TABLE job_locks (job_name TEXT PRIMARY KEY, locked_until TIMESTAMPTZ, locked_by TEXT)");
        statement.execute("INSERT INTO job_locks VALUES ('send-invoices', now() - interval '1 second', null)");

        conn.close();
    }
}
