"""hairsum.py: hair-related numbers the survey's replay logs already print (no extra runs): per model, from the 60 fps
run of W60 (idle, walk, run, 180-degree turn, jump, landing) and of SIT (seated 1.4 rad): body proxy (any joint's tail
deeper than its animated tail by > 1 cm in the head / torso capsules: % frames, deepest cm), head joints over the head
and in front of the face (% frames, joint-frames), and the hair group's switches. JSON to /tmp/cj/hair.json, markdown
rows to stdout."""
import json
import os
import re

OUT = "/tmp/cj/out"
rows = []
for folder in sorted(os.listdir(OUT)):
    res = {"model": folder}
    for run in ("W60", "SIT"):
        p = f"{OUT}/{folder}/{run}.log"
        if not os.path.exists(p):
            continue
        log = open(p, errors="replace").read()
        sec = log[log.find("   60 fps:"):]
        sec = sec[:sec.find("  120 fps")] if "  120 fps" in sec else sec
        m = re.search(r"legs ([\d.]+)% of frames \(deepest ([\d.]+) cm\), torso ([\d.]+)% \(([\d.]+) cm\), head ([\d.]+)% "
                      r"\(([\d.]+) cm\); \d+ strands .*?; (\d+) head joints over the head in ([\d.]+)% of frames \((\d+) "
                      r"joint-frames, ([\d.]+) cm above it\), in front of the face in ([\d.]+)% \((\d+) joint-frames\)", sec)
        h = re.search(r"hair (\d+) joints: (\d+) switches, (\d+) flips, (\d+) contact steps, max push ([\d.]+) cm", sec)
        if m:
            res[run] = {"torso_pct": float(m[3]), "torso_cm": float(m[4]), "head_pct": float(m[5]),
                        "head_cm": float(m[6]), "head_joints": int(m[7]), "over_pct": float(m[8]),
                        "over_cm": float(m[10]), "face_pct": float(m[11]), "face_jf": int(m[12])}
        if h and run in res:
            res[run].update({"hair_joints": int(h[1]), "hair_switches": int(h[2]), "hair_push_cm": float(h[5])})
    rows.append(res)
json.dump(rows, open("/tmp/cj/hair.json", "w"), ensure_ascii=False)
print("| model | head joints | head capsule >1 cm: % frames (deepest) | torso capsules >1 cm | over the head | in front of the "
      "face | seated: head / torso / face | hair switches |")
print("|---|---|---|---|---|---|---|---|")
for r in rows:
    w, s = r.get("W60"), r.get("SIT")
    if not w:
        continue
    seated = f"{s['head_pct']}% / {s['torso_pct']}% / {s['face_pct']}%" if s else "-"
    print(f"| {r['model'][:26]} | {w['head_joints']} | {w['head_pct']}% ({w['head_cm']} cm) | {w['torso_pct']}% "
          f"({w['torso_cm']} cm) | {w['over_pct']}% | {w['face_pct']}% ({w['face_jf']} joint-frames) | {seated} | "
          f"{w.get('hair_switches', '-')} |")
