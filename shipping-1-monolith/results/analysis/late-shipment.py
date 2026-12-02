"""Test 5's timeline, from the warehouse's own timestamps. Usage: late-shipment.py <run folder>"""
import sys
from datetime import datetime, timezone

def ts(s):
    s = s.rstrip("Z"); base, _, frac = s.partition(".")
    return datetime.strptime(base, "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc).timestamp() + float("0." + (frac or "0"))

f = sys.argv[1]
req = [l.rstrip("\n").split("\t") for l in open(f + "/requests.txt")]
t0 = ts(req[0][1])
for r in req:
    print(f"  {ts(r[1]) - t0:5.2f} s  request {r[0]} arrives, key: {r[3]}")
for l in open(f + "/shipments.txt"):
    s = l.rstrip("\n").split("\t")
    print(f"  {ts(s[4]) - t0:5.2f} s  {s[0]} created by request {s[3]}")
