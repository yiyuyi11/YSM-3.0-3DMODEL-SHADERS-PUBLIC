"""legcmp.py <tagA> <tagB> model...: rendered-surface leg clipping (legsurf.py): per window % frames > 1 cm deeper than
rest / deepest cm / mean clipping vertices, A -> B."""
import json, os, sys
a, b = sys.argv[1:3]
def cell(tag, m, run, w):
    p = f"/tmp/efc/s/{tag}/leg/{m}/{run}.leg.json"
    if not os.path.exists(p):
        return None
    r = json.load(open(p))
    if w not in r["windows"]:
        return None
    x = r["windows"][w]["sim"]
    return f"{x['pct'][1]:.0f}% {max(x['deepest_cm'], 0):.1f}cm {x['verts_mean']:.0f}v"
print(f"| model | walk {a} -> {b} | run | seated | idle |")
print("|---|---|---|---|---|")
for m in sys.argv[3:]:
    cells = []
    for run, w in (("W60", "walk"), ("W60", "run"), ("SIT", "held"), ("IDLE", "held")):
        cells.append(f"{cell(a, m, run, w)} -> {cell(b, m, run, w)}")
    print(f"| {m} | " + " | ".join(cells) + " |")
