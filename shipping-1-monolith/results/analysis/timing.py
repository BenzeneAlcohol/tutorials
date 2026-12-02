"""Splits each call's time using the warehouse's own timestamps. Usage: timing.py <run folder> <threads that are always busy, or 0>"""
import sys
from datetime import datetime, timezone

def ts(s):
    s = s.rstrip("Z")
    base, _, frac = s.partition(".")
    return datetime.strptime(base, "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc).timestamp() + float("0." + (frac or "0"))

folder, busy = sys.argv[1], int(sys.argv[2])
req = [l.rstrip("\n").split("\t") for l in open(folder + "/requests.txt")]
arrived = {int(r[0]): ts(r[1]) for r in req}
created = {}
for l in open(folder + "/shipments.txt"):
    p = l.rstrip("\n").split("\t")
    created[int(p[3])] = ts(p[4])
inside = [1000 * (created[n] - arrived[n]) for n in created]
inside.sort()
print(f"  inside the warehouse (arrival -> shipment created): median {inside[len(inside)//2]:.1f} ms")
if busy:
    a = [arrived[n] for n in sorted(arrived)]
    cyc = sorted(1000 * (a[i + busy] - a[i]) for i in range(busy * 2, len(a) - busy))
    med = cyc[len(cyc)//2]
    print(f"  full cycle per thread (one request -> that slot's next request): median {med:.1f} ms")
    print(f"  so time spent outside the warehouse's own work: {med - inside[len(inside)//2]:.1f} ms per call")
else:
    lat = sorted(int(l.split('\t')[3]) for l in open(folder + "/orders.txt"))
    med = lat[len(lat)//2]
    print(f"  checkout latency: median {med} ms, so time outside the warehouse's own work: {med - inside[len(inside)//2]:.1f} ms per call")
