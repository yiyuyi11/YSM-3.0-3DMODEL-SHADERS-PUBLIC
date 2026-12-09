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


def main(pb, poses, mode='walk', out=None):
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

    return dict(locals())


def worst(state, which="sim", window=(1.25, 3.0), top=12):
    import numpy as np
    s_ = state
    times = s_["times"]
    sel = np.nonzero((times > window[0]) & (times <= window[1]))[0]
    best = (-1, -1.0, None)
    for s in sel:
        x = s_["skin"](s, 0 if which == "sim" else 1)
        if which == "sim":
            x = s_["push_out"](s, x)
        ex_all = np.full(len(s_["cloth"]), -1.0)
        seg_of = np.full(len(s_["cloth"]), -1)
        for si, seg in enumerate(s_["segs"]):
            d = s_["depth_of"](seg, s_["to_rest"](s, seg, x))
            ex = np.where(d > 0, d - s_["rest_max"][si], -1.0)
            seg_of = np.where(ex > ex_all, si, seg_of)
            ex_all = np.maximum(ex_all, ex)
        if ex_all.max() > best[1]:
            best = (s, ex_all.max(), (x, ex_all, seg_of))
    return best


def collider_list(pb):
    buf = memoryview(open(pb, "rb").read())
    top = pbread.group(buf)
    g = pbread.group(top[5][0][1])
    cols = []
    for w, v in g.get(2, []):
        c = pbread.group(v)
        cols.append({"bone": pbread.scalar_int(c, 1), "head": pbread.floats(c.get(2, [])).astype("f8"),
                     "tail": pbread.floats(c.get(3, [])).astype("f8"), "radius": pbread.scalar_float(c, 4),
                     "type": pbread.scalar_int(c, 5)})
    return cols


def skin_push(state, pb, margin=0.0, deep_share=0.5, all_cloth=False):
    """Replace the state's push-out by one that also pushes the cloth vertices out of the model's leg colliders (the
    skin-fitted cloth colliders on the thigh and calf bones), each vertex beyond its rest depth in them."""
    import numpy as np
    s_ = state
    names, index = s_["names"], s_["index"]
    legs = {index[n] for n in ("LeftLeg", "RightLeg", "LeftLowerLeg", "RightLowerLeg") if n in index}
    caps = [c for c in collider_list(pb) if c["type"] == 0 and c["bone"] in legs and c["radius"] > 0]
    cloth = s_["cloth"]
    Pc = s_["Pc"]
    sp = s_["sp"]
    share0 = sp["push_share"][cloth] if sp["push_share"].size else np.zeros(len(cloth))
    share = np.where(all_cloth, 1.0, share0) if all_cloth else share0
    deep = np.zeros((len(caps), len(cloth)))
    for k, c in enumerate(caps):
        h, t = c["head"], c["tail"]
        ax = t - h
        ls = ax @ ax
        d = Pc - h
        tt = np.clip(d @ ax / ls, 0, 1) if ls > 1e-12 else np.zeros(len(cloth))
        dist = np.linalg.norm(d - tt[:, None] * ax, axis=1)
        deep[k] = c["radius"] + margin - dist
    use = (deep < deep_share * (np.array([c["radius"] for c in caps])[:, None] + margin)) & (share[None, :] > 0)
    allow = np.maximum(np.max(np.where(use, np.maximum(deep, 0), 0), axis=0), 0) + 2e-4
    old_push = s_["push_out"]
    aff = s_["aff"]

    def push_out(step, x):
        x = old_push(step, x)
        x = x.copy()
        for k, c in enumerate(caps):
            sel = np.nonzero(use[k])[0]
            if sel.size == 0:
                continue
            M = aff[step, c["bone"], 0].astype("f8")
            h = M[:, :3] @ c["head"] + M[:, 3]
            axis = M[:, :3] @ c["tail"] + M[:, 3] - h
            ls = axis @ axis
            d = x[sel] - h
            tt = np.clip(d @ axis / ls, 0, 1) if ls > 1e-12 else np.zeros(sel.size)
            o = d - tt[:, None] * axis
            limit = c["radius"] + margin - allow[sel]
            dist = np.linalg.norm(o, axis=1)
            ok = (limit > 0) & (dist < limit) & (dist > 1e-6)
            move = np.where(ok, (limit - dist) / np.maximum(dist, 1e-12) * share[sel], 0)
            x[sel] += o * move[:, None]
        return x
    s_["push_out"] = push_out
    return len(caps), int(use.any(0).sum())


def windows_of(state, mode="walk", thr=(0.005, 0.01, 0.02)):
    import numpy as np
    s_ = state
    times = s_["times"]
    n = len(times)
    deep = np.zeros(n)
    cnt = np.zeros(n)
    for s in range(n):
        x = s_["push_out"](s, s_["skin"](s, 0))
        ex_all = np.full(len(s_["cloth"]), -1.0)
        for si, seg in enumerate(s_["segs"]):
            d = s_["depth_of"](seg, s_["to_rest"](s, seg, x))
            ex_all = np.maximum(ex_all, np.where(d > 0, d - s_["rest_max"][si], -1.0))
        deep[s] = ex_all.max()
        cnt[s] = (ex_all > thr[0]).sum()
    wins = ({"walk": (1.25, 3.0), "run": (3.75, 5.0)} if mode == "walk" else {"held": (8.35, 9.35)})
    out = {}
    for w, (a, b) in wins.items():
        sel = (times > a) & (times <= b)
        out[w] = "%.0f/%.0f%% %.1fcm %.0fv" % (100 * (deep[sel] > thr[0]).mean(), 100 * (deep[sel] > thr[1]).mean(),
                                           100 * max(deep[sel].max(), 0), cnt[sel].mean())
    return out
