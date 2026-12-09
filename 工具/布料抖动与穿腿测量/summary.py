"""summary.py <survey dir>: the plan's section 1 numbers: models restless (worst joint rms > 0.02 m/s in any rest
window of the five runs) / severe (>= 0.5) / settled everywhere; per condition; only at 65 or 144 fps; by solver; the
worst ten; by head gaps (headgap.py)."""
import json
import os
import subprocess
import sys
from collections import Counter

d = sys.argv[1]
RUNS = [("W60", "R2"), ("W65", "R2"), ("W144", "R2"), ("SIT", "S2"), ("IDLE", "S2")]
gaps = {}
for line in subprocess.run(["python3", "/tmp/cj/headgap.py"], capture_output=True, text=True).stdout.splitlines():
    name, rest = line.split(": ", 1)
    gaps[name] = int(rest.split(", ")[1].split(" ")[0])
folders = sorted(f for f in os.listdir(d) if os.path.exists(f"{d}/{f}/done"))
per = {}
for f in folders:
    v = {}
    for run, w in RUNS:
        p = f"{d}/{f}/{run}.json"
        if os.path.exists(p):
            r = json.load(open(p))
            t = r["windows"].get(w, {}).get("top")
            v[run] = (t[0]["vrms"], t[0]["joint"]) if t else (0.0, "-")
    try:
        hum = json.load(open(f"/tmp/cj/pb/{f}.json"))
    except Exception:
        hum = {}
    solver = hum.get("cloth_solver", "default") + ("+rings" if hum.get("skirt_rings") else "")
    per[f] = (v, solver)
n = len(per)
restless = [f for f, (v, _) in per.items() if any(x[0] > 0.02 for x in v.values())]
severe = [f for f, (v, _) in per.items() if any(x[0] >= 0.5 for x in v.values())]
print(f"{n} models: restless {len(restless)}, severe {len(severe)}, settled everywhere {n - len(restless)}")
for run, _ in RUNS:
    print(f"  {run}: restless {sum(1 for v, _ in per.values() if v.get(run, (0,))[0] > 0.02)}, "
          f"severe {sum(1 for v, _ in per.values() if v.get(run, (0,))[0] >= 0.5)}")
only_fast = [f for f, (v, _) in per.items() if all(v.get(r, (0,))[0] <= 0.02 for r in ("W60", "SIT", "IDLE"))
             and any(v.get(r, (0,))[0] > 0.02 for r in ("W65", "W144"))]
print(f"  only at 65 or 144 fps: {len(only_fast)}")
by = Counter(s for _, s in per.values())
rs = Counter(per[f][1] for f in restless)
print("  by solver (restless/all): " + ", ".join(f"{s} {rs[s]}/{by[s]}" for s in sorted(by)))
g = [f for f in per if gaps.get(f, 0) > 0]
print(f"  models with island head gaps: {len(g)}, of them restless {sum(1 for f in g if f in restless)}, severe "
      f"{sum(1 for f in g if f in severe)}; without gaps: restless {sum(1 for f in restless if f not in g)}, severe "
      f"{sum(1 for f in severe if f not in g)}")
worst = sorted(((max(x[0] for x in v.values()), f, max(v.items(), key=lambda kv: kv[1][0])) for f, (v, _) in per.items()),
               reverse=True)[:12]
print("  worst: " + "; ".join(f"{f} {w:.2f} ({kv[0]} {kv[1][1]})" for w, f, kv in worst))
