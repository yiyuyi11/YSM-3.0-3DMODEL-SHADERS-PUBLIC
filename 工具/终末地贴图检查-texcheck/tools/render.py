#!/usr/bin/env python3
"""render.py <dump dir> <out.png> <label> [atlas file ...]: textured offline renders of a TexDump dump (thumb/ files):
full body front and back and a face close-up, idle pose at t=0, once per atlas given (default: the full-resolution
atlas.rgba; e.g. atlas_bc7_L0.rgba for the BC7 copy). Uses tools/onboard/thumb.py's posing and the fpbench rasteriser.
"""
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/tools/onboard"))
import thumb  # noqa: E402


def read_rgba(path):
    raw = np.fromfile(path, np.uint8)
    w, h = np.frombuffer(raw[:8].tobytes(), "<i4")
    return raw[8:].reshape(h, w, 4)


def main():
    dump, out, label = sys.argv[1:4]
    atlases = sys.argv[4:] or ["atlas.rgba"]
    tdir = os.path.join(dump, "thumb")
    m = thumb.loco.Model(tdir)
    import json
    clips = json.load(open(os.path.join(tdir, "main.json"), encoding="utf-8"))["animations"]
    uv = np.fromfile(os.path.join(tdir, "uv.bin"), "<f4").reshape(-1, 2)
    w = thumb.pose(m, clips.get("idle"), 0.0)
    head = m.index.get("Head", m.index.get("Bip001_Head", 0))
    hc = w[head][:3, :3] @ m.pivot[head] + w[head][:3, 3]
    body = m.index.get("UpBody", 0)
    bc = w[body][:3, :3] @ m.pivot[body] + w[body][:3, 3]
    bc[1] *= 0.8
    shots = [("front", bc, 1.25, (300, 420)), ("rear", bc, 1.25, (300, 420)), ("face", hc + np.array([0, 1.5, 0]),
                                                                                  0.22, (420, 420))]
    rows = []
    for name in atlases:
        a = read_rgba(name if os.path.isabs(name) else os.path.join(dump, name))
        row = []
        for view, center, half, size in shots:
            im = thumb.render(m, w, "face" if view == "face" else view, center, half, size, (uv, a))
            ImageDraw.Draw(im).text((4, 4), f"{view} {os.path.basename(name)}", fill=(230, 230, 230))
            row.append(im)
        rows.append(row)
    width = sum(im.width for im in rows[0])
    height = max(im.height for im in rows[0])
    sheet = Image.new("RGB", (width, height * len(rows) + 18), (20, 20, 24))
    ImageDraw.Draw(sheet).text((4, 3), label, fill=(240, 240, 240))
    for r, row in enumerate(rows):
        x = 0
        for im in row:
            sheet.paste(im, (x, 18 + r * height))
            x += im.width
    sheet.save(out)
    print(out)


if __name__ == "__main__":
    main()
