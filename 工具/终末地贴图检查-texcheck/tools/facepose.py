#!/usr/bin/env python3
"""facepose.py <dump dir> [clip] : evaluates the face layer clip (default parallel3) of a TexDump/LocoDump dump with
each face weight v.fe_* at 1 in turn (the others 0), poses the skeleton (YSM FK with position, rotation and scale), skins
the mesh and reports per material region (atlas uv) how far its vertices move from the idle pose and whether any
becomes NaN / collapses. Molang of the channels: linear sums, clamp/min/max, as the generator writes them."""
import json
import math
import os
import re
import sys

import numpy as np

sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/tools/onboard"))
import thumb  # noqa: E402

FUNCS = {"math.clamp": "_clamp", "math.min": "min", "math.max": "max", "math.abs": "abs", "math.sin": "_sin",
         "math.cos": "_cos", "math.sqrt": "math.sqrt", "math.floor": "math.floor", "math.mod": "_mod"}


def _clamp(x, a, b):
    return min(max(x, a), b)


def _sin(d):
    return math.sin(math.radians(d))


def _cos(d):
    return math.cos(math.radians(d))


def _mod(a, b):
    return math.fmod(a, b)

def compile_expr(e):
    if not isinstance(e, str):
        return lambda env: float(e)
    if not e.strip():
        return lambda env: 0.0
    s = e
    for k, v in FUNCS.items():
        s = s.replace(k, v)
    s = re.sub(r"\bv\.(\w+)", r"V.get('\1', 0.0)", s)
    s = re.sub(r"\bq(?:uery)?\.(\w+)", r"0.0", s)
    s = re.sub(r"\bysm\.(\w+)", r"0.0", s)
    try:
        code = compile(s, "<molang>", "eval")
    except SyntaxError:
        print("cannot evaluate:", e[:200])
        return lambda env: 0.0
    return lambda env: float(eval(code, {"_clamp": _clamp, "_sin": _sin, "_cos": _cos, "_mod": _mod, "math": math},
                                  {"V": env}))


def main():
    dump = sys.argv[1]
    clip_name = sys.argv[2] if len(sys.argv) > 2 else "parallel3"
    tdir = os.path.join(dump, "thumb")
    m = thumb.loco.Model(tdir)
    clips = json.load(open(os.path.join(tdir, "main.json"), encoding="utf-8"))["animations"]
    clip = clips[clip_name]["bones"]
    chans = {}
    variables = set()
    for bone, ch in clip.items():
        if bone not in m.index:
            print("clip bone not in skeleton:", bone)
            continue
        for kind in ("position", "rotation", "scale"):
            if kind not in ch:
                continue
            v = ch[kind]
            v = v if isinstance(v, list) else [v] * 3
            if any(isinstance(x, str) and ";" in x for x in v):
                continue  # driver scripts (Head)
            for x in v:
                if isinstance(x, str):
                    variables |= set(re.findall(r"v\.(fe_\w+)", x))
            chans.setdefault(bone, {})[kind] = [compile_expr(x) for x in v]
    uv = np.fromfile(os.path.join(tdir, "uv.bin"), "<f4").reshape(-1, 2)
    regions = json.load(open(os.path.join(dump, "regions.json")))
    aw = ah = None
    raw = np.fromfile(os.path.join(dump, "atlas.rgba"), np.uint8, count=8)
    aw, ah = np.frombuffer(raw.tobytes(), "<i4")

    def pose(env):
        rot, pos, scl = m.rest.copy(), np.zeros_like(m.rest), np.ones_like(m.rest)
        for bone, ch in chans.items():
            i = m.index[bone]
            if "rotation" in ch:
                k = np.array([f(env) for f in ch["rotation"]])
                rot[i] = m.rest[i] + np.radians([-k[0], -k[1], k[2]])
            if "position" in ch:
                pos[i] = [f(env) for f in ch["position"]]
            if "scale" in ch:
                scl[i] = [f(env) for f in ch["scale"]]
        w = np.zeros((len(m.names), 4, 4))
        for i in m.order:
            r = thumb.loco.rot_zyx(rot[i][None])[0] @ np.diag(scl[i])
            p = m.pivot[i]
            local = np.eye(4)
            local[:3, :3] = r
            local[:3, 3] = p + pos[i] * np.array([-1.0, 1, 1]) - r @ p
            w[i] = local if m.parent[i] < 0 else w[m.parent[i]] @ local
        mats = np.einsum("vk,vkij->vij", m.weights, w[m.joints])
        return np.einsum("vij,vj->vi", mats[:, :3, :3], m.positions) + mats[:, :3, 3], scl

    rest, _ = pose({})
    owner = np.full(len(uv), -1)
    names = []
    for r in regions:
        if r["region"] is None:
            continue
        x, y, w, h = r["region"]
        inside = (uv[:, 0] * aw >= x - 1) & (uv[:, 0] * aw <= x + w + 1) & (uv[:, 1] * ah >= y - 1) & \
                 (uv[:, 1] * ah <= y + h + 1)
        owner[inside & (owner < 0)] = len(names)
        names.append(r["name"])
    print(f"{clip_name}: {len(chans)} bones, variables {sorted(variables)}")
    worst = []
    for var in sorted(variables):
        p, scl = pose({var: 1.0})
        d = np.linalg.norm(p - rest, axis=1) * m.bpp * 100  # cm
        nan = ~np.isfinite(p).all(axis=1)
        zero = [m.names[i] for i in range(len(m.names)) if np.min(np.abs(scl[i])) < 1e-3]
        per = {}
        for k, n in enumerate(names):
            sel = owner == k
            if sel.any():
                per[n] = (round(float(np.nanmax(d[sel])), 2), int(nan[sel].sum()))
        moved = {n: v for n, v in per.items() if v[0] > 0.05 or v[1]}
        print(f"  {var}=1: max {np.nanmax(d):.2f} cm, NaN {int(nan.sum())}, zero-scale {zero} {moved}")
        worst.append((float(np.nanmax(d)), var))
    print("largest:", sorted(worst, reverse=True)[:5])


if __name__ == "__main__":
    main()
