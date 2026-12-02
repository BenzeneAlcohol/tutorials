# Observations: shipping each order once, on one server

**Status: predictions only. These were written on 2026-11-30, before any code was written or run.** Results will go below them, and these predictions won't be changed to match.

## Predictions

They don't include database time or other overhead. The setup: 10 orders/s, 20 checkout threads and 4 workers. Each warehouse call has a 5-second limit. The warehouse takes 100 ms normally and 3 s when slow.

### Baselines (100 ms warehouse, 60 seconds)

- **`save-first`:** checkout takes at least 100 ms, because it waits for the warehouse.
- **`queue`:** checkout is faster, because it doesn't wait for the warehouse.
- Every check passes in both modes.

### Test 1: direct checkout with a slow warehouse (`save-first`, 3 s, 60 seconds)

Each group of 20 orders takes 2 seconds to arrive, but keeps all 20 threads busy for 3 seconds. Each group therefore waits 1 second longer than the one before it. Over 30 groups, the wait grows from 0 to 29 seconds, before the 3-second call.

| | Prediction |
|---|---|
| Average latency | 17.5 s |
| p95 latency | 31 s |
| p99 and worst latency | 32 s |
| Unanswered orders 60 s after the start | About 220: 20 being handled and about 200 waiting |
| Confirmed orders | All 600, and every check passes |

### Test 2: crash between the two direct steps

| Mode | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `save-first` | 0 | 0 | MISSING |
| `ship-first` | 1 | 1 | UNEXPECTED and NOT SAVED |

### Test 3: a queue with a slow warehouse (`queue`, 3 s for 60 seconds, then 100 ms for 30 seconds)

| | Prediction |
|---|---|
| Checkout latency in the first 60 s | Close to the `queue` baseline |
| Jobs after 60 s | About 516 waiting and 4 running |
| Longest wait for a first claim | About 52–55 s, just under the 60-second target |
| Time to clear the backlog once the warehouse is back to normal | 17–21 s, depending on whether workers have just started another slow call |
| Result | Every check passes |

### Test 4: crash after the warehouse replies (point D)

| Key | Warehouse requests | Shipments | Expected report |
|---|---|---|---|
| `none` | 2 | 2 | DUPLICATE, and `SHP-0001` is NOT SAVED |
| `attempt` | 2 | 2 | DUPLICATE, and `SHP-0001` is NOT SAVED |
| `order` | 2, with the same key | 1 | PASS |

### Final check: crash the finished version at every point, then send the same order again (`queue`, `order` key)

Each run should end with one order, one job and one shipment, and every check should pass.

| Crash point | Warehouse requests | Final attempt number |
|---|---|---|
| **A** `before-commit` | 1 | 1 |
| **B** `before-reply` | 1 | 1 |
| **C** `before-call` | 1 | 2 |
| **D** `after-shipment` | 2 | 2 |
| **E** `after-done` | 1 | 1 |
