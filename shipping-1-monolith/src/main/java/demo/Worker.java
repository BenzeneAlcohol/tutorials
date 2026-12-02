package demo;

import java.sql.SQLException;

/** Claims a job, calls the warehouse, saves the result, and repeats. */
class Worker extends Thread {

    static final int EMPTY_QUEUE_WAIT_MILLIS = 200;

    private final Database database;
    private final WarehouseClient warehouse;

    Worker(Database database, WarehouseClient warehouse) {
        this.database = database;
        this.warehouse = warehouse;
    }

    @Override
    public void run() {
        try {
            while (true) {
                processNextJob();
            }
        } catch (Throwable unexpected) {
            // If only this thread died, its job would stay stuck and nobody would notice.
            // So stop the whole app: the next start recovers the job.
            unexpected.printStackTrace();
            Runtime.getRuntime().halt(1);
        }
    }

    private void processNextJob() throws SQLException, InterruptedException {
        Job job = database.claimJob();
        if (job == null) {
            Thread.sleep(EMPTY_QUEUE_WAIT_MILLIS);
            return;
        }
        PausePoint.reach("before-call", job.orderId());

        String shipmentId;
        try {
            shipmentId = warehouse.createShipment(job.orderId(), job.address(), job.attempt());
        } catch (WarehouseException e) {
            // It may have shipped anyway, so trying again is only safe if the key is the same every time
            System.out.println("attempt " + job.attempt() + " for " + job.orderId() + ": " + e.getMessage());
            database.putJobBack(job);
            return;
        }
        PausePoint.reach("after-shipment", job.orderId());

        database.finishJob(job, shipmentId);
        PausePoint.reach("after-done", job.orderId());
    }
}
