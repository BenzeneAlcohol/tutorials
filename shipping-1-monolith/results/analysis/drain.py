"""How fast the backlog cleared, from the warehouse's own timestamps. Usage: drain.py <run folder>"""
import sys
from datetime import datetime, timezone

def ts(s):
    s = s.rstrip("Z"); base, _, frac = s.partition(".")
    return datetime.strptime(base, "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc).timestamp() + float("0." + (frac or "0"))

f = sys.argv[1]
arr = {int(p[0]): (ts(p[1]), p[2]) for p in (l.rstrip("\n").split("\t") for l in open(f + "/requests.txt"))}
made = {int(p[3]): ts(p[4]) for p in (l.rstrip("\n").split("\t") for l in open(f + "/shipments.txt"))}
t0 = min(a for a, _ in arr.values())
fast = sorted(n for n in arr if made[n] - arr[n][0] < 1.0)           # calls made after the warehouse went back to normal
slow = sorted(n for n in arr if made[n] - arr[n][0] >= 1.0)
first_fast = min(arr[n][0] for n in fast) - t0
last_slow_done = max(made[n] for n in slow) - t0
# while the backlog lasts, all 4 workers are busy, so calls in a row per worker give the cycle time
busy = [n for n in fast if arr[n][0] - t0 < last_slow_done + 12 and arr[n][0] - t0 > last_slow_done]
starts = sorted(arr[n][0] for n in busy)
rate = (len(starts) - 1) / (starts[-1] - starts[0])
print(f"  slow calls: {len(slow)}; first fast call at {first_fast:.2f} s; last slow call finished at {last_slow_done:.2f} s")
print(f"  shipping rate while clearing the backlog: {rate:.1f} jobs/s (so {4000/rate:.1f} ms per job per worker)")
