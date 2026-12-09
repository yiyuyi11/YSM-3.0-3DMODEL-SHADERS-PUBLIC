#!/usr/bin/env python3
"""facescan.py <dump dir> [label]: what the renderer hides of a converted humanoid because of its face layer.

YSM's native pose traversal skips a bone whose scale has a zero axis, with its whole subtree, and every meshlet with a
vertex weighted to a skipped joint collapses (model_state_impl.inc, render_impl.inc, gpu_skin.cc). From the dump's
parallel3 (face layer) this lists
- bones with an empty scale axis (Molang "" = 0: zero on every frame),
- bones the layer can scale to 0 on purpose ("hide": math.clamp(1 - 4 * (...), 0, 1)),
and per material region (atlas uv) the vertices / triangles weighted to a bone skipped always (empty axes) or when
hidden, as a lower bound of what disappears. Prints one JSON line."""
import json
import os
import sys

import numpy as np


def main():
    dump = sys.argv[1]
    label = sys.argv[2] if len(sys.argv) > 2 else os.path.basename(dump.rstrip("/"))
    tdir = os.path.join(dump, "thumb")
    model = json.load(open(os.path.join(tdir, "model.json")))
    names = [b["name"] for b in model["bones"]]
    index = {n: i for i, n in enumerate(names)}
    parent = [index.get(b["parent"], -1) if b["parent"] else -1 for b in model["bones"]]
    clips = json.load(open(os.path.join(tdir, "main.json"), encoding="utf-8"))["animations"]
    layer = clips.get("parallel3", {}).get("bones", {})
    empty, hide = [], []
    for bone, ch in layer.items():
        sc = ch.get("scale")
        if sc is None:
            continue
        sc = sc if isinstance(sc, list) else [sc] * 3
        if any(isinstance(v, str) and not v.strip() for v in sc):
            empty.append(bone)
        elif any(isinstance(v, str) and "math.clamp(1 - 4 *" in v and v.replace(" ", "").endswith(",0,1)")
                 for v in sc):
            hide.append(bone)
    c = model["counts"]
    nf = c["positions"] + c["normals"] + c["weights"]
    raw = np.fromfile(os.path.join(tdir, "mesh.bin"), "<f4", count=nf)
    weights = raw[c["positions"] + c["normals"]:].reshape(-1, 4)
    ints = np.fromfile(os.path.join(tdir, "mesh.bin"), "<i4", offset=4 * nf)
    joints = ints[:c["joints"]].reshape(-1, 4)
    tris = ints[c["joints"]:c["joints"] + c["triangles"]].reshape(-1, 3)
    uv = np.fromfile(os.path.join(tdir, "uv.bin"), "<f4").reshape(-1, 2)
    aw, ah = np.frombuffer(open(os.path.join(dump, "atlas.rgba"), "rb").read(8), "<i4")
    regions = json.load(open(os.path.join(dump, "regions.json")))
    owner = np.full(len(uv), -1)
    rnames = []
    for r in regions:
        if r["region"] is None or r["name"] in rnames:
            continue
        x, y, w, h = r["region"]
        inside = (uv[:, 0] * aw >= x - 1) & (uv[:, 0] * aw <= x + w + 1) & (uv[:, 1] * ah >= y - 1) & \
                 (uv[:, 1] * ah <= y + h + 1)
        owner[inside & (owner < 0)] = len(rnames)
        rnames.append(r["name"])

    def subtree(bones):
        mark = np.zeros(len(names), bool)
        for b in bones:
            if b in index:
                mark[index[b]] = True
        changed = True
        while changed:
            changed = False
            for i, p in enumerate(parent):
                if p >= 0 and mark[p] and not mark[i]:
                    mark[i] = changed = True
        return mark

    def hidden(bones):
        mark = subtree(bones)
        vert = (mark[joints] & (weights > 0)).any(axis=1)
        tri = vert[tris].any(axis=1)
        per = {}
        tri_owner = owner[tris[:, 0]]
        for k, n in enumerate(rnames):
            sel = tri_owner == k
            if sel.any() and tri[sel].any():
                per[n] = f"{int(tri[sel].sum())}/{int(sel.sum())}"
        return int(vert.sum()), per

    always_v, always = hidden(empty)
    hide_v, when_hidden = hidden(hide)
    print(json.dumps({"model": label, "empty_scale_bones": len(empty), "always_hidden_vertices": always_v,
                      "always_hidden_triangles": always, "hide_bones": hide, "hide_vertices": hide_v,
                      "hide_triangles": when_hidden, "empty": empty}))


if __name__ == "__main__":
    main()
