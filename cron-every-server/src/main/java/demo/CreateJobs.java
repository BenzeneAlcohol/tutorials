package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/** Creates the jobs table with N jobs, all PENDING and due right now. Usage: CreateJobs <count> */
public class CreateJobs {

    public static void main(String[] args) throws Exception {
        int count = Integer.parseInt(args[0]);
        Connection conn = DriverManager.getConnection(InvoiceServer.URL, InvoiceServer.USER, InvoiceServer.PASSWORD);
        Statement statement = conn.createStatement();

        statement.execute("DROP TABLE IF EXISTS jobs, job_runs");
        statement.execute("CREATE TABLE jobs ("
                + " id        SERIAL PRIMARY KEY,"
                + " status    TEXT,"            // PENDING -> PICKED -> DONE
                + " time_at   TIMESTAMPTZ,"     // PENDING: when it is due.  PICKED: when it was picked.  DONE: when it finished
                + " picked_by TEXT,"
                + " due_at    TIMESTAMPTZ)");   // only for measuring: the original due time
        statement.execute("CREATE INDEX jobs_available_idx ON jobs (status, time_at)");   // pollers search by these two columns
        statement.execute("CREATE TABLE job_runs (id SERIAL PRIMARY KEY, job_id INT, worker TEXT,"
                + " started_at TIMESTAMPTZ, finished_at TIMESTAMPTZ)");

        statement.execute("INSERT INTO jobs (status, time_at, due_at)"
                + " SELECT 'PENDING', now(), now() FROM generate_series(1, " + count + ")");
        conn.close();
    }
}
