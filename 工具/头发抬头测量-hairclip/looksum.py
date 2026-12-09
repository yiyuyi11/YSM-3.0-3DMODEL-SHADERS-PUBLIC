"""looksum.py <out dir> [<out dir 2> ...] [--models a,b]: per model and run (look.sh logs) the back chains (hair the
head carries hanging below the shoulders behind the torso): % frames with a tail in front of the torso frontal plane,
joint-frames deeper than 1 cm, deepest cm; the same for the animated tails (the springs' target); the farthest joint
and its latest contact. With several dirs: one column per dir."""
import os
import re
import sys

dirs = [a for a in sys.argv[1:] if not a.startswith("--")]
only = None
if "--models" in sys.argv:
    only = set(sys.argv[sys.argv.index("--models") + 1].split(","))
    dirs = [d for d in dirs if d != sys.argv[sys.argv.index("--models") + 1]]
RUNS = ["I0", "I30", "I60", "I90", "D45", "W60", "S60", "N60"]
BACK = re.compile(r"back chains (\d+) joints: a tail in front of the torso frontal plane in (\d+) frames \(([\d.]+)%\), "
                  r"(\d+) joint-frames \(([\d.]+)%; deeper than 1 cm (\d+)\), deepest ([\d.]+) cm")
TARGET = re.compile(r"back chains animated \(the springs' target\): a tail in front of the torso frontal plane in (\d+) "
                    r"frames \(([\d.]+)%\), deeper than 1 cm (\d+) joint-frames, deepest ([\d.]+) cm; farthest in front: "
                    r"(.*)")
WORST = re.compile(r"back farthest in front (.*?): .*latest contact: (.*)")
HEAD = re.compile(r"head ([\d.]+)% \(([\d.]+) cm\)")


def parse(path):
    if not os.path.exists(path):
        return None
    log = open(path, errors="replace").read()
    b = BACK.search(log)
    t = TARGET.search(log)
    w = WORST.search(log)
    h = HEAD.search(log)
    if not b:
        return {"none": True}
    return {"joints": int(b[1]), "pct": float(b[3]), "deep": int(b[6]), "cm": float(b[7]),
            "tpct": float(t[2]) if t else None, "tdeep": int(t[3]) if t else None, "tcm": float(t[4]) if t else None,
            "worst": w[1] if w else "-", "contact": w[2] if w else "-",
            "head_pct": float(h[1]) if h else None, "head_cm": float(h[2]) if h else None}


models = sorted({m for d in dirs for m in os.listdir(d) if os.path.isdir(f"{d}/{m}")})
if only:
    models = [m for m in models if m in only]
for m in models:
    print(f"## {m}")
    print("| run | " + " | ".join(os.path.basename(d.rstrip('/')) for d in dirs) + " |")
    print("|---|" + "---|" * len(dirs))
    for run in RUNS:
        cells = []
        any_ = False
        for d in dirs:
            r = parse(f"{d}/{m}/{run}.log")
            if r is None:
                cells.append("")
                continue
            any_ = True
            if r.get("none"):
                cells.append("no back chains")
                continue
            cells.append(f"{r['pct']:.0f}% {r['cm']:.1f} cm ({r['deep']} jf>1cm); target {r['tpct']:.0f}% "
                         f"{r['tcm']:.1f} cm; head {r['head_pct']:.0f}%/{r['head_cm']:.1f}; worst {r['worst']} "
                         f"[{r['contact']}]")
        if any_:
            print(f"| {run} | " + " | ".join(cells) + " |")
    print()
