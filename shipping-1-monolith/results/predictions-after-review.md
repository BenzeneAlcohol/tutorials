## Predictions added after the review

**Written on 2026-11-30, after the first full set of tests and a review, but before any of this code was written or run.** The review found that nothing tested a lost reply, and that two crash moments weren't covered. The earlier predictions haven't changed.

### Test 5: the reply never arrives in time (`queue`, no crash)

The first request takes 6 s, longer than the 5-second limit. Once it reaches the warehouse, the delay drops to 100 ms, so the retry is quick.

1. At 5 s, the app gives up and puts the job back, and a worker tries again straight away (attempt 2).
2. At about 5.1 s, the second request creates `SHP-0001`. The app saves it and finishes the job.
3. **At 6 s, the first request finishes waiting, although the app has stopped listening.** Without a key, it creates a second shipment. With the order key, it doesn't.

| Key | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `none` | 2 | 2 | DUPLICATE, and the later `SHP-0002` is NOT SAVED |
| `order` | 2, with the same key | 1 | PASS |

In the `none` case, the job is done about a second **before** the duplicate exists. Waiting for the warehouse to have no active requests should stop the checker from passing too early. The app's log must say `no reply within 5 s`, or the run is INVALID.

### Two more crash points in the final check (`queue`, `order` key, then the same order is sent again)

| Crash point | When the app is killed | Warehouse requests | Final attempt number | Shipments |
|---|---|---|---|---|
| `during-call` | While the warehouse is handling the request (3 s delay). The retry arrives while the first request is still running | 2, with the same key | 2 | 1 |
| `mid-save` | The shipment ID has been inserted, but the transaction hasn't committed | 2, with the same key | 2 | 1 |

Like the other final checks, each run should end with one order, one job and one shipment.

### Bad order IDs

Before the fix, one order with a space in its ID stopped the app, and stopped it again after both restarts. After the fix, that ID gets a 400 and a `GET` gets a 405. Neither saves anything. The app keeps running, and the next order ships.
