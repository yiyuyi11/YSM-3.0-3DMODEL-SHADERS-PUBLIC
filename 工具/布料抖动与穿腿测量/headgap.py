"""headgap.py [pb ...]: island particles whose joint's head (bone pivot) is not at the parent particle's tail (the
nearest joint above), as the island assumes: count, worst gap and the share of gaps > 5 mm per model."""
import glob
import os
import sys

sys.path.insert(0, "/tmp/cj")
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import numpy as np
from jit import load_model

paths = sys.argv[1:] or sorted(glob.glob("/tmp/cj/pb/*.pb"))
for path in paths:
    bones, s = load_model(path)
    names = [b["name"] for b in bones]
    idx = {n: i for i, n in enumerate(names)}
    parent = [idx.get(b["parent"], -1) if b["parent"] else -1 for b in bones]
    jb = {j["bone"]: k for k, j in enumerate(s["joints"])}
    joints = s["joints"]
    # island membership: grouped joints and every joint below one (links ignored)
    def owner(b):
        while b >= 0:
            if b in jb:
                return jb[b]
            b = parent[b]
        return -1
    member = [j["group"] != 0 for j in joints]
    changed = True
    while changed:
        changed = False
        for k, j in enumerate(joints):
            a = owner(parent[j["bone"]])
            if not member[k] and a >= 0 and member[a]:
                member[k] = True
                changed = True
    gaps = []
    for k, j in enumerate(joints):
        if not member[k]:
            continue
        a = owner(parent[j["bone"]])
        if a < 0 or not member[a]:
            continue
        head = np.array(bones[j["bone"]]["pivot"]) / 16
        gaps.append((np.linalg.norm(head - np.array(joints[a]["tail"])), names[j["bone"]]))
    if gaps:
        g = np.array([x for x, _ in gaps])
        worst = max(gaps)
        print(f"{os.path.basename(path)[:-3]}: {len(gaps)} child particles, {int((g > 0.005).sum())} with head gap > 5 mm, "
              f"worst {worst[0] * 1000:.0f} mm ({worst[1]})")
