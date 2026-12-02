package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;

/**
 * One app server with a scheduled job built in, like Spring's:
 *     @Scheduled(cron = "0 0 9 1 * *")   // 09:00 on the 1st of every month
 *     void sendInvoices() { ... }
 * Every server runs the same code, so every server's scheduler fires at the same time.
 *
 * Usage: InvoiceServer <serverName> <mode> <startAtMillis>
 *   naive      : every server runs the job                                 (the problem)
 *   check      : skip a customer if their invoice is already in the table  (the tempting fix)
 *   lock       : only the server that grabs the job lock runs the job      (good)
 *   idempotent : every server may run the job, but each invoice can only be claimed once (best)
 */
public class InvoiceServer {

    static final String URL = "jdbc:postgresql://localhost:5435/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";
    static final String MONTH = "2026-12";

    static String serverName;
    static String mode;
    static Connection conn;
    static boolean crashMidway = false;   // set by "./three-servers.sh <mode> crash", for server-1 only
    static int emailsSent = 0;

    public static void main(String[] args) throws Exception {
        serverName = args[0];
        mode = args[1];
        long startAt = Long.parseLong(args[2]);
        if (args.length > 3 && args[3].equals("crash")) {
            crashMidway = true;
        }
        conn = DriverManager.getConnection(URL, USER, PASSWORD);

        // Wait until "09:00 on the 1st". three-servers.sh gives every server the same moment.
        while (System.currentTimeMillis() < startAt) {
            Thread.sleep(1);
        }
        System.out.println(serverName + ": it's 09:00 on the 1st, running the invoice job");

        if (mode.equals("lock")) {
            if (!tryToGetJobLock()) {
                System.out.println(serverName + ": another server holds the job lock, skipping");
                return;
            }
            System.out.println(serverName + ": got the job lock");
        }
        sendInvoices();
        conn.close();
    }

    static void sendInvoices() throws Exception {
        ArrayList<Integer> customerIds = new ArrayList<>();
        ArrayList<String> emails = new ArrayList<>();
        ResultSet rows = conn.createStatement().executeQuery("SELECT id, email FROM customers ORDER BY id");
        while (rows.next()) {
            customerIds.add(rows.getInt("id"));
            emails.add(rows.getString("email"));
        }

        for (int i = 0; i < customerIds.size(); i++) {
            int customerId = customerIds.get(i);

            if (mode.equals("check") && alreadySent(customerId)) {
                System.out.println(serverName + ":   already sent to " + emails.get(i) + ", skipping");
                continue;
            }
            if (mode.equals("idempotent") && !claimInvoice(customerId)) {
                System.out.println(serverName + ":   another server claimed " + emails.get(i) + ", skipping");
                continue;
            }

            if (crashMidway && emailsSent == 1) {
                // Like kill -9, an out-of-memory kill or the machine dying: no cleanup code runs
                System.out.println(serverName + ":   *** CRASHED just before emailing " + emails.get(i) + " ***");
                Runtime.getRuntime().halt(1);
            }

            sendEmail(emails.get(i));
            emailsSent = emailsSent + 1;

            if (!mode.equals("idempotent")) {      // in idempotent mode the claim already recorded it
                recordSent(customerId);
            }
        }
    }

    /** Pretend to send an email. Talking to an email service takes a while. */
    static void sendEmail(String email) throws InterruptedException {
        Thread.sleep(200);
        System.out.println(serverName + ":   EMAIL SENT -> invoice to " + email);
    }

    static void recordSent(int customerId) throws SQLException {
        PreparedStatement insert = conn.prepareStatement(
                "INSERT INTO invoices_sent (customer_id, month, sent_by) VALUES (?, ?, ?)");
        insert.setInt(1, customerId);
        insert.setString(2, MONTH);
        insert.setString(3, serverName);
        insert.executeUpdate();
    }

    /** "check" mode: look before sending. */
    static boolean alreadySent(int customerId) throws SQLException {
        PreparedStatement query = conn.prepareStatement(
                "SELECT count(*) FROM invoices_sent WHERE customer_id = ? AND month = ?");
        query.setInt(1, customerId);
        query.setString(2, MONTH);
        ResultSet result = query.executeQuery();
        result.next();
        return result.getInt(1) > 0;
    }

    /**
     * "lock" mode: a lock row with an expiry time (a "lease"), the way ShedLock does it.
     * One atomic UPDATE: it only succeeds if the lock is free (its expiry time has passed).
     * The lock is then held for 2 seconds, even after the job finishes, so a server whose
     * scheduler fires a little later still sees it as taken.
     */
    static boolean tryToGetJobLock() throws SQLException {
        PreparedStatement update = conn.prepareStatement(
                "UPDATE job_locks SET locked_until = now() + interval '2 seconds', locked_by = ?"
                        + " WHERE job_name = 'send-invoices' AND locked_until < now()");
        update.setString(1, serverName);
        return update.executeUpdate() == 1;
    }

    /**
     * "idempotent" mode: record the invoice BEFORE sending it. The UNIQUE (customer_id, month)
     * constraint lets only one server insert the row; for everyone else it inserts nothing.
     */
    static boolean claimInvoice(int customerId) throws SQLException {
        PreparedStatement insert = conn.prepareStatement(
                "INSERT INTO invoices_sent (customer_id, month, sent_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING");
        insert.setInt(1, customerId);
        insert.setString(2, MONTH);
        insert.setString(3, serverName);
        return insert.executeUpdate() == 1;
    }
}
