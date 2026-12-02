package demo;

/** A job a worker has claimed. The attempt number has already been increased and saved. */
record Job(long id, String orderId, String address, int attempt) {
}
