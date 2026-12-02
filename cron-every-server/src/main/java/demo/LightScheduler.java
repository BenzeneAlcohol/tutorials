package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * A very light database-backed scheduler. One copy = one server:
 *   - 1 poller thread (this main thread): every 0.5 s it claims available jobs from the DB
 *     and puts them into a local BlockingQueue
 *   - 3 worker threads: wait on the queue (take() blocks until there is work), run the job, mark it DONE
 *
 * A job is available when:
 *   status = 'PENDING' AND time_at < now()                         (it is due)
 *   OR status = 'PICKED' AND now() - time_at > expiry              (its picker looks dead)
 *
 * Usage: LightScheduler <serverName> <prefetch> <expirySeconds>
 *   prefetch = how many claimed jobs this server may hold in its local queue
 */
public class LightScheduler {

    static final int WORKERS = 3;
    static final int POLL_INTERVAL_MS = 500;
    static final int JOB_MILLIS = 100;        // every job "works" for 100 ms
    static final int RUN_SECONDS = 15;        // each server stops after this long

    static String serverName;
    static int expirySeconds;
    static BlockingQueue<Integer> queue;

    public static void main(String[] args) throws Exception {
        serverName = args[0];
        int prefetch = Integer.parseInt(args[1]);
        expirySeconds = Integer.parseInt(args[2]);
        queue = new ArrayBlockingQueue<>(prefetch);

        for (int i = 1; i <= WORKERS; i++) {
            new JobWorker(serverName + "/worker-" + i).start();
        }

        // The poller: this main thread
        Connection conn = DriverManager.getConnection(InvoiceServer.URL, InvoiceServer.USER, InvoiceServer.PASSWORD);
        long stopAt = System.currentTimeMillis() + RUN_SECONDS * 1000;
        int polls = 0;
        int emptyPolls = 0;
        while (System.currentTimeMillis() < stopAt) {
            int freeSlots = queue.remainingCapacity();
            if (freeSlots > 0) {
                int claimed = claimJobs(conn, freeSlots);
                polls = polls + 1;
                if (claimed == 0) {
                    emptyPolls = emptyPolls + 1;
                } else {
                    System.out.println(serverName + " poller: claimed " + claimed + " jobs");
                }
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        System.out.println(serverName + " poller: " + polls + " polls, " + emptyPolls + " found nothing");
        System.exit(0);
    }

    /** Claim up to 'limit' available jobs in one atomic statement, and put them in the local queue. */
    static int claimJobs(Connection conn, int limit) throws Exception {
        PreparedStatement claim = conn.prepareStatement(
                "UPDATE jobs SET status = 'PICKED', time_at = clock_timestamp(), picked_by = ?"
                        + " WHERE id IN ("
                        + "   SELECT id FROM jobs"
                        + "   WHERE (status = 'PENDING' AND time_at < now())"
                        + "      OR (status = 'PICKED' AND time_at < now() - make_interval(secs => ?))"
                        + "   ORDER BY id"
                        + "   LIMIT ?"
                        + "   FOR UPDATE SKIP LOCKED)"      // two pollers never claim the same row at the same moment
                        + " RETURNING id");
        claim.setString(1, serverName);
        claim.setInt(2, expirySeconds);
        claim.setInt(3, limit);
        ResultSet ids = claim.executeQuery();
        int count = 0;
        while (ids.next()) {
            queue.put(ids.getInt(1));
            count = count + 1;
        }
        return count;
    }
}

/** Waits for a job id on the local queue, runs it, marks it DONE. Has its own DB connection. */
class JobWorker extends Thread {

    String workerName;

    JobWorker(String workerName) {
        this.workerName = workerName;
        setDaemon(true);    // don't keep the program alive when the poller exits
    }

    @Override
    public void run() {
        try {
            Connection conn = DriverManager.getConnection(InvoiceServer.URL, InvoiceServer.USER, InvoiceServer.PASSWORD);
            while (true) {
                int jobId = LightScheduler.queue.take();     // blocks (parks) until there is work
                runJob(conn, jobId);
            }
        } catch (Exception e) {
            System.out.println(workerName + " failed: " + e.getMessage());
        }
    }

    void runJob(Connection conn, int jobId) throws Exception {
        // Record every execution, so duplicates are visible afterwards
        PreparedStatement start = conn.prepareStatement(
                "INSERT INTO job_runs (job_id, worker, started_at) VALUES (?, ?, clock_timestamp()) RETURNING id");
        start.setInt(1, jobId);
        start.setString(2, workerName);
        ResultSet run = start.executeQuery();
        run.next();
        int runId = run.getInt(1);

        Thread.sleep(LightScheduler.JOB_MILLIS);             // the actual work

        conn.createStatement().executeUpdate("UPDATE job_runs SET finished_at = clock_timestamp() WHERE id = " + runId);

        // Only mark DONE if this server still owns the job
        PreparedStatement done = conn.prepareStatement(
                "UPDATE jobs SET status = 'DONE', time_at = clock_timestamp() WHERE id = ? AND picked_by = ?");
        done.setInt(1, jobId);
        done.setString(2, LightScheduler.serverName);
        if (done.executeUpdate() == 0) {
            System.out.println(workerName + ": job " + jobId + " was re-picked by another server while we held it (ran anyway)");
        }
    }
}
