"""table.py [--md]: one row per surveyed model: config (solver), joints / island, the worst restless chain at rest
(1.0-1.5 s after the landing at 60 fps, R2; 9 s stand-still S2), seated S2, never-settled flags, walk/run > 8 Hz worst, the
top switching joint, and the frame-rate spread (W65 / W144 R2 restless counts)."""
import json
import os
import re
import sys

OUT = "/tmp/cj/out"
rows = []
for folder in sorted(os.listdir(OUT)):
    base = f"{OUT}/{folder}"
    if not os.path.exists(f"{base}/done"):
        continue
    row = {"model": folder}
    try:
        hum = json.load(open(f"{base}/humanoid.json")) if os.path.exists(f"{base}/humanoid.json") else {}
    except Exception:
        hum = {}
    row["solver"] = hum.get("cloth_solver", "default") + ("+rings" if hum.get("skirt_rings") else "")
    for run in ("W60", "W65", "W144", "SIT", "IDLE"):
        p = f"{base}/{run}.json"
        if not os.path.exists(p):
            continue
        r = json.load(open(p))
        row.setdefault("joints", r["joints"])
        row.setdefault("island", r["island_joints"])
        log = open(f"{base}/{run}.log", errors="replace").read()
        res = {}
        for w, d in r["windows"].items():
            if w in ("walk", "run"):
                t = d["top"][0] if d["top"] else None
                res[w] = (t["hf"], t["joint"], t["chain"], t["kind"], t["island"]) if t else None
            else:
                t = d["top"][0] if d["top"] else None
                n02 = sum(v.get("n_gt_0.02", 0) for v in d["class"].values())
                n10 = sum(v.get("n_gt_0.1", 0) for v in d["class"].values())
                res[w] = {"n02": n02, "n10": n10,
                          "top": (t["vrms"], t["dd"], t["ext"], t["osc"], t["joint"], t["chain"], t["kind"], t["island"])
                          if t else None}
        settle = re.findall(r"every joint: settled ([-\d.]+) s after the stop \(fastest tail at its end ([\d.]+) blocks/s, "
                            r"([^)]*)\), ([-\d.]+) s after the landing \(([\d.]+), ([^)]*)\)", log)
        res["settle"] = settle
        top = re.findall(r"^  (\S+): (\d+) switches, (\d+) flips, (\d+) contact steps; latest switch: (.*)$", log, re.M)
        res["switch"] = top[:3]
        allj = re.findall(r"all \d+ joints: (\d+) switches, (\d+) flips", log)
        res["allj"] = allj
        row[run] = res
    rows.append(row)
json.dump(rows, open("/tmp/cj/table.json", "w"), ensure_ascii=False)


def fmt_top(t):
    if not t:
        return "-"
    vrms, dd, ext, osc, joint, chain, kind, island = t
    return f"{joint} [{kind}{'/isl' if island else ''}] {vrms:.2f} m/s dd {dd:.1f} mm"


if "--md" not in sys.argv:
    for row in rows:
        print(row["model"], row.get("solver"), row.get("joints"), row.get("island"))
        for run in ("W60", "IDLE", "SIT", "W65", "W144"):
            res = row.get(run)
            if not res:
                continue
            wins = [w for w in ("R2", "S2") if w in res]
            for w in wins:
                print(f"   {run} {w}: n>0.02 {res[w]['n02']}, n>0.1 {res[w]['n10']}; {fmt_top(res[w]['top'])}")
            if run == "W60":
                for w in ("walk", "run"):
                    if res.get(w):
                        hf, joint, chain, kind, island = res[w]
                        print(f"   {run} {w} hf {hf:.1f} mm {joint} [{kind}{'/isl' if island else ''}]")
                if res["switch"]:
                    s = res["switch"][0]
                    print(f"   {run} top switch {s[0]} {s[1]}/{s[3]} ({s[4][:40]})")
