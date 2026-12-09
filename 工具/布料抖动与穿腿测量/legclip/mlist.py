"""mlist.py: the 20 reverted models, as shipped (mdef) vs "cloth_solver": "magica" + hip_cloth_contacts (mmag), new
importer, springs 417792, rendered-surface leg replays: per window % frames deeper than at rest by 1 cm / deepest cm /
mean clipping vertices, the island magica made, and a verdict (magica clearly better: no window worse by more than
5 points of frames or 0.5 cm, and walk+run+seated better by at least 15 points or 1 cm in all)."""
import json
import os
import re

island = {}
for line in open("/tmp/cl/mt.log", errors="replace"):
    m = re.match(r"(.+?): cloth island \(XPBD\): (\d+) headwear and (\d+) cloth joints tagged, (\d+) lateral links", line)
    if m:
        island[m.group(1)] = f"{int(m.group(2)) + int(m.group(3))} joints, {m.group(4)} links"


def load(tag, model, run):
    p = f"/tmp/cl/s/{tag}/{model}/{run}.leg.json"
    return json.load(open(p)) if os.path.exists(p) else None


def cell(r, w):
    if not r or w not in r["windows"]:
        return None
    x = r["windows"][w]["sim"]
    return x["pct"][1], max(x["deepest_cm"], 0.0), x["verts_mean"]


print("| model | island (magica) | walk shipped -> magica | run | seated | verdict |")
print("|---|---|---|---|---|---|")
for model in [m for m in open("/tmp/cl/mt/models.txt").read().split("\n") if m]:
    rows, worse, gain = [], False, 0.0
    for run, w in (("W60", "walk"), ("W60", "run"), ("SIT", "held")):
        a, b = cell(load("mdef", model, run), w), cell(load("mmag", model, run), w)
        if a is None or b is None:
            rows.append("-")
            continue
        rows.append(f"{a[0]:.0f}% {a[1]:.1f}cm {a[2]:.0f}v -> {b[0]:.0f}% {b[1]:.1f}cm {b[2]:.0f}v")
        worse |= b[0] > a[0] + 5 or b[1] > a[1] + 0.5
        gain += (a[0] - b[0]) + 15 * (a[1] - b[1])
    done = all(r != "-" for r in rows)
    verdict = "-" if not done else ("magica" if not worse and gain >= 15 else ("worse" if worse else "same"))
    print(f"| {model} | {island.get(model, '-')} | {rows[0]} | {rows[1]} | {rows[2]} | {verdict} |")
