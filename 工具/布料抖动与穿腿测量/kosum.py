"""kosum.py <prefix> [window]: one line per knock-out run: edit, per class restless joints (vrms > 0.02 m/s) and the max,
the watched joints' vrms / dd in the window, total switches and flips of the main run, top switching joint."""
import glob
import json
import os
import re
import sys

prefix = sys.argv[1]
window = sys.argv[2] if len(sys.argv) > 2 else None
for path in sorted(glob.glob(f"/tmp/cj/exp/{prefix}-*.json"), key=lambda p: int(re.search(r"-(\d+)\.json$", p)[1])):
    stem = path[:-5]
    r = json.load(open(path))
    edit = open(stem + ".edit").read().strip().splitlines()[-1] if os.path.exists(stem + ".edit") else "?"
    w = window or ("S2" if r["mode"] == "sit" else "R2")
    d = r["windows"].get(w, {})
    cls = " ".join(f"{c}:{v.get('n_gt_0.02', '-')}/{v['max']:.3f}" for c, v in d.get("class", {}).items()
                   if c in ("hair", "skirt", "other"))
    log = open(stem + ".log", errors="replace").read()
    main = re.search(r"^\s+60 fps: .*?switches (\d+), normal flips (\d+)", log, re.M)
    allj = re.findall(r"all \d+ joints: (\d+) switches, (\d+) flips", log)
    top = re.findall(r"^  (\S+): (\d+) switches, (\d+) flips, (\d+) contact steps; latest switch: (.*)$", log, re.M)
    settle = re.findall(r"every joint: settled ([-\d.]+) s after the stop \(fastest tail at its end ([\d.]+) blocks/s, "
                        r"([^)]*)\), ([-\d.]+) s after the landing \(([\d.]+), ([^)]*)\)", log)
    hf = " ".join(f"{wn} {c}:{v['p95']:.1f}/{v['max']:.1f}" for wn in ("walk", "run") for c, v in
                  r["windows"].get(wn, {}).get("class", {}).items() if c in ("hair", "skirt"))
    watch = " ".join(f"{j}={v.get(w, {}).get('vrms', '-')}/{v.get(w, {}).get('dd', '-')}"
                     + (f"/hf{v['walk']['hf']:.1f},{v['run']['hf']:.1f}" if "walk" in v else "")
                     for j, v in r.get("watch", {}).items())
    print(f"[{os.path.basename(stem)}] {edit[:70]}")
    print(f"    {w} restless/max: {cls} | all-joint switches/flips per run {allj}")
    if hf:
        print(f"    hf p95/max mm: {hf}")
    if settle:
        print(f"    settle (30/main/120/hitch): " + "; ".join(f"{s[0]}s {s[1]} {s[2]} | {s[3]}s {s[4]} {s[5]}" for s in settle))
    if top:
        print(f"    top switch: " + "; ".join(f"{t[0]} {t[1]}/{t[3]} ({t[4][:30]})" for t in top[:3]))
    if watch:
        print(f"    watch vrms/dd: {watch}")
