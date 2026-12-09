"""inward.py <full pb> [weight]: per spring joint below the hips, how far in (toward the vertical body axis through the
hips, horizontally) the skinned vertices it drives (weight >= w on its bone) lie from its rest bone segment, max and p95,
vs its hit radius."""
import sys, numpy as np
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread
pb = sys.argv[1]; wmin = float(sys.argv[2]) if len(sys.argv) > 2 else 0.3
m = pbread.load(pb); bones, mesh, sp = m["bones"], m["mesh"], m["springs"]
names = [b["name"] for b in bones]; index = {n: i for i, n in enumerate(names)}
pivot = np.array([b["pivot"] if len(b["pivot"]) == 3 else [0, 0, 0] for b in bones], "f8") / 16
P = mesh["positions"].astype("f8"); J = mesh["joints"].astype(int); W = mesh["weights"].astype("f8")
W /= np.maximum(W.sum(1, keepdims=True), 1e-12)
hip = pivot[index["DownBody"]] if "DownBody" in index else pivot[index["LeftLeg"]]
rows = []
for j in sp["joints"]:
    b = j["bone"]; h = pivot[b]; t = np.array(j["tail"], "f8")
    if t[1] > hip[1] or h[1] > hip[1] + 0.1: continue
    w = (W * (J == b)).sum(1)
    sel = np.nonzero(w >= wmin)[0]
    if len(sel) < 3: continue
    ax = t - h; ls = ax @ ax
    s = np.clip((P[sel] - h) @ ax / ls, 0, 1)
    q = h + s[:, None] * ax
    off = P[sel] - q
    # inward: toward the vertical axis through the hips, horizontal
    radial = q[:, [0, 2]] - hip[[0, 2]]
    rn = radial / np.maximum(np.linalg.norm(radial, axis=1, keepdims=True), 1e-9)
    inward = -(off[:, 0] * rn[:, 0] + off[:, 2] * rn[:, 1])
    rows.append((names[b], len(sel), j["hit_radius"], inward.max(), np.percentile(inward, 95), np.linalg.norm(off, axis=1).max()))
for r in rows:
    print(f"{r[0]:40s} n {r[1]:5d} hit {r[2]:.3f} inward max {r[3]:.3f} p95 {r[4]:.3f} | any max {r[5]:.3f}")
