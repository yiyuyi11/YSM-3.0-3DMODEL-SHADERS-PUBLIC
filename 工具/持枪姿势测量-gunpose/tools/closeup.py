#!/usr/bin/env python3
"""GunPose harness (private): close-ups of the upper body holding the gun in chosen script tiles.

    python3 closeup.py <out.png> <class> <tile caption,...> <label=dump dir> [...]

Same simulation as gunsheet.py (gunsim script, final.json of each dump); tiles rendered at 420x420 framed on the
chest from four views (front, side, three-quarter, from above).
"""
import math
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheet as G  # noqa: E402

tac, loco = G.tac, G.loco
VIEWS = (("front", (-90, 0)), ("side", (0, 0)), ("3/4", (-45, 0)), ("above", (-90, -50)))


def view_matrix(yaw_deg, tilt_deg):
    """Rotation that turns the model about y by yaw, then tips it about z (the side camera's horizontal screen axis)
    by tilt; tac.render's side camera sits at +x looking at -x (yaw -90: the model's front faces it; tilt < 0: seen
    from above)."""
    y, p = math.radians(yaw_deg), math.radians(tilt_deg)
    ry = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
    rz = np.array([[math.cos(p), -math.sin(p), 0], [math.sin(p), math.cos(p), 0], [0, 0, 1]])
    return rz @ ry


def main():
    out, cls, captions = sys.argv[1], sys.argv[2], sys.argv[3].split(",")
    sets = [a.split("=", 1) for a in sys.argv[4:]]
    model = loco.Model(sets[-1][1])
    gun = tac.GunShape(G.GUNS[cls], G.JAR, None)
    chest = model.index.get("UpBody", 0)
    rows = []
    for label, path in sets:
        picked = dict(G.simulate(path, "m11" if label.startswith("m11") else "m14", cls))
        for caption in captions:
            t, _, w, ctl, _ = picked[caption]
            tris, _ = gun.world(model, w)
            centre = w[chest][:3, :3] @ model.pivot[chest] + w[chest][:3, 3] + np.array([0, 4.0, 0])
            tiles = []
            for name, (yaw, pitch) in VIEWS:
                m = np.eye(4)
                m[:3, :3] = view_matrix(yaw, pitch)
                m[:3, 3] = -m[:3, :3] @ centre + np.array([0, 0.32 / model.bpp, 0])
                ws = np.einsum("ij,bjk->bik", m, w)
                tr = np.einsum("ij,nkj->nki", m[:3, :3], tris) + m[:3, 3]
                img = tac.render(model, ws, tr, "side", size=(420, 420), half=0.42)
                tiles.append((f"{label} {caption} {name}", img))
            rows.append((f"{label} {caption}", tiles))
    tac.sheet(rows, out, f"{os.path.basename(out)}: {cls} close-ups")
    print(out)


if __name__ == "__main__":
    main()
