"""legfit.py <full pb>: per leg segment, skin radius (max/median over angle) along the bone vs the body capsule and the
chain colliders on that bone, and which body capsules the cloth vertices' push-out mask holds."""
import sys, numpy as np
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread
pb = sys.argv[1]
m = pbread.load(pb)
bones, mesh, sp = m["bones"], m["mesh"], m["springs"]
names = [b["name"] for b in bones]; index = {n: i for i, n in enumerate(names)}
parent = np.array([index.get(b["parent"], -1) if b["parent"] else -1 for b in bones])
pivot = np.array([b["pivot"] if len(b["pivot"]) == 3 else [0, 0, 0] for b in bones], "f8") / 16
nb = len(bones); children = [[] for _ in range(nb)]
for i, p in enumerate(parent):
    if p >= 0: children[p].append(i)
def subtree(r):
    o, st = [], [r]
    while st:
        b = st.pop(); o.append(b); st.extend(children[b])
    return o
sim = np.zeros(nb, bool)
for j in sp["joints"]: sim[subtree(j["bone"])] = True
P = mesh["positions"].astype("f8"); J = mesh["joints"].astype(int); W = mesh["weights"].astype("f8")
W /= np.maximum(W.sum(1, keepdims=True), 1e-12)
wsim = (W * sim[J]).sum(1); dom = J[np.arange(len(J)), W.argmax(1)]; domw = W.max(1)
# collider head/tail from raw pb
buf = memoryview(open(pb, "rb").read()); top = pbread.group(buf); g = pbread.group(top[5][0][1])
cols = []
for w, v in g.get(2, []):
    c = pbread.group(v)
    cols.append((pbread.scalar_int(c, 1), pbread.floats(c.get(2, [])), pbread.floats(c.get(3, [])), pbread.scalar_float(c, 4), pbread.scalar_int(c, 5)))
for side in ("Left", "Right")[:1]:
    for bone, nxt in ((side + "Leg", side + "LowerLeg"), (side + "LowerLeg", side + "Foot")):
        b, c = index[bone], index[nxt]
        o, e = pivot[b], pivot[c]; L = np.linalg.norm(e - o); a = (e - o) / L
        own = np.zeros(nb, bool); below = set(subtree(c))
        for x in subtree(b):
            if x not in below and not sim[x]: own[x] = True
        sel = np.nonzero(own[dom] & (domw >= 0.5) & (wsim < 0.05))[0]
        d = P[sel] - o; t = d @ a / L; rr = np.linalg.norm(d - np.outer(d @ a, a), axis=1)
        print(f"{bone}: L {L:.3f}, {len(sel)} skin verts")
        caps = [cp for cp in sp["body"] if cp["bone"] == b]
        ccols = [cc for cc in cols if cc[0] == b and cc[4] == 0]
        for t0 in np.arange(0.0, 1.0, 0.1):
            s = (t >= t0) & (t < t0 + 0.1)
            if not s.any(): continue
            p = o + a * L * (t0 + 0.05)
            # axis offset of skin centre
            ctr = P[sel[s]].mean(0)
            line = f"  t {t0:.1f}: skin r max {rr[s].max():.3f} p90 {np.percentile(rr[s], 90):.3f} med {np.median(rr[s]):.3f}"
            for cp in caps:
                h, tl = cp["head"], cp["tail"]; ax = tl - h; tt = np.clip((p - h) @ ax / (ax @ ax), 0, 1)
                q = h + tt * ax; line += f" | body r {cp['radius'] + (cp['tail_radius'] - cp['radius']) * tt:.3f} off {np.linalg.norm(p - q):.3f}"
            best = None
            for cc in ccols:
                h, tl = cc[1], cc[2]; ax = tl - h; ls = ax @ ax
                tt = np.clip((p - h) @ ax / ls, 0, 1) if ls > 1e-12 else 0
                q = h + tt * ax; dd = np.linalg.norm(p - q)
                if best is None or dd - cc[3] < best[0] - best[1]: best = (dd, cc[3])
            if best: line += f" | coll r {best[1]:.3f} off {best[0]:.3f}"
            print(line)
cloth = np.nonzero(wsim >= 0.25)[0]
mask = sp["push_capsules"][cloth] if sp["push_capsules"].size else np.zeros(0, int)
share = sp["push_share"][cloth] if sp["push_share"].size else np.zeros(0)
print("cloth verts", len(cloth), "with push", int((share > 0).sum()))
for ci, cp in enumerate(sp["body"]):
    n = int((((mask >> ci) & 1) > 0).sum()) if mask.size else 0
    if n: print("  body", ci, names[cp["bone"]], "mask verts", n)
if share.size:
    print("  allowance pct 50/90/max", np.percentile(sp["push_allowance"][cloth][share > 0], [50, 90, 100]).round(3),
          "share med", np.median(share[share > 0]).round(2), "margin med", np.median(sp["push_margin"][cloth][share > 0]).round(3) if sp["push_margin"].size else None)
print("joints hit r:", sorted(set(round(j["hit_radius"], 3) for j in sp["joints"])))
