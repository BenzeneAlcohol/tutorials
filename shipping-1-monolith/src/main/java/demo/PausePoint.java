package demo;

/**
 * Stops a thread at a chosen point, so a test script can run "kill -9" at exactly that moment.
 * The pause only controls the timing. The crash itself is real.
 */
class PausePoint {

    static String chosen = "none";

    static void reach(String point, String orderId) {
        if (!point.equals(chosen)) {
            return;
        }
        System.out.println("PAUSED at " + point + " for " + orderId);
        while (true) {
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException keepWaiting) {
                // Only kill -9 ends the pause
            }
        }
    }
}
