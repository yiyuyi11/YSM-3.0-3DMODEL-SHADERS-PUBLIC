"""gaps.py <pb> <trace.npz> <joint> [t0 t1]: per frame of a JIT_TRACE dump, the joint's tail (and its offset from the
animated tail) and its gap to each capsule of its chain (distance to the axis - radius - hit radius; rest poses: only
for still runs, colliders on simulated bones are skipped) and to its backstop capsule."""
import sys

import numpy as np

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread  # noqa: E402

pb, npz, joint = sys.argv[1:4]
t0, t1 = (float(sys.argv[4]), float(sys.argv[5])) if len(sys.argv) > 5 else (8.0, 8.1)
top = pbread.fields(memoryview(open(pb, "rb").read()))
names = []
for f, w, v in top:
    if f == 1:
        g = pbread.group(v)
        names.append(bytes(g[1][0][1]).decode())
g = pbread.group([v for f, w, v in top if f == 5][0])
joints = [pbread.group(v) for w, v in g[1]]
cols = [pbread.group(v) for w, v in g[2]]
chains = [pbread.group(v) for w, v in g[3]]
body = [pbread.group(v) for w, v in g.get(4, [])]
ji = next(i for i, j in enumerate(joints) if names[pbread.scalar_int(j, 1)] == joint)
j = joints[ji]
hit = pbread.scalar_float(j, 3)
ids = [int(x) for x in pbread.ints(chains[pbread.scalar_int(j, 8)].get(1, []))]
d = np.load(npz)
k = list(d["names"]).index(joint)
t = d["times"]
sel = np.nonzero((t > t0) & (t <= t1))[0]
sim = d["sim"][:, k]
anim = d["anim"][:, k]


def seg_dist(p, a, b):
    ab = b - a
    s = np.clip(((p - a) @ ab) / max(ab @ ab, 1e-12), 0, 1)
    return np.linalg.norm(p - (a + s * ab[None] if p.ndim > 1 else a + s * ab), axis=-1)


caps = []
for c in ids:
    cg = cols[c]
    typ = pbread.scalar_int(cg, 5)
    head = pbread.floats(cg.get(2, []))
    tail = pbread.floats(cg.get(3, []))
    caps.append((names[pbread.scalar_int(cg, 1)], typ, head, tail, pbread.scalar_float(cg, 4)))
bs = pbread.scalar_int(j, 13)
print(joint, "hit", round(hit, 4), "anim tail", np.round(anim[sel[0]], 4))
rows = []
for name, typ, head, tail, radius in caps:
    if typ != 0:
        continue
    gaps = np.array([seg_dist(sim[s], head, tail) - radius - hit for s in sel])
    ag = seg_dist(anim[sel[0]], head, tail) - radius - hit
    rows.append((gaps.min(), name, gaps, ag))
rows.sort(key=lambda r: r[0])
for mn, name, gaps, ag in rows[:5]:
    print(f"  {name:12s} animated gap {ag*1000:7.2f} mm; per frame mm:", np.round(gaps * 1000, 2))
if bs:
    bg = body[bs - 1]
    head = pbread.floats(bg.get(2, []))
    tail = pbread.floats(bg.get(3, []))
    allow = pbread.scalar_float(j, 14)
    minimum = seg_dist(anim[sel[0]], head, tail) - allow
    dist = np.array([seg_dist(sim[s], head, tail) for s in sel])
    print(f"  backstop {names[pbread.scalar_int(bg, 1)]}: minimum {minimum*1000:.1f} mm; distance - minimum per frame mm:",
          np.round((dist - minimum) * 1000, 2))
print("  tail step per frame mm:", np.round(np.linalg.norm(np.diff(sim[sel], axis=0), axis=1) * 1000, 2))
print("  tail - animated (mm):", np.round((sim[sel] - anim[sel])[:6] * 1000, 1).tolist())
