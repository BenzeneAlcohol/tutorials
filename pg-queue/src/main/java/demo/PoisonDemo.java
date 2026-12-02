package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * A poison message. 100 jobs wait in the queue, each one "send the confirmation email for order N",
 * where the payload is the order id. 3 workers take jobs with FOR UPDATE SKIP LOCKED, the fix from QueueDemo.
 * Each email takes 50 ms.
 *
 * Job 3 came from a new version of the checkout service, which writes the order id as "ORD-3" instead of "3".
 * Parsing it throws an exception that nobody catches, so the worker process crashes.
 *
 * Usage: PoisonDemo <mode>
 *   healthy       : no bad job, to see how fast the queue normally drains
 *   retry-forever : the bad job goes back into the queue after every crash          (the problem)
 *   limit-in-tx   : count attempts in the job's own transaction, give up after 3     (looks like a fix)
 *   dlq           : count the attempt when the job is claimed, in a transaction of its own;
 *                   after 3 attempts move the job to the dead letter queue           (the fix)
 */
public class PoisonDemo {

    static final String URL = "jdbc:postgresql://localhost:5438/demo";
    static final String USER = "demo";
    static final String PASSWORD = "demo";

    static final int JOBS = 100;
    static final int WORKERS = 3;
    static final int EMAIL_MILLIS = 50;
    static final int MAX_ATTEMPTS = 3;
    static final int RESTART_MILLIS = 1000;   // how long a crashed worker takes to come back
    static final int GIVE_UP_SECONDS = 15;    // stop the demo even if the queue never empties

    static String mode;
    static volatile boolean stop = false;     // volatile: so the workers see it when main sets it
    static int crashes = 0;

    public static void main(String[] args) throws Exception {
        mode = args[0];
        Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
        Statement statement = conn.createStatement();

        statement.execute("TRUNCATE jobs, emails_sent RESTART IDENTITY");
        statement.execute("INSERT INTO jobs (payload) SELECT n::text FROM generate_series(1, " + JOBS + ") AS n");
        int goodJobs = JOBS;
        if (!mode.equals("healthy")) {
            statement.execute("UPDATE jobs SET payload = 'ORD-3' WHERE id = 3");
            goodJobs = JOBS - 1;
        }
        System.out.println("Mode: " + mode + "   (" + WORKERS + " workers, " + JOBS + " jobs, " + EMAIL_MILLIS + " ms per email)");

        long start = System.currentTimeMillis();
        PoisonWorker[] workers = new PoisonWorker[WORKERS];
        for (int i = 0; i < WORKERS; i++) {
            workers[i] = new PoisonWorker("worker-" + (i + 1));
            workers[i].start();
        }

        // Watch the queue the way a dashboard would: how many jobs are done, waiting, dead,
        // and which job is at the front of the queue.
        long goodJobsDoneAt = 0;
        long nextPrint = start + 1000;
        while (true) {
            Thread.sleep(50);
            long now = System.currentTimeMillis();
            int done = countJobs(statement, "status = 'done'");
            int waiting = countJobs(statement, "status IN ('pending', 'running')");
            int dead = countJobs(statement, "status = 'dead'");
            if (done == goodJobs && goodJobsDoneAt == 0) {
                goodJobsDoneAt = now;
            }
            if (now >= nextPrint) {
                ResultSet oldest = statement.executeQuery("SELECT min(id) FROM jobs WHERE status IN ('pending', 'running')");
                oldest.next();
                System.out.printf("%4.0f s   done %3d   waiting %3d   dead %d   oldest waiting: job %s   crashes so far %d%n",
                        (now - start) / 1000.0, done, waiting, dead, oldest.getString(1), crashes);
                nextPrint = nextPrint + 1000;
            }
            if (waiting == 0 || now - start > GIVE_UP_SECONDS * 1000) {
                break;
            }
        }
        stop = true;
        for (int i = 0; i < WORKERS; i++) {
            workers[i].join();
        }

        System.out.println();
        int done = countJobs(statement, "status = 'done'");
        if (goodJobsDoneAt > 0) {
            System.out.println("Good jobs done       : " + done + " of " + goodJobs + ", all done after " + (goodJobsDoneAt - start) + " ms");
        } else {
            System.out.println("Good jobs done       : " + done + " of " + goodJobs + " after " + GIVE_UP_SECONDS + " s (gave up waiting)");
        }
        System.out.println("Worker crashes       : " + crashes);
        System.out.println("Dead letter queue    : " + countJobs(statement, "status = 'dead'") + " jobs");
        if (!mode.equals("healthy")) {
            ResultSet bad = statement.executeQuery("SELECT status, attempts FROM jobs WHERE id = 3");
            bad.next();
            System.out.println("Job 3 in the table   : status " + bad.getString(1) + ", attempts " + bad.getInt(2));
        }
        conn.close();
    }

    static int countJobs(Statement statement, String condition) throws Exception {
        ResultSet result = statement.executeQuery("SELECT count(*) FROM jobs WHERE " + condition);
        result.next();
        return result.getInt(1);
    }

    /** The job: parse the order id, send the email, mark the job done. */
    static void process(Connection conn, int jobId, String payload, String worker) throws Exception {
        int orderId = Integer.parseInt(payload);      // "ORD-3" throws NumberFormatException
        Thread.sleep(EMAIL_MILLIS);                   // send the confirmation email
        PreparedStatement sent = conn.prepareStatement("INSERT INTO emails_sent (job_id, worker) VALUES (?, ?)");
        sent.setInt(1, orderId);
        sent.setString(2, worker);
        sent.executeUpdate();
        PreparedStatement markDone = conn.prepareStatement("UPDATE jobs SET status = 'done' WHERE id = ?");
        markDone.setInt(1, jobId);
        markDone.executeUpdate();
    }

    /** The dead letter queue is just the jobs with status 'dead': out of the way, kept for a person to look at. */
    static void moveToDeadLetters(Connection conn, int jobId, String payload) throws Exception {
        PreparedStatement dead = conn.prepareStatement("UPDATE jobs SET status = 'dead' WHERE id = ?");
        dead.setInt(1, jobId);
        dead.executeUpdate();
        System.out.println("ALERT: job " + jobId + " (payload \"" + payload + "\") failed " + MAX_ATTEMPTS
                + " times, moved to the dead letter queue");
    }

    static synchronized void recordCrash(String worker, Exception crash) {
        crashes = crashes + 1;
        System.out.println("  " + worker + " crashed: " + crash + "   (restarting in " + RESTART_MILLIS + " ms)");
    }
}

class PoisonWorker extends Thread {

    String name;

    PoisonWorker(String name) {
        this.name = name;
    }

    /**
     * This loop plays the part of Kubernetes: when the worker process crashes, start a new one.
     * The crash itself is the exception from process(), which the worker code never catches.
     */
    @Override
    public void run() {
        while (!PoisonDemo.stop) {
            Connection conn = null;
            try {
                conn = DriverManager.getConnection(PoisonDemo.URL, PoisonDemo.USER, PoisonDemo.PASSWORD);
                if (PoisonDemo.mode.equals("dlq")) {
                    workWithLease(conn);
                } else {
                    workInTransaction(conn);
                }
                conn.close();
            } catch (Exception crash) {
                // The process is gone, so its connection drops, and Postgres rolls back
                // whatever transaction it had open. No code of the worker runs after this.
                try {
                    conn.close();
                } catch (Exception ignored) {
                }
                PoisonDemo.recordCrash(name, crash);
                try {
                    Thread.sleep(PoisonDemo.RESTART_MILLIS);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    /**
     * healthy, retry-forever and limit-in-tx: QueueDemo's skiplocked worker.
     * One transaction per job, and the job's row stays locked while the job runs.
     */
    void workInTransaction(Connection conn) throws Exception {
        conn.setAutoCommit(false);
        PreparedStatement next = conn.prepareStatement(
                "SELECT id, payload FROM jobs WHERE status = 'pending' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED");
        PreparedStatement countAttempt = conn.prepareStatement(
                "UPDATE jobs SET attempts = attempts + 1 WHERE id = ? RETURNING attempts");
        while (!PoisonDemo.stop) {
            ResultSet job = next.executeQuery();
            if (!job.next()) {
                conn.commit();
                Thread.sleep(50);                     // nothing to do right now, look again shortly
                continue;
            }
            int id = job.getInt("id");
            String payload = job.getString("payload");

            if (PoisonDemo.mode.equals("limit-in-tx")) {
                // Count this attempt, and give up on the job once it has had too many.
                // This update is part of the job's transaction, so it only sticks if the job commits.
                countAttempt.setInt(1, id);
                ResultSet counted = countAttempt.executeQuery();
                counted.next();
                if (counted.getInt("attempts") > PoisonDemo.MAX_ATTEMPTS) {
                    PoisonDemo.moveToDeadLetters(conn, id, payload);
                    conn.commit();
                    continue;
                }
            }

            PoisonDemo.process(conn, id, payload, name);
            conn.commit();
        }
        conn.commit();
    }

    /**
     * dlq: claim the job and count the attempt in one statement that commits straight away (autocommit),
     * so the count is saved before the job runs and survives a crash.
     * Nothing is locked while the job runs. Instead the job is leased to this worker for 2 seconds:
     * if the worker dies, the lease runs out and another worker takes the job.
     */
    void workWithLease(Connection conn) throws Exception {
        PreparedStatement claim = conn.prepareStatement(
                "UPDATE jobs SET status = 'running', worker = ?, attempts = attempts + 1,"
                        + "     locked_until = now() + interval '2 seconds'"
                        + " WHERE id = (SELECT id FROM jobs"
                        + "             WHERE status = 'pending' OR (status = 'running' AND locked_until < now())"
                        + "             ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)"
                        + " RETURNING id, payload, attempts");
        while (!PoisonDemo.stop) {
            claim.setString(1, name);
            ResultSet job = claim.executeQuery();
            if (!job.next()) {
                Thread.sleep(50);                     // nothing to do right now, look again shortly
                continue;
            }
            int id = job.getInt("id");
            String payload = job.getString("payload");
            if (job.getInt("attempts") > PoisonDemo.MAX_ATTEMPTS) {
                PoisonDemo.moveToDeadLetters(conn, id, payload);
                continue;
            }
            PoisonDemo.process(conn, id, payload, name);
        }
    }
}
