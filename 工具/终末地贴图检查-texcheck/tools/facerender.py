#!/usr/bin/env python3
"""facerender.py <dump dir> <out.png> <label>: face close-up of a TexDump dump as converted (left) and with the
triangles the renderer drops because of the face layer (right): every triangle with a vertex weighted to a bone (or a
descendant of one) whose parallel3 scale has an empty axis (Molang "" = 0 on every frame; the native pose traversal
skips such a bone and collapses each meshlet weighted to it). Triangle-level, so a lower bound of the meshlets lost."""
import json
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/tools/onboard"))
import thumb  # noqa: E402


def main():
    dump, out, label = sys.argv[1:4]
    tdir = os.path.join(dump, "thumb")
    m = thumb.loco.Model(tdir)
    clips = json.load(open(os.path.join(tdir, "main.json"), encoding="utf-8"))["animations"]
    layer = clips.get("parallel3", {}).get("bones", {})
    zero = set()
    for bone, ch in layer.items():
        sc = ch.get("scale")
        if isinstance(sc, list) and any(isinstance(v, str) and not v.strip() for v in sc):
            zero.add(bone)
    mark = np.array([n in zero for n in m.names])
    changed = True
    while changed:
        changed = False
        for i, p in enumerate(m.parent):
            if p >= 0 and mark[p] and not mark[i]:
                mark[i] = changed = True
    vert = (mark[m.joints] & (m.weights > 0)).any(axis=1)
    drop = vert[m.triangles].any(axis=1)
    raw = np.fromfile(os.path.join(tdir, "atlas.rgba"), np.uint8)
    w, h = np.frombuffer(raw[:8].tobytes(), "<i4")
    atlas = raw[8:].reshape(h, w, 4)
    uv = np.fromfile(os.path.join(tdir, "uv.bin"), "<f4").reshape(-1, 2)
    pose = thumb.pose(m, clips.get("idle"), 0.0)
    head = m.index.get("Head", 0)
    hc = pose[head][:3, :3] @ m.pivot[head] + pose[head][:3, 3] + np.array([0, 1.5, 0])
    shots = []
    all_tris = m.triangles
    for title, tris in (("as converted", all_tris), (f"renderer view: {int(drop.sum())} triangles dropped, "
                                                     f"{len(zero)} zero-scale bones", all_tris[~drop])):
        m.triangles = tris
        im = thumb.render(m, pose, "face", hc, 0.22, (420, 420), (uv, atlas))
        ImageDraw.Draw(im).text((4, 4), title, fill=(255, 255, 255))
        shots.append(im)
    m.triangles = all_tris
    sheet = Image.new("RGB", (840, 438), (20, 20, 24))
    ImageDraw.Draw(sheet).text((4, 3), label, fill=(240, 240, 240))
    for k, im in enumerate(shots):
        sheet.paste(im, (420 * k, 18))
    sheet.save(out)
    print(out, int(drop.sum()), sorted(zero))


if __name__ == "__main__":
    main()
