"""legmap.py [pb ...]: which bone the replay's leg attributes actually turn (SpringHarness::Attribute indexed by the
original bone index while the state reads attributes by baked, depth-first index)."""
import glob
import os
import sys

sys.path.insert(0, "/tmp/cj")
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
from jit import load_model

bad = 0
paths = sys.argv[1:] or sorted(glob.glob("/tmp/cj/pb/*.pb"))
for path in paths:
    bones, _ = load_model(path)
    names = [b["name"] for b in bones]
    idx = {n: i for i, n in enumerate(names)}
    children = [[] for _ in bones]
    roots = []
    for i, b in enumerate(bones):
        if b["parent"]:
            children[idx[b["parent"]]].append(i)
        else:
            roots.append(i)
    order = []
    stack = list(reversed(roots))
    while stack:
        i = stack.pop()
        order.append(i)
        stack.extend(reversed(children[i]))
    hit = {n: names[order[idx[n]]] for n in ("LeftLeg", "RightLeg", "LeftLowerLeg", "RightLowerLeg") if n in idx}
    wrong = {k: v for k, v in hit.items() if k != v}
    if wrong:
        bad += 1
    print(os.path.basename(path)[:-3], "OK" if not wrong else f"WRONG {wrong}")
print(bad, "of", len(paths), "models turn other bones")
