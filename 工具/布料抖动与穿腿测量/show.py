"""show.py <folder> [run ...]: the per-run summary of one model (settle lines from the log, worst joints per window)."""
import json
import os
import re
import sys

folder = sys.argv[1]
runs = sys.argv[2:] or ["W60", "W65", "W144", "SIT", "IDLE"]
base = f"/tmp/cj/out/{folder}"
for run in runs:
    p = f"{base}/{run}.json"
    if not os.path.exists(p):
        print(run, "missing")
        continue
    r = json.load(open(p))
    log = open(f"{base}/{run}.log", errors="replace").read()
    print(f"== {run}: {r['joints']} joints, {r['island_joints']} island, {r['links']} links")
    for m in re.finditer(r"^\s+(\d+ fps[^:]*):.*?switches (\d+), normal flips (\d+).*?settled ([-\d.]+) s after the stop "
                         r"\(fastest tail at its end ([\d.]+).*?([-\d.]+) s after the landing \(([\d.]+)\)", log, re.M):
        pass
    for m in re.finditer(r"every joint: settled ([-\d.]+) s after the stop \(fastest tail at its end ([\d.]+) blocks/s, "
                         r"([^)]*)\), ([-\d.]+) s after the landing \(([\d.]+), ([^)]*)\)", log):
        print("   settle", m.groups())
    for m in re.finditer(r"^\s+all (\d+) joints: (\d+) switches, (\d+) flips", log, re.M):
        pass
    for line in log.splitlines():
        if line.startswith("  slowest to settle") or re.match(r"^  \S+: \d+ switches", line):
            print("  ", line.strip()[:200])
    for w, d in r["windows"].items():
        key = "hf" if w in ("walk", "run") else "vrms"
        cls = " ".join(f"{c}:{v['p95']}/{v['max']}" + (f"(>{v.get('n_gt_0.02')})" if 'n_gt_0.02' in v else "")
                       for c, v in d["class"].items() if v["max"] > 0)
        print(f"  {w} [{key} p95/max] {cls}")
        for t in d["top"][:4]:
            extra = " ".join(f"{k}={t[k]}" for k in ("vrms", "osc", "dd", "ext", "hf") if k in t)
            print(f"      {t['joint']} ({t['chain']}, {t['kind']}{', island' if t['island'] else ''}) {extra}")
    if "watch" in r:
        for j, d in r["watch"].items():
            print("   watch", j, json.dumps(d, ensure_ascii=False))
