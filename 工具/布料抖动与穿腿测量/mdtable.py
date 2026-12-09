"""mdtable.py: the per-model markdown table for cloth-jitter-plan.md from /tmp/cj/table.json (table.py) and the
knock-out classes in /tmp/cj/koclass.json ({folder: class text}, optional). One row per model: the worst chain over the
rest windows (60 fps 1.0-1.5 s after the landing R2, 65+-5 fps R2, 144 fps R2, 9 s stand-still S2, seated S2), its
symptom, metric and cause class (knock-out result where run, else the replay's contact statistics)."""
import json
import os
import re

rows = json.load(open("/tmp/cj/table.json"))
koclass = json.load(open("/tmp/cj/koclass.json")) if os.path.exists("/tmp/cj/koclass.json") else {}
RUNS = [("W60", "R2", "60 fps after landing"), ("W65", "R2", "65±5 fps after landing"),
        ("W144", "R2", "144 fps after landing"), ("IDLE", "S2", "standing still"), ("SIT", "S2", "seated")]


def short(name):
    if os.environ.get("FULL"):
        return name
    return name.replace("鸣潮_", "").replace("_修模绑骨后", "").replace("少女前线2：追放_", "").replace(
        "蓝色星原：旅谣_", "")[:26]


def heuristic(row, run, joint):
    contact = steps = None
    for name in [run] + [r for r, _, _ in RUNS if r != run]:
        log = f"/tmp/cj/out/{row['model']}/{name}.log"
        if not os.path.exists(log):
            continue
        text = open(log, errors="replace").read()
        m = re.search(r"slowest to settle " + re.escape(joint) + r": (\d+) switches, (\d+) flips, (\d+) contact "
                      r"steps; latest switch: (.*), latest contact: (.*)$", text, re.M)
        if m:
            contact, steps = m[5], int(m[3])
            break
        m = re.search(r"^  (?:back )?" + re.escape(joint) + r": (\d+) switches, (\d+) flips, (\d+) contact steps; "
                      r"latest switch: ([^,\n]*)", text, re.M)
        if m:
            contact, steps = m[4], int(m[3])
            break
    if contact is None:
        return "n/a (joint not in the replay's contact lists)"
    if steps == 0 or contact == "-":
        return "no contacts: island chain dynamics"
    if contact.startswith("segment"):
        return "cloth pair (" + contact[8:][:18] + ")"
    if contact.startswith("backstop"):
        return "backstop"
    if contact.startswith("plane"):
        return "plane (" + contact[9:][:14] + ")"
    bone = contact.replace("collider on ", "")
    if re.search(r"(Leg|足|ひざ|Thigh|Calf)$", bone):
        return "leg collider (" + bone + ")"
    if re.search(r"^(DownBody|UpBody|AllBody|上半身|下半身|Bip001|Spine|Chest|Head|Neck|.*Arm|.*Hand|肩|腕)", bone):
        return "body collider (" + bone + ")"
    return "collider on simulated bone (" + bone[:14] + ")"


print("| model | solver | joints (island) | worst chain: joint | symptom | metric | cause class |")
print("|---|---|---|---|---|---|---|")
summary = {"settle": 0, "restless": 0, "severe": 0, "fps_only": 0}
for row in sorted(rows, key=lambda r: r["model"]):
    worst = None
    for run, w, label in RUNS:
        r = row.get(run, {}).get(w)
        if not r or not r["top"]:
            continue
        vrms, dd, ext, osc, joint, chain, kind, island = r["top"]
        if worst is None or vrms > worst[0]:
            worst = (vrms, dd, ext, osc, joint, chain, kind, island, run, label, r["n02"])
    walk = row.get("W60", {}).get("walk")
    run_hf = row.get("W60", {}).get("run")
    hf = f"; walk/run >8 Hz {walk[0]:.0f}/{run_hf[0]:.0f} mm" if walk and run_hf else ""
    if worst is None:
        continue
    vrms, dd, ext, osc, joint, chain, kind, island, run, label, n02 = worst
    v60 = max((row.get(x, {}).get(y, {}) or {}).get("top", [0])[0] if (row.get(x, {}).get(y) or {}).get("top") else 0
              for x, y in (("W60", "R2"), ("IDLE", "S2")))
    if vrms < 0.02:
        summary["settle"] += 1
        symptom = "settles"
        cause = "-"
    else:
        summary["restless"] += 1
        summary["severe"] += vrms >= 0.5
        if v60 < 0.02:
            summary["fps_only"] += 1
        symptom = f"{label}: {'back-and-forth' if osc > 5 else 'drift/swing'}"
        cause = koclass.get(row["model"]) or heuristic(row, run, joint)
    metric = f"{vrms:.2f} m/s rms, {dd:.1f} mm reversals, {n02} joints >0.02{hf}"
    print(f"| {short(row['model'])} | {row.get('solver', '?')} | {row.get('joints')} ({row.get('island')}) | "
          f"{chain}: {joint} ({kind}{', island' if island else ''}) | {symptom} | {metric} | {cause} |")
print()
print(json.dumps(summary))
