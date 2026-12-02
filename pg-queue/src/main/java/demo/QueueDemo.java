package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Postgres as a job queue. 200 jobs wait in the jobs table, each one "email customer N their invoice".
 * 10 workers take jobs from the table until it is empty. Sending one email takes 20 ms.
 * Each worker is a thread with its own connection, standing in for a separate worker process.
 *
 * Usage: QueueDemo <mode>
 *   nolock     : read the oldest pending job, then mark it running        (the problem)
 *   forupdate  : lock the oldest pending job with SELECT ... FOR UPDATE   (correct, but slow)
 *   skiplocked : the same with FOR UPDATE SKIP LOCKED                      (the fix)
 */
public class QueueDemo {

    static final String URL = "jdbc:postgresql://localhost:5438/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";

    static final int JOBS = 200;
    static final int WORKERS = 10;
    static final int EMAIL_MILLIS = 20;

    static String mode;

    // How long workers spent getting their next job (all workers together)
    static long claimNanosTotal = 0;
    static long claimNanosWorst = 0;
    static int claims = 0;

    public static void main(String[] args) throws Exception {
        mode = args[0];
        Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
        Statement statement = conn.createStatement();

        // Every run starts with a fresh queue of 200 pending jobs
        statement.execute("TRUNCATE jobs, emails_sent RESTART IDENTITY");
        statement.execute("INSERT INTO jobs (payload) SELECT 'customer-' || n FROM generate_series(1, " + JOBS + ") AS n");

        LockWatcher lockWatcher = new LockWatcher();
        lockWatcher.start();

        long start = System.nanoTime();
        QueueWorker[] workers = new QueueWorker[WORKERS];
        for (int i = 0; i < WORKERS; i++) {
            workers[i] = new QueueWorker("worker-" + (i + 1));
            workers[i].start();
        }
        for (int i = 0; i < WORKERS; i++) {
            workers[i].join();
        }
        long millis = (System.nanoTime() - start) / 1_000_000;
        lockWatcher.running = false;
        lockWatcher.join();

        // Count what really happened from the emails_sent table, not from the workers
        ResultSet counts = statement.executeQuery("SELECT count(*), count(DISTINCT job_id) FROM emails_sent");
        counts.next();
        int emails = counts.getInt(1);
        int customers = counts.getInt(2);

        System.out.println("Mode: " + mode + "   (" + WORKERS + " workers, " + JOBS + " jobs, " + EMAIL_MILLIS + " ms per email)");
        System.out.println("Total time           : " + millis + " ms   (" + (JOBS * 1000L / millis) + " jobs/s)");
        System.out.println("Emails sent          : " + emails + " for " + JOBS + " jobs   (" + (emails - customers) + " duplicates)");
        System.out.printf("Time to claim a job  : average %.1f ms, worst %d ms%n",
                claimNanosTotal / 1_000_000.0 / claims, claimNanosWorst / 1_000_000);
        System.out.printf("Workers waiting on a lock, on average (pg_stat_activity): %.1f of %d%n",
                (double) lockWatcher.waitingTotal / lockWatcher.samples, WORKERS);

        ResultSet perWorker = statement.executeQuery(
                "SELECT count(*) FROM emails_sent GROUP BY worker ORDER BY count(*) DESC");
        String list = "";
        int busyWorkers = 0;
        while (perWorker.next()) {
            if (busyWorkers > 0) {
                list = list + ", ";
            }
            list = list + perWorker.getInt(1);
            busyWorkers = busyWorkers + 1;
        }
        System.out.println("Emails per worker    : " + list + "   (" + (WORKERS - busyWorkers) + " workers sent none)");

        if (emails > customers) {
            System.out.println("For example:");
            ResultSet examples = statement.executeQuery(
                    "SELECT job_id, count(*), string_agg(worker, ', ') FROM emails_sent"
                            + " GROUP BY job_id HAVING count(*) > 1 ORDER BY job_id LIMIT 3");
            while (examples.next()) {
                System.out.println("  customer-" + examples.getInt(1) + " got " + examples.getInt(2)
                        + " emails, from " + examples.getString(3));
            }
        }
        conn.close();
    }

    /** The job itself: send the email. The emails_sent table is how we see afterwards whether a job ran twice. */
    static void sendEmail(Connection conn, int jobId, String worker) throws Exception {
        Thread.sleep(EMAIL_MILLIS);
        PreparedStatement sent = conn.prepareStatement("INSERT INTO emails_sent (job_id, worker) VALUES (?, ?)");
        sent.setInt(1, jobId);
        sent.setString(2, worker);
        sent.executeUpdate();
    }

    static synchronized void recordClaim(long nanos) {
        claimNanosTotal = claimNanosTotal + nanos;
        claims = claims + 1;
        if (nanos > claimNanosWorst) {
            claimNanosWorst = nanos;
        }
    }
}

/** One worker: takes the oldest pending job, sends its email, marks it done, and repeats until the queue is empty. */
class QueueWorker extends Thread {

    String name;

    QueueWorker(String name) {
        this.name = name;
    }

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(QueueDemo.URL, QueueDemo.USER, QueueDemo.PASSWORD);
            if (QueueDemo.mode.equals("nolock")) {
                workWithoutLocks(conn);
            } else {
                workWithRowLocks(conn);
            }
            conn.close();
        } catch (Exception e) {
            System.out.println(name + " failed: " + e);
        }
    }

    /**
     * Autocommit: every statement is its own transaction. Marking the job 'running' feels like claiming it,
     * but two workers can both read the same job before either of them has marked it.
     */
    void workWithoutLocks(Connection conn) throws Exception {
        PreparedStatement next = conn.prepareStatement("SELECT id FROM jobs WHERE status = 'pending' ORDER BY id LIMIT 1");
        PreparedStatement markRunning = conn.prepareStatement("UPDATE jobs SET status = 'running', worker = ? WHERE id = ?");
        PreparedStatement markDone = conn.prepareStatement("UPDATE jobs SET status = 'done' WHERE id = ?");
        while (true) {
            long claimStart = System.nanoTime();
            ResultSet job = next.executeQuery();
            if (!job.next()) {
                return;                                   // the queue is empty
            }
            int id = job.getInt("id");
            markRunning.setString(1, name);
            markRunning.setInt(2, id);
            markRunning.executeUpdate();
            QueueDemo.recordClaim(System.nanoTime() - claimStart);

            QueueDemo.sendEmail(conn, id, name);

            markDone.setInt(1, id);
            markDone.executeUpdate();
        }
    }

    /**
     * One transaction per job: lock the job's row, send the email, mark it done, commit.
     * The commit releases the lock, so no other worker can take the job while it is being worked on.
     */
    void workWithRowLocks(Connection conn) throws Exception {
        conn.setAutoCommit(false);
        String sql = "SELECT id FROM jobs WHERE status = 'pending' ORDER BY id LIMIT 1 FOR UPDATE";
        if (QueueDemo.mode.equals("skiplocked")) {
            sql = sql + " SKIP LOCKED";                   // don't wait for a locked job: take the next free one
        }
        PreparedStatement next = conn.prepareStatement(sql);
        PreparedStatement markDone = conn.prepareStatement("UPDATE jobs SET status = 'done', worker = ? WHERE id = ?");
        while (true) {
            long claimStart = System.nanoTime();
            ResultSet job = next.executeQuery();          // forupdate: waits here while another worker holds that row
            if (!job.next()) {
                conn.commit();
                return;                                   // the queue is empty
            }
            int id = job.getInt("id");
            QueueDemo.recordClaim(System.nanoTime() - claimStart);

            QueueDemo.sendEmail(conn, id, name);

            markDone.setString(1, name);
            markDone.setInt(2, id);
            markDone.executeUpdate();
            conn.commit();
        }
    }
}

/** Every 10 ms, asks Postgres how many sessions are waiting for a lock, and works out the average. */
class LockWatcher extends Thread {

    volatile boolean running = true;
    int samples = 0;
    int waitingTotal = 0;

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(QueueDemo.URL, QueueDemo.USER, QueueDemo.PASSWORD);
            PreparedStatement waiting = conn.prepareStatement(
                    "SELECT count(*) FROM pg_stat_activity WHERE datname = 'demo' AND wait_event_type = 'Lock'");
            while (running) {
                ResultSet result = waiting.executeQuery();
                result.next();
                waitingTotal = waitingTotal + result.getInt(1);
                samples = samples + 1;
                Thread.sleep(10);
            }
            conn.close();
        } catch (Exception e) {
            System.out.println("lock watcher failed: " + e);
        }
    }
}
