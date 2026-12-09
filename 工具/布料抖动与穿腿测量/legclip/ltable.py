"""ltable.py <tag> [<tag2>] [--seg]: rendered-surface leg penetration per model: walk / run (W60), seated (SIT held),
idle (IDLE held): % frames with a cloth vertex deeper in a leg than at rest by > 5 mm / > 1 cm, deepest cm, mean
clipping vertices; anim = the same skinned with the animated poses (no physics)."""
import json, os, sys
tags = [a for a in sys.argv[1:] if not a.startswith("--")]
def load(tag, m, run):
    p = f"/tmp/cl/s/{tag}/{m}/{run}.leg.json"
    return json.load(open(p)) if os.path.exists(p) else None
def cell(r, w, k="sim"):
    if not r or w not in r["windows"]:
        return "-"
    x = r["windows"][w][k]
    d = max(x["deepest_cm"], 0)
    return f"{x['pct'][0]:.0f}/{x['pct'][1]:.0f}% {d:.1f}cm {x['verts_mean']:.0f}v"
models = sorted(set(os.listdir(f"/tmp/cl/s/{tags[0]}")))
order = ["seraph"] + [m for m in models if m != "seraph"]
print("| model | cfg | walk | run | seated | idle | walk anim | run anim |")
print("|---|---|---|---|---|---|---|---|")
for m in order:
    for t in tags:
        w, s, i = load(t, m, "W60"), load(t, m, "SIT"), load(t, m, "IDLE")
        if not w:
            continue
        print(f"| {m} | {t} | {cell(w,'walk')} | {cell(w,'run')} | {cell(s,'held')} | {cell(i,'held')} | {cell(w,'walk','anim')} | {cell(w,'run','anim')} |")
