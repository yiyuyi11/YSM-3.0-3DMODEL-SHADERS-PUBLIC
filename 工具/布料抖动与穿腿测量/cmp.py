"""cmp.py <base dir> <new dir> [--rows] [--models a,b]: survey A/B. Per condition (W60/W65/W144 R2 = 1.0-1.5 s after the
landing, SIT/IDLE S2 = 8.35-9.35 s): models restless (worst joint rms > 0.02 m/s) / severe (>= 0.5), summed worst rms;
models restless in any condition; walk/run > 8 Hz worst (median over models); pose hashes identical?; rest-shape shift
(max per model of the mean tail's move between the runs, mm, where both carry 'rest'). --rows: per model."""
import json
import os
import re
import sys

base, new = sys.argv[1], sys.argv[2]
rows_wanted = "--rows" in sys.argv
only = None
if "--models" in sys.argv:
    only = set(sys.argv[sys.argv.index("--models") + 1].split(","))
RUNS = [("W60", "R2"), ("W65", "R2"), ("W144", "R2"), ("SIT", "S2"), ("IDLE", "S2")]


def load(d, folder, run):
    p = f"{d}/{folder}/{run}.json"
    if not os.path.exists(p):
        return None, None
    try:
        r = json.load(open(p))
    except Exception:
        return None, None
    log = open(f"{d}/{folder}/{run}.log", errors="replace").read() if os.path.exists(f"{d}/{folder}/{run}.log") else ""
    return r, log


def worst(r, w):
    d = r["windows"].get(w)
    if not d or not d["top"]:
        return 0.0, "-"
    t = d["top"][0]
    return t["vrms"], f"{t['joint']}"


folders = sorted(f for f in os.listdir(new) if os.path.exists(f"{new}/{f}/done") and os.path.exists(f"{base}/{f}/done"))
if only:
    folders = [f for f in folders if f in only]
stats = {run: {"b_rest": 0, "n_rest": 0, "b_sev": 0, "n_sev": 0, "b_sum": 0.0, "n_sum": 0.0} for run, _ in RUNS}
any_b = any_n = 0
hash_same = hash_diff = 0
hf = {"walk": [], "run": []}
rows = []
shifts = []
for folder in folders:
    row = {"model": folder}
    rb = rn = False
    for run, w in RUNS:
        b, blog = load(base, folder, run)
        n, nlog = load(new, folder, run)
        if not b or not n:
            continue
        vb, jb = worst(b, w)
        vn, jn = worst(n, w)
        s = stats[run]
        s["b_rest"] += vb > 0.02
        s["n_rest"] += vn > 0.02
        s["b_sev"] += vb >= 0.5
        s["n_sev"] += vn >= 0.5
        s["b_sum"] += vb
        s["n_sum"] += vn
        rb = rb or vb > 0.02
        rn = rn or vn > 0.02
        row[run] = (vb, vn, jb, jn)
        hb = re.findall(r"pose hash ([0-9a-f]+)", blog)
        hn = re.findall(r"pose hash ([0-9a-f]+)", nlog)
        if hb and hn:
            if hb == hn:
                hash_same += 1
            else:
                hash_diff += 1
        if run == "W60":
            for m in ("walk", "run"):
                tb = b["windows"].get(m, {}).get("top")
                tn = n["windows"].get(m, {}).get("top")
                if tb and tn:
                    hf[m].append((tb[0]["hf"], tn[0]["hf"]))
                    row[m] = (tb[0]["hf"], tn[0]["hf"])
        if "rest" in b and "rest" in n and w in b["rest"] and w in n["rest"] and run in ("IDLE", "SIT"):
            import numpy as np
            mb = np.array(b["rest"][w], float)
            mn = np.array(n["rest"][w], float)
            if mb.shape == mn.shape:
                d = np.linalg.norm(mn - mb, axis=1) / 10.0  # mm
                row[f"shift_{run}"] = (float(d.max()), float(np.percentile(d, 95)), float(np.median(d)))
    any_b += rb
    any_n += rn
    rows.append(row)
print(f"{len(folders)} models; pose hashes identical in {hash_same} runs, different in {hash_diff}")
print("condition | restless base -> new | severe base -> new | summed worst rms base -> new")
for run, w in RUNS:
    s = stats[run]
    print(f"{run} {w} | {s['b_rest']} -> {s['n_rest']} | {s['b_sev']} -> {s['n_sev']} | {s['b_sum']:.1f} -> {s['n_sum']:.1f}")
print(f"restless in any condition: {any_b} -> {any_n}")
for m in ("walk", "run"):
    if hf[m]:
        import statistics
        print(f"{m} >8 Hz worst joint, median over models: {statistics.median(x for x, _ in hf[m]):.1f} -> "
              f"{statistics.median(y for _, y in hf[m]):.1f} mm; max {max(x for x, _ in hf[m]):.0f} -> {max(y for _, y in hf[m]):.0f}")
for key in ("shift_IDLE", "shift_SIT"):
    v = [r[key] for r in rows if key in r]
    if v:
        import numpy as np
        mx = np.array([a for a, _, _ in v])
        print(f"{key}: rest shape moved, per model max: median {np.median(mx):.1f} mm, p90 {np.percentile(mx, 90):.1f}, "
              f"max {mx.max():.1f}; models > 10 mm: {(mx > 10).sum()}, > 30 mm: {(mx > 30).sum()}")
if rows_wanted:
    for r in rows:
        parts = []
        for run, _ in RUNS:
            if run in r:
                vb, vn, jb, jn = r[run]
                parts.append(f"{run} {vb:.2f}->{vn:.2f}")
        for m in ("walk", "run"):
            if m in r:
                parts.append(f"{m} {r[m][0]:.0f}->{r[m][1]:.0f}")
        for key in ("shift_IDLE", "shift_SIT"):
            if key in r:
                parts.append(f"{key[6:]} shift max {r[key][0]:.1f} p95 {r[key][1]:.1f} mm")
        print(f"{r['model']}: " + ", ".join(parts))
