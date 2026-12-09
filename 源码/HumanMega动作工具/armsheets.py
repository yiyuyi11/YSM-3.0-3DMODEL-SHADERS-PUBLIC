#!/usr/bin/env python3
"""HumanMega arms (HumanMegaArms.java) offline: contact sheets old vs new and arm metrics per clip.

    python3 armsheets.py <old dumps> <new dumps> <shots dir> <metrics.json> model...

A dump dir holds <model>/{main.json, model.json, mesh.bin} (tools/loco LocoDump). Clips are posed with empty hands
(Molang: every query 0, so held-item choices take their free branch). Metrics per clip, old and new, over the clip at
30 fps (both arms):
- hyper: largest elbow hyperextension (degrees bent backward about the elbow hinge, rest frame);
- side: largest elbow side bend (degrees about the axis across hinge and forearm);
- roll: largest roll (degrees) of the upper arm about itself, of the forearm about itself, and of the hand about the
  forearm (swing-twist split of each local rotation against its rest);
- step: largest turn of an arm bone (world) from one 30 fps frame to the next, the loop seam included;
- pen: deepest point of forearm or hand inside the torso (cm): one-pixel slabs of the posed torso mesh (trunk bones and
  breasts only, no arms, head, hair or cloth), the largest radius per direction, points above the hip joints.
Rows of a sheet: old side, new side, old front, new front.
"""
import json
import math
import os
import re
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.expanduser("~/ysm/pelica-fix/tools")
sys.path.insert(0, os.path.join(TOOLS, "loco"))
sys.path.insert(0, os.path.join(TOOLS, "tac"))
sys.path.insert(0, os.path.join(TOOLS, "fpbench"))
sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/motion"))
import metrics as loco  # noqa: E402
import sheets as tac  # noqa: E402

CLIPS = ["idle", "walk", "walk_back", "walk_slow", "run", "sneak", "sneak_back", "sneaking", "loco:walk_start",
         "loco:walk_stop_00_r", "loco:walk_settle_r", "loco:run_start", "loco:run_stop_00_l", "loco:run_settle_l",
         "climbing", "climb", "swim", "swim_stand"]
# Clips an imported model inherits from YSM's builtin default model (the old row poses those).
BUILTIN = os.environ.get("HM_BUILTIN", "/tmp/hm/builtin/assets/ysm/builtin/default/animations/main.animation.json")
SIDES = ("Left", "Right")
BREAST = re.compile(r"(?i)breast|bust|胸|乳|oppai|boob")
BINS = 48


def length(clip):
    if "animation_length" in clip:
        return float(clip["animation_length"])
    last = 0.0
    for chans in clip.get("bones", {}).values():
        for ch in chans.values():
            if isinstance(ch, dict) and "vector" not in ch:
                last = max([last] + [float(k) for k in ch])
    return last


def local_rot(model, w, i):
    p = model.parent[i]
    return w[i][:3, :3] if p < 0 else w[p][:3, :3].T @ w[i][:3, :3]


def rest_local(model, i):
    return loco.rot_zyx(model.rest[i][None])[0]


def quat(m):
    t = np.trace(m)
    if t > 0:
        s = math.sqrt(t + 1) * 2
        q = [(m[2, 1] - m[1, 2]) / s, (m[0, 2] - m[2, 0]) / s, (m[1, 0] - m[0, 1]) / s, s / 4]
    elif m[0, 0] > m[1, 1] and m[0, 0] > m[2, 2]:
        s = math.sqrt(1 + m[0, 0] - m[1, 1] - m[2, 2]) * 2
        q = [s / 4, (m[0, 1] + m[1, 0]) / s, (m[0, 2] + m[2, 0]) / s, (m[2, 1] - m[1, 2]) / s]
    elif m[1, 1] > m[2, 2]:
        s = math.sqrt(1 + m[1, 1] - m[0, 0] - m[2, 2]) * 2
        q = [(m[0, 1] + m[1, 0]) / s, s / 4, (m[1, 2] + m[2, 1]) / s, (m[0, 2] - m[2, 0]) / s]
    else:
        s = math.sqrt(1 + m[2, 2] - m[0, 0] - m[1, 1]) * 2
        q = [(m[0, 2] + m[2, 0]) / s, (m[1, 2] + m[2, 1]) / s, s / 4, (m[1, 0] - m[0, 1]) / s]
    q = np.array(q)
    return q / np.linalg.norm(q)


def swing_twist(m, axis):
    """(swing rotation vector, twist angle) of rotation matrix m about the unit axis, degrees."""
    x, y, z, w = quat(m)
    d = x * axis[0] + y * axis[1] + z * axis[2]
    if w < 0:
        x, y, z, w, d = -x, -y, -z, -w, -d
    tw = 2 * math.atan2(d, w)
    c, s = math.cos(-tw / 2), math.sin(-tw / 2)
    tx, ty, tz, twq = axis[0] * s, axis[1] * s, axis[2] * s, c
    sx = w * tx + x * twq + y * tz - z * ty
    sy = w * ty - x * tz + y * twq + z * tx
    sz = w * tz + x * ty - y * tx + z * twq
    sw = w * twq - x * tx - y * ty - z * tz
    if sw < 0:
        sx, sy, sz, sw = -sx, -sy, -sz, -sw
    n = math.sqrt(sx * sx + sy * sy + sz * sz)
    vec = np.zeros(3) if n < 1e-9 else np.array([sx, sy, sz]) / n * 2 * math.atan2(n, sw)
    return np.degrees(vec), math.degrees(tw)


class Arms:
    def __init__(self, model):
        self.m = model
        self.trunk = self.trunk_vertices()

    def axis(self, a, b):
        d = self.m.pivot[self.m.index[b]] - self.m.pivot[self.m.index[a]]
        return d / np.linalg.norm(d)

    def trunk_vertices(self):
        m = self.m
        trunk = set()
        for start in ("Arm", "AllHead", "DownBody", "UpBody", "UpperBody"):
            i = m.index.get(start, -1)
            while i >= 0:
                trunk.add(i)
                i = m.parent[i]
        for side in SIDES:
            p = m.parent[m.index[side + "Arm"]]
            while p >= 0 and m.names[p] != "Arm":
                trunk.add(p)
                p = m.parent[p]

        def under_trunk(i):
            while i >= 0:
                if i in trunk:
                    return True
                i = m.parent[i]
            return False
        keep = np.zeros(len(m.names), bool)
        for i in range(len(m.names)):
            keep[i] = i in trunk or (BREAST.search(m.names[i]) is not None and under_trunk(i))
        main = m.joints[np.arange(len(m.joints)), np.argmax(m.weights, 1)]
        return keep[main]

    def profile(self, w):
        m = self.m
        j, wt = m.joints[self.trunk], m.weights[self.trunk]
        mats = np.einsum("vk,vkij->vij", wt, w[j])
        p = np.einsum("vij,vj->vi", mats[:, :3, :3], m.positions[self.trunk]) + mats[:, :3, 3]
        p = p[np.isfinite(p).all(1) & (np.abs(p) < 4096).all(1)]
        low = math.floor(p[:, 1].min())
        slab = np.floor(p[:, 1] - low).astype(int)
        n = slab.max() + 1
        count = np.bincount(slab, minlength=n)
        centre = np.bincount(slab, weights=p[:, 2], minlength=n) / np.maximum(count, 1)
        dx, dz = p[:, 0], p[:, 2] - centre[slab]
        b = (((np.arctan2(dz, dx) + math.pi) / (2 * math.pi) * BINS).astype(int)) % BINS
        r = np.hypot(dx, dz)
        radius = np.zeros((n, BINS))
        np.maximum.at(radius, (slab, b), r)
        radius = np.maximum(radius, 0.97 * np.maximum(np.roll(radius, 1, 1), np.roll(radius, -1, 1)))
        radius[count < 8] = 0
        return low, centre, radius

    def depth(self, prof, pt):
        low, centre, radius = prof
        best = 0.0
        for dy in (-1, 0, 1):
            s = int(math.floor(pt[1] - low)) + dy
            if s < 0 or s >= len(centre) or not radius[s].any():
                continue
            dx, dz = pt[0], pt[2] - centre[s]
            b = int((math.atan2(dz, dx) + math.pi) / (2 * math.pi) * BINS) % BINS
            best = max(best, radius[s][b] - math.hypot(dx, dz))
        return best

    def point(self, w, name):
        i = self.m.index[name]
        return w[i][:3, :3] @ self.m.pivot[i] + w[i][:3, 3]

    def measure(self, clip, seconds, loop):
        m = self.m
        n = max(2, int(round(seconds * 30)))
        times = [seconds * k / n for k in range(n + (0 if loop else 1))]
        out = {"hyper": 0.0, "side": 0.0, "roll_upper": 0.0, "roll_fore": 0.0, "roll_hand": 0.0, "step": 0.0,
               "pen": 0.0}
        worlds = []
        for t in times:
            w = tac.pose(m, [(clip, t)], 0.0)
            worlds.append(w)
            for side in SIDES:
                up, fo, ha = (m.index[side + b] for b in ("Arm", "ForeArm", "Hand"))
                a_up = self.axis(side + "Arm", side + "ForeArm")
                a_fo = self.axis(side + "ForeArm", side + "Hand")
                rel_up = local_rot(m, w, up) @ rest_local(m, up).T
                _, roll_up = swing_twist(rel_up, rest_local(m, up) @ a_up)
                rel_fo = local_rot(m, w, fo) @ rest_local(m, fo).T
                swing, roll_fo = swing_twist(rel_fo, rest_local(m, fo) @ a_fo)
                hinge = np.array([1.0, 0, 0]) - a_fo * a_fo[0]
                hinge /= np.linalg.norm(hinge)
                across = np.cross(a_fo, hinge)
                flex, bend = float(swing @ hinge), float(swing @ across)
                hp = m.parent[ha]
                rel_ha = w[hp][:3, :3].T @ w[ha][:3, :3] @ rest_local(m, ha).T
                axis_h = w[hp][:3, :3].T @ w[fo][:3, :3] @ a_fo
                _, roll_ha = swing_twist(rel_ha, axis_h / np.linalg.norm(axis_h))
                out["hyper"] = max(out["hyper"], -flex)
                out["side"] = max(out["side"], abs(bend))
                out["roll_upper"] = max(out["roll_upper"], abs(roll_up))
                out["roll_fore"] = max(out["roll_fore"], abs(roll_fo))
                out["roll_hand"] = max(out["roll_hand"], abs(roll_ha))
            prof = self.profile(w)
            hip = min(self.point(w, "LeftLeg")[1], self.point(w, "RightLeg")[1])
            for side in SIDES:
                el, wr, pa = (self.point(w, side + b) for b in ("ForeArm", "Hand", "HandLocator"))
                for pt in [el + (wr - el) * s for s in (0.25, 0.5, 0.75, 1.0)] + [pa, pa + (pa - wr) * 0.8]:
                    if pt[1] >= hip:
                        out["pen"] = max(out["pen"], self.depth(prof, pt) * m.bpp * 100)
        bones = [m.index[s + b] for s in SIDES for b in ("Arm", "ForeArm", "Hand")]
        seq = list(range(len(worlds))) + ([0] if loop else [])
        for a, b in zip(seq, seq[1:]):
            r = np.einsum("bji,bjk->bik", worlds[a][bones, :3, :3], worlds[b][bones, :3, :3])
            ang = np.degrees(np.arccos(np.clip((np.trace(r, axis1=1, axis2=2) - 1) / 2, -1, 1)))
            out["step"] = max(out["step"], float(ang.max()))
        return {k: round(v, 1) for k, v in out.items()}


def main():
    old_dir, new_dir, shots, metrics_path = sys.argv[1:5]
    models = sys.argv[5:]
    os.makedirs(shots, exist_ok=True)
    report = {}
    only = os.environ.get("HM_CLIPS")
    clips_wanted = only.split(",") if only else CLIPS
    for name in models:
        model = loco.Model(os.path.join(new_dir, name))
        arms = Arms(model)
        sets = {"old": json.load(open(os.path.join(old_dir, name, "main.json")))["animations"],
                "new": json.load(open(os.path.join(new_dir, name, "main.json")))["animations"]}
        builtin = json.load(open(BUILTIN))["animations"]
        for clip_name in ("swim", "swim_stand"):
            sets["old"].setdefault(clip_name, builtin[clip_name])
        empty = np.zeros((0, 3, 3))
        for clip_name in clips_wanted:
            if clip_name not in sets["new"]:
                continue
            row = {}
            for which, clips in sets.items():
                clip = clips[clip_name]
                seconds = length(clip) or 1.0
                loop = clip.get("loop") is True
                row[which] = arms.measure(clip, seconds, loop)
            report.setdefault(name, {})[clip_name] = row
            print(name, clip_name, row, flush=True)
            if os.environ.get("HM_NO_SHEETS"):
                continue
            rows = []
            for view in ("side", "front"):
                for which, clips in sets.items():
                    clip = clips[clip_name]
                    seconds = length(clip) or 1.0
                    tiles = []
                    for s in (0, 1 / 6, 2 / 6, 3 / 6, 4 / 6, 5 / 6):
                        t = seconds * s
                        w = tac.pose(model, [(clip, t)], 0.0)
                        tiles.append((f"{t:.2f}s", tac.render(model, w, empty, view)))
                    rows.append((f"{which} {view}", tiles))
            tac.sheet(rows, os.path.join(shots, f"{name}_{clip_name.replace(':', '_')}.png"),
                      f"{name} {clip_name} (old = classic, new = HumanMega arms; empty hands)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    keys = ["hyper", "side", "roll_upper", "roll_fore", "roll_hand", "step", "pen"]
    lines = ["| model | clip | " + " | ".join(f"{k} old/new" for k in keys) + " |",
             "|---|---|" + "---|" * len(keys)]
    for name, clips in report.items():
        for clip_name, row in clips.items():
            lines.append(f"| {name} | {clip_name} | " + " | ".join(
                f"{row['old'][k]:.1f} / {row['new'][k]:.1f}" for k in keys) + " |")
    with open(os.path.splitext(metrics_path)[0] + ".md", "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
