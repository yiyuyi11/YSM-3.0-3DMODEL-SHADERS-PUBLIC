"""legsurf.py <full model.pb> <poses (file or FIFO)> <mode walk|sit> <out.json>: rendered-surface leg penetration of a
ReplayClothMetrics pose dump (YSM_SPRING_REPLAY_POSES, the main-rate run).

Cloth = mesh vertices with >= 25% of their weight on simulated bones (spring joints' bones and their subtrees), skinned
with the simulated poses and pushed out of the body proxy as the renderer does (SpringBones push_share/allowance/
capsules/margin). Leg surface = per leg segment (thigh LeftLeg->LeftLowerLeg, calf LeftLowerLeg->LeftFoot, both sides)
the outermost radius of the segment's own skin vertices (dominant bone, no simulated weight) in its rest frame, binned
by height along the bone and angle around it (cylindrical height map). Per frame each cloth vertex goes into each
segment's rest frame; depth = skin radius - its radius (thigh 10-100% of the bone, calf 0-95%). A vertex clips when it
is deeper than at rest by more than 5 mm (and inside the skin); same with the animated poses (no physics) for
reference. Windows (frame end times): walk 1.25-3.0 s, run 3.75-5.0 s, idle 0.25-1.0 s, stop 5.75-7.25 s, land
7.85-9.35 s; sit mode: seated 1.0-9.35 s, held 8.35-9.35 s.
"""
import json
import struct
import sys

import numpy as np

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread  # noqa: E402

TB, AB = 28, 36           # bins along the bone (-0.2..1.2) and around it
T0, T1 = -0.2, 1.2
EVAL = {"thigh": (0.1, 1.0), "calf": (0.0, 0.95)}
THR = (0.005, 0.01, 0.02)


def read_poses(path):
    with open(path, "rb") as f:
        raw = f.read()
    count = struct.unpack("<I", raw[:4])[0]
    order = np.frombuffer(raw[4:4 + 4 * count], "<u4").astype(int)
    body = np.frombuffer(raw[4 + 4 * count:], "<f4")
    per = 1 + count * 32
    steps = body.size // per
    body = body[:steps * per].reshape(steps, per)
    return order, body[:, 0].astype("f8"), body[:, 1:].reshape(steps, count, 2, 4, 4)  # [s, baked, w, col, row]


def main():
    pb, poses, mode, out = sys.argv[1:5]
    m = pbread.load(pb)
    bones, mesh, sp = m["bones"], m["mesh"], m["springs"]
    names = [b["name"] for b in bones]
    index = {n: i for i, n in enumerate(names)}
    parent = np.array([index.get(b["parent"], -1) if b["parent"] else -1 for b in bones])
    pivot = np.array([b["pivot"] if len(b["pivot"]) == 3 else [0, 0, 0] for b in bones], "f8") / 16
    nb = len(bones)
    children = [[] for _ in range(nb)]
    for i, p in enumerate(parent):
        if p >= 0:
            children[p].append(i)

    def subtree(r):
        out_, st = [], [r]
        while st:
            b = st.pop()
            out_.append(b)
            st.extend(children[b])
        return out_

    sim = np.zeros(nb, bool)
    for j in sp["joints"]:
        sim[subtree(j["bone"])] = True
    P = mesh["positions"].astype("f8")
    J = mesh["joints"].astype(int)
    W = mesh["weights"].astype("f8")
    W = W / np.maximum(W.sum(1, keepdims=True), 1e-12)
    wsim = (W * sim[J]).sum(1)
    # cloth hung from the head or the arms (hair, sleeves) is left out: the replay keeps the arms in the bind pose
    trunk = sim.copy()
    for n in ("AllHead", "Head", "LeftArm", "RightArm"):
        if n in index:
            trunk[subtree(index[n])] = False
    wtrunk = (W * trunk[J]).sum(1)
    dom = J[np.arange(len(J)), W.argmax(1)]
    domw = W.max(1)
    hip_y = pivot[index["DownBody"], 1] if "DownBody" in index else pivot[index["LeftLeg"], 1]
    cloth = np.nonzero((wtrunk >= 0.25) & (P[:, 1] < hip_y + 0.05))[0]

    # leg segments
    segs = []
    for side in ("Left", "Right"):
        for part, bone, nxt in (("thigh", side + "Leg", side + "LowerLeg"), ("calf", side + "LowerLeg", side + "Foot")):
            b, c = index[bone], index[nxt]
            o, e = pivot[b], pivot[c]
            axis = e - o
            L = np.linalg.norm(axis)
            a = axis / L
            fwd = np.array([0.0, 0.0, -1.0])
            u = fwd - a * (fwd @ a)
            u /= np.linalg.norm(u)
            v = np.cross(a, u)
            # own skin: dominant bone b, or a non-simulated, non-humanoid descendant of b not under the next segment
            own = np.zeros(nb, bool)
            below = set(subtree(c))
            for x in subtree(b):
                if x not in below and not sim[x]:
                    own[x] = True
            own[b] = True
            sel = np.nonzero(own[dom] & (domw >= 0.5) & (wsim < 0.05))[0]
            d = P[sel] - o
            t = d @ a / L
            rr = np.linalg.norm(d - np.outer(d @ a, a), axis=1)
            th = np.arctan2(d @ v, d @ u)
            ti = np.clip(((t - T0) / (T1 - T0) * TB).astype(int), 0, TB - 1)
            ai = ((th + np.pi) / (2 * np.pi) * AB).astype(int) % AB
            g = np.full((TB, AB), -1.0)
            np.maximum.at(g, (ti, ai), rr)
            g[g < 0] = np.nan
            # fill holes: around first (circular), then along
            import warnings
            warnings.simplefilter("ignore", RuntimeWarning)
            for _ in range(AB):
                if not np.isnan(g).any():
                    break
                fill = np.nanmean(np.stack([np.roll(g, 1, 1), np.roll(g, -1, 1)]), 0)
                hole = np.isnan(g) & ~np.isnan(fill)
                if not hole.any():
                    break
                g[hole] = fill[hole]
            for _ in range(TB):
                if not np.isnan(g).any():
                    break
                up_, dn_ = np.roll(g, 1, 0), np.roll(g, -1, 0)
                up_[0] = np.nan
                dn_[-1] = np.nan
                fill = np.nanmean(np.stack([up_, dn_]), 0)
                hole = np.isnan(g) & ~np.isnan(fill)
                g[hole] = fill[hole]
            segs.append({"name": side[0] + " " + part, "part": part, "bone": b, "o": o, "a": a, "u": u, "v": v,
                         "L": L, "grid": np.nan_to_num(g, nan=0.0), "nverts": int(len(sel))})

    def depth_of(seg, x):
        d = x - seg["o"]
        al = d @ seg["a"]
        t = al / seg["L"]
        rr = np.linalg.norm(d - np.outer(al, seg["a"]), axis=1)
        th = np.arctan2(d @ seg["v"], d @ seg["u"])
        ft = np.clip((t - T0) / (T1 - T0) * TB - 0.5, 0, TB - 1.0001)
        fa = ((th + np.pi) / (2 * np.pi) * AB - 0.5) % AB
        t0 = ft.astype(int)
        a0 = fa.astype(int) % AB
        a1 = (a0 + 1) % AB
        wt = ft - t0
        wa = fa - np.floor(fa)
        g = seg["grid"]
        r_skin = ((1 - wt) * ((1 - wa) * g[t0, a0] + wa * g[t0, a1]) +
                  wt * ((1 - wa) * g[t0 + 1, a0] + wa * g[t0 + 1, a1]))
        lo, hi = EVAL[seg["part"]]
        ok = (t >= lo) & (t <= hi)
        return np.where(ok, r_skin - rr, -1.0)

    # rest depth of every cloth vertex in every segment
    Pc = P[cloth]
    rest = np.stack([depth_of(s, Pc) for s in segs])  # [seg, v]
    rest_max = np.maximum(rest, 0.0)

    order, times, mats = read_poses(poses)
    nb_baked = len(order)
    aff = np.zeros((len(times), nb, 2, 3, 4), "f4")
    # mats [s, baked, w, col, row] -> [s, bone, w, row, col]
    aff[:, order] = np.transpose(mats, (0, 1, 2, 4, 3))[:, :, :, :3, :]
    del mats
    Jc, Wc = J[cloth], W[cloth]
    Ph = np.concatenate([Pc, np.ones((len(cloth), 1))], 1)
    share = sp["push_share"]
    has_push = share.size == len(P) and len(sp["body"]) > 0
    if has_push:
        psh, pal, pmask = share[cloth], sp["push_allowance"][cloth], sp["push_capsules"][cloth].astype(np.int64)
        pmar = sp["push_margin"][cloth] if sp["push_margin"].size else np.zeros(len(cloth))

    def push_out(step, x):
        if not has_push:
            return x
        x = x.copy()
        for c, cap in enumerate(sp["body"]):
            sel = np.nonzero(((pmask >> c) & 1).astype(bool) & (psh > 0))[0]
            if sel.size == 0:
                continue
            M = aff[step, cap["bone"], 0].astype("f8")
            h = M[:, :3] @ cap["head"] + M[:, 3]
            axis = M[:, :3] @ cap["tail"] + M[:, 3] - h
            ls = axis @ axis
            d = x[sel] - h
            tt = np.clip(d @ axis / ls, 0, 1) if ls > 1e-12 else np.zeros(sel.size)
            o = d - tt[:, None] * axis
            limit = cap["radius"] + (cap["tail_radius"] - cap["radius"]) * tt - pal[sel]
            dist = np.linalg.norm(o, axis=1)
            ok = (limit > 0) & (dist < limit) & (dist > 1e-6)
            excess = limit - dist
            ramp = 2 * pmar[sel]
            s = np.where(ramp > 0, np.clip(excess / np.maximum(ramp, 1e-12), 0, 1), 1)
            excess = np.where(excess < ramp, excess * s * s * (3 - 2 * s), excess)
            move = np.where(ok, excess / np.maximum(dist, 1e-12) * psh[sel], 0)
            x[sel] += o * move[:, None]
        return x

    def skin(step, w):
        A = aff[step, Jc, w].astype("f8")  # [v, k, 3, 4]
        x = np.einsum("vkrc,vc->vkr", A, Ph)
        return (x * Wc[:, :, None]).sum(1)

    def to_rest(step, seg, x):
        M = aff[step, seg["bone"], 0].astype("f8")
        R, tr = M[:, :3], M[:, 3]
        return np.linalg.solve(R, (x - tr).T).T

    n = len(times)
    nthr = len(THR)
    res_frames = {k: np.zeros((n, nthr), bool) for k in ("sim", "anim")}
    res_deep = {k: np.zeros(n) for k in ("sim", "anim")}
    res_count = {k: np.zeros(n) for k in ("sim", "anim")}
    seg_deep = {k: np.zeros((n, len(segs))) for k in ("sim", "anim")}
    vert_hits = np.zeros(len(cloth))
    import os
    passes = (("sim", 0), ("anim", 1)) if os.environ.get("LEG_ANIM", "0") == "1" else (("sim", 0),)
    for s in range(n):
        for k, w in passes:
            x = skin(s, w)
            if k == "sim":
                x = push_out(s, x)
            ex_all = np.full(len(cloth), -1.0)
            for si, seg in enumerate(segs):
                d = depth_of(seg, to_rest(s, seg, x))
                ex = np.where(d > 0, d - rest_max[si], -1.0)
                seg_deep[k][s, si] = ex.max()
                ex_all = np.maximum(ex_all, ex)
            res_deep[k][s] = ex_all.max()
            res_frames[k][s] = [ex_all.max() > t for t in THR]
            res_count[k][s] = (ex_all > THR[0]).sum()
            if k == "sim":
                vert_hits += ex_all > THR[0]

    if mode == "walk":
        windows = {"idle": (0.25, 1.0), "walk": (1.25, 3.0), "run": (3.75, 5.0), "turn": (5.0, 5.75),
                   "stop": (5.75, 7.25), "land": (7.85, 9.35)}
    else:
        windows = {"seated": (1.0, 9.35), "held": (8.35, 9.35)}
    res = {"cloth_vertices": int(len(cloth)), "segments": {s["name"]: s["nverts"] for s in segs},
           "rest_inside": int((rest > THR[0]).any(0).sum()), "windows": {}}
    for wname, (a, b) in windows.items():
        sel = (times > a) & (times <= b)
        if not sel.any():
            continue
        row = {}
        for k in ("sim", "anim"):
            row[k] = {"pct": [round(100 * float(res_frames[k][sel, i].mean()), 1) for i in range(nthr)],
                      "deepest_cm": round(100 * float(res_deep[k][sel].max()), 2),
                      "verts_mean": round(float(res_count[k][sel].mean()), 1),
                      "verts_max": int(res_count[k][sel].max()),
                      "by_seg_cm": {segs[i]["name"]: round(100 * float(seg_deep[k][sel, i].max()), 2)
                                    for i in range(len(segs))}}
        res["windows"][wname] = row
    # which bones the clipping vertices hang on (dominant simulated bone), sim
    hit = np.nonzero(vert_hits > 0)[0]
    by_bone = {}
    for vi in hit:
        v = cloth[vi]
        ks = [k for k in range(4) if sim[J[v, k]]]
        bb = J[v, max(ks, key=lambda k: W[v, k])] if ks else dom[v]
        by_bone[names[bb]] = by_bone.get(names[bb], 0) + float(vert_hits[vi])
    res["clip_bones"] = sorted(((round(c / n, 2), b) for b, c in by_bone.items()), reverse=True)[:12]
    json.dump(res, open(out, "w"), ensure_ascii=False)


if __name__ == "__main__":
    main()
