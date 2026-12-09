#!/usr/bin/env python3
"""HumanMega crawl legs (HumanMegaArms.crawlLegs) offline: contact sheets old vs new and leg metrics per crawl.

    python3 legsheets.py <old dumps> <new dumps> <shots dir> <metrics.json> model...

Offline harness. Clips are layered as YSM plays them crawling: climb (main) alone, and
climb under tac:climb:<class> (rifle, rpg, pistol) with a gun in the main hand (gunsheets.py's Molang). Metrics per clip,
old and new, at 30 fps over the loop (seam included), both legs:
- knee: flexion range (degrees about the knee hinge, the shin bending back), hyper: largest hyperextension, side:
  largest side bend; hip: largest thigh roll about itself; ankle: largest up / down bend of the foot;
- step: largest world turn of DownBody, thigh, shin or foot from one frame to the next;
- below: deepest knee, ankle or toe joint under the ground (model y 0), cm; mesh: deepest leg-skinned vertex, cm.
HM_NO_SHEETS=1 for metrics only.
"""
import json
import math
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheets as G  # noqa: E402

armsheets, loco, tac = G.armsheets, G.loco, G.tac
SIDES = ("Left", "Right")
CRAWLS = ["climb", "tac:climb:rifle", "tac:climb:rpg", "tac:climb:pistol"]


def layers(clips, name):
    main = clips["climb"]
    main_len = armsheets.length(main) or 1.0
    if name == "climb":
        return lambda t: [(main, t % main_len)], main_len
    clip = clips[name]
    length = armsheets.length(clip) or 1.0
    return lambda t: [(main, t % main_len), (clip, t % length)], length


class Legs:
    def __init__(self, model):
        self.m = model
        names = model.names

        def under(root):
            r = model.index[root]
            out = np.zeros(len(names), bool)
            for i in range(len(names)):
                j = i
                while j >= 0 and j != r:
                    j = model.parent[j]
                out[i] = j == r
            return out
        main = model.joints[np.arange(len(model.joints)), np.argmax(model.weights, 1)]
        self.leg_vertices = (under("LeftLeg") | under("RightLeg"))[main]
        self.toes = {}
        for side in SIDES:
            foot = model.index[side + "Foot"]
            kids = [i for i, p in enumerate(model.parent) if p == foot]
            self.toes[side] = kids[0] if kids else None

    def axis(self, a, b):
        d = self.m.pivot[self.m.index[b]] - self.m.pivot[self.m.index[a]]
        return d / np.linalg.norm(d)

    def point(self, w, i):
        return w[i][:3, :3] @ self.m.pivot[i] + w[i][:3, 3]

    def measure(self, layer, length):
        m = self.m
        cm = m.bpp * 100
        n = max(2, int(round(length * 30)))
        out = {"knee_min": 999.0, "knee_max": -999.0, "hyper": 0.0, "side": 0.0, "hip": 0.0, "ankle_up": 0.0,
               "ankle_down": 0.0, "step": 0.0, "below": 0.0, "mesh": 0.0}
        worlds = []
        for k in range(n):
            w = G.pose(m, layer(length * k / n))
            worlds.append(w)
            for side in SIDES:
                th, sh, ft = (m.index[side + b] for b in ("Leg", "LowerLeg", "Foot"))
                a_th, a_sh = self.axis(side + "Leg", side + "LowerLeg"), self.axis(side + "LowerLeg", side + "Foot")
                _, roll = armsheets.swing_twist(armsheets.local_rot(m, w, th) @ armsheets.rest_local(m, th).T,
                                                armsheets.rest_local(m, th) @ a_th)
                swing, _ = armsheets.swing_twist(armsheets.local_rot(m, w, sh) @ armsheets.rest_local(m, sh).T,
                                                 armsheets.rest_local(m, sh) @ a_sh)
                hinge = np.array([-1.0, 0, 0]) + a_sh * a_sh[0]
                hinge /= np.linalg.norm(hinge)
                flex, bend = float(swing @ hinge), float(swing @ np.cross(a_sh, hinge))
                fswing, _ = armsheets.swing_twist(armsheets.local_rot(m, w, ft) @ armsheets.rest_local(m, ft).T,
                                                  armsheets.rest_local(m, ft) @ a_sh)
                up = float(fswing[0])
                out["knee_min"] = min(out["knee_min"], flex)
                out["knee_max"] = max(out["knee_max"], flex)
                out["hyper"] = max(out["hyper"], -flex)
                out["side"] = max(out["side"], abs(bend))
                out["hip"] = max(out["hip"], abs(roll))
                out["ankle_up"] = max(out["ankle_up"], up)
                out["ankle_down"] = max(out["ankle_down"], -up)
                for i in (sh, ft, self.toes[side]):
                    if i is not None:
                        out["below"] = max(out["below"], -float(self.point(w, i)[1]) * cm)
            mats = np.einsum("vk,vkij->vij", m.weights[self.leg_vertices], w[m.joints[self.leg_vertices]])
            p = np.einsum("vij,vj->vi", mats[:, :3, :3], m.positions[self.leg_vertices]) + mats[:, :3, 3]
            out["mesh"] = max(out["mesh"], -float(p[:, 1].min()) * cm)
        bones = [m.index[b] for b in ("DownBody",) + tuple(s + b for s in SIDES for b in ("Leg", "LowerLeg", "Foot"))]
        for a, b in zip(range(n), list(range(1, n)) + [0]):
            r = np.einsum("bji,bjk->bik", worlds[a][bones, :3, :3], worlds[b][bones, :3, :3])
            ang = np.degrees(np.arccos(np.clip((np.trace(r, axis1=1, axis2=2) - 1) / 2, -1, 1)))
            out["step"] = max(out["step"], float(ang.max()))
        return {k: round(max(v, 0.0) if k not in ("knee_min", "knee_max") else v, 1) for k, v in out.items()}


def main():
    old_dir, new_dir, shots, metrics_path = sys.argv[1:5]
    models = sys.argv[5:]
    os.makedirs(shots, exist_ok=True)
    report = {}
    for name in models:
        model = loco.Model(os.path.join(new_dir, name))
        legs = Legs(model)
        sets = {which: json.load(open(os.path.join(d, name, "main.json")))["animations"]
                for which, d in (("old", old_dir), ("new", new_dir))}
        for clip in CRAWLS:
            row = {}
            for which, clips in sets.items():
                layer, length = layers(clips, clip)
                row[which] = legs.measure(layer, length)
            report.setdefault(name, {})[clip] = row
            print(name, clip, row, flush=True)
            if os.environ.get("HM_NO_SHEETS"):
                continue
            rows = []
            for view in ("side", "front"):
                for which, clips in sets.items():
                    layer, length = layers(clips, clip)
                    tiles = []
                    for s in (0, 1 / 6, 2 / 6, 3 / 6, 4 / 6, 5 / 6):
                        w = G.pose(model, layer(length * s))
                        centre = (legs.point(w, model.index["LeftLeg"]) + legs.point(w, model.index["RightLeg"])) / 2
                        shift = np.array([-centre[0], (0.75 - 0.1) / model.bpp - centre[1], -centre[2]])
                        moved = w.copy()
                        moved[:, :3, 3] += shift
                        tiles.append((f"{length * s:.2f}s", tac.render(model, moved, np.zeros((0, 3, 3)), view,
                                                                       size=(240, 200), half=0.75)))
                    rows.append((f"{which} {view}", tiles))
            tac.sheet(rows, os.path.join(shots, f"{name}_legs_{clip.replace(':', '_')}.png"),
                      f"{name} {clip} legs (old = today, new = HumanMega crawl legs; framed on the hips)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    keys = ["knee_min", "knee_max", "hyper", "side", "hip", "ankle_up", "ankle_down", "step", "below", "mesh"]
    lines = ["| model | clip | " + " | ".join(f"{k} old / new" for k in keys) + " |", "|---|---|" + "---|" * len(keys)]
    for name, rows in report.items():
        for clip, row in rows.items():
            lines.append(f"| {name} | {clip} | " + " | ".join(f"{row['old'][k]:.1f} / {row['new'][k]:.1f}"
                                                              for k in keys) + " |")
    with open(os.path.splitext(metrics_path)[0] + ".md", "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
