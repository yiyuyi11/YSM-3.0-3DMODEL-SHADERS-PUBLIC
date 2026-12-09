"""plantable.py <survey dir> [<other dir>]: the plan's section 3 rows from a survey (runs.sh layout): per model the
worst joint over the five rest windows (W60/W65/W144 R2, SIT/IDLE S2), where, rms m/s, reversals mm, restless joints
in that window, walk/run > 8 Hz worst (mm), island head gaps > 5 mm (headgap.py rule). With a second dir: its worst
rms beside (before -> after). Prints markdown."""
import json
import os
import subprocess
import sys

d = sys.argv[1]
other = sys.argv[2] if len(sys.argv) > 2 else None
RUNS = [("W60", "R2", "60 fps +land"), ("W65", "R2", "65±5 fps +land"), ("W144", "R2", "144 fps +land"),
        ("SIT", "S2", "seated"), ("IDLE", "S2", "idle")]


def worst(base, folder):
    best = None
    hf = {}
    meta = {}
    for run, w, label in RUNS:
        p = f"{base}/{folder}/{run}.json"
        if not os.path.exists(p):
            continue
        r = json.load(open(p))
        meta = {"joints": r["joints"], "island": r["island_joints"]}
        win = r["windows"].get(w)
        if win and win["top"]:
            t = win["top"][0]
            n = sum(v.get("n_gt_0.02", 0) for v in win["class"].values())
            if best is None or t["vrms"] > best[0]:
                best = (t["vrms"], t["dd"], n, t["joint"], t["chain"], t["kind"], t["island"], label)
        if run == "W60":
            for m in ("walk", "run"):
                tt = r["windows"].get(m, {}).get("top")
                if tt:
                    hf[m] = tt[0]["hf"]
    return best, hf, meta


gaps = {}
out = subprocess.run(["python3", "/tmp/cj/headgap.py"], capture_output=True, text=True).stdout
for line in out.splitlines():
    name, rest = line.split(": ", 1)
    gaps[name] = int(rest.split(", ")[1].split(" ")[0])
folders = sorted(f for f in os.listdir(d) if os.path.exists(f"{d}/{f}/done"))
head = "| model | solver | joints (island) | worst: joint (chain) | where | rms m/s / reversals mm / restless joints | walk/run >8 Hz mm | head gaps |"
if other:
    head = head[:-1] + " after: rms m/s (restless) |"
print(head)
print("|" + "---|" * (head.count("|") - 1))
for f in folders:
    best, hf, meta = worst(d, f)
    try:
        hum = json.load(open(f"/tmp/cj/pb/{f}.json"))
    except Exception:
        hum = {}
    solver = hum.get("cloth_solver", "default") + ("+rings" if hum.get("skirt_rings") else "")
    if best is None or best[0] <= 0.02:
        cells = ["-", "settles", f"{best[0] if best else 0:.2f} / {best[1] if best else 0:.1f} / 0"]
    else:
        v, dd, n, joint, chain, kind, isl, label = best
        cells = [f"{chain}: {joint} ({kind}{', island' if isl else ''})", label, f"{v:.2f} / {dd:.1f} / {n}"]
    row = [f, solver, f"{meta.get('joints', '?')} ({meta.get('island', '?')})", *cells,
           f"{hf.get('walk', 0):.0f}/{hf.get('run', 0):.0f}", str(gaps.get(f, 0))]
    if other:
        b2, _, _ = worst(other, f) if os.path.exists(f"{other}/{f}/done") else (None, None, None)
        row.append(f"{b2[0]:.2f} ({b2[2]})" if b2 else "-")
    print("| " + " | ".join(row) + " |")
