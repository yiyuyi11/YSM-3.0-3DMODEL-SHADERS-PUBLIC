"""shape.py <base run dir> <new run dir> <model> [run] [window]: per joint, the rest-shape change (mean tail, mm):
|d|, dy (down negative), the chain; joints that moved > 2 mm, largest first."""
import json
import sys

sys.path.insert(0, "/tmp/cj")
import numpy as np

a, b, model = sys.argv[1:4]
run = sys.argv[4] if len(sys.argv) > 4 else "IDLE"
w = sys.argv[5] if len(sys.argv) > 5 else "S2"
ra = json.load(open(f"{a}/{model}/{run}.json"))
rb = json.load(open(f"{b}/{model}/{run}.json"))
from jit import load_model  # noqa: E402

bones, springs = load_model(f"/tmp/cj/pb/{model}.pb")
names = [bones[j["bone"]]["name"] for j in springs["joints"]]
ma = np.array(ra["rest"][w], float) / 10
mb = np.array(rb["rest"][w], float) / 10
d = mb - ma
n = np.linalg.norm(d, axis=1)
order = np.argsort(-n)
print(f"{model} {run} {w}: {int((n > 2).sum())} joints moved > 2 mm, mean dy of those {d[n > 2, 1].mean() if (n > 2).any() else 0:.1f} mm")
for j in order[:int(sys.argv[6]) if len(sys.argv) > 6 else 15]:
    if n[j] < 2:
        break
    print(f"  {names[j]}: {n[j]:.1f} mm, dx {d[j, 0]:.1f} dy {d[j, 1]:.1f} dz {d[j, 2]:.1f}")
# sag (distance from the bind-pose tail) of the moved joints, base -> new (IDLE: the bind pose is the animated pose)
if run == "IDLE":
    tails = np.array([j["tail"] for j in springs["joints"]], float) * 1000
    for j in order[:int(sys.argv[6]) if len(sys.argv) > 6 else 15]:
        if n[j] < 2:
            break
        print(f"  sag {names[j]}: {np.linalg.norm(ma[j] - tails[j]):.1f} -> {np.linalg.norm(mb[j] - tails[j]):.1f} mm")
