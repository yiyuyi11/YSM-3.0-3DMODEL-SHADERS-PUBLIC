#!/usr/bin/env python3
"""Lying (climbing) and crawling (climb) with a non-gun item in the main hand, old vs new: contact sheets and arm
metrics per clip.

    python3 pronesheets.py <old dumps> <new dumps> <shots dir> <metrics.json> model...

Offline harness. A dump dir holds <model>/{main.json, model.json, mesh.bin} (LocoDump).
Molang: the main hand holds a sword (ysm.has_mainhand 1, ctrl.hold('mainhand', ':sword' / '#minecraft:tools') 1) or a
generic item (only ysm.has_mainhand), no gun (ctrl.tac_hold_gun 0), off hand empty, head pitch and yaw 0. Dots: red =
right palm (RightHandLocator), yellow = the sword's tip as ToolSwings takes it (from the grip along the locator's -z,
10 degrees toward the fingers, 9.7 px at the item scale 0.7 is not applied: the locator's own frame).

Metrics (degrees unless noted, both arms, 30 fps samples over the loop): hyper, side, roll_upper, roll_fore, roll_hand
(gunsheets.Probe.angles), step (largest world turn of an arm bone per frame), pen (forearm / hand into the trunk, cm),
below (elbow, wrist, palm or fingertip under model y 0, cm), tip (the sword tip under y 0, cm).
"""
import json
import math
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheets as G  # noqa: E402
import swingsheets as S  # noqa: E402

ITEMS = {"sword": ("sword", True), "item": (None, False)}
CLIPS = ("climbing", "climb")


def env(item):
    tool, tagged = ITEMS[item]
    return {"ysm.head_pitch": 0.0, "ysm.head_yaw": 0.0, "math.abs": abs, "ysm.has_mainhand": 1.0,
            "ctrl.tac_hold_gun": 0.0, "ysm.has_offhand": 0.0,
            "ctrl.hold": S.holding(tool, tagged) if tool else (lambda hand, what: 0.0)}


def tip(probe, w):
    """The sword tip: from the right palm (RightHandLocator's pivot) along its -z tilted 10 degrees, 9.7 px."""
    loc = G.tac.locator(probe.m, w)
    return loc[:3, :3] @ (S.TOOL * S.REACH["forehand"]) + loc[:3, 3]


def measure(probe, clip, e, length):
    m = probe.m
    cm = m.bpp * 100
    n = max(2, int(round(length * 30)))
    out = {"hyper": 0.0, "side": 0.0, "roll_upper": 0.0, "roll_fore": 0.0, "roll_hand": 0.0, "step": 0.0, "pen": 0.0,
           "below": 0.0, "tip": 0.0}
    worlds = []
    for k in range(n):
        w = S.pose(m, [(clip, length * k / n, False)], e)
        worlds.append(w)
        for key, v in probe.angles(w).items():
            out[key] = max(out[key], v)
        pen, below, _, _ = probe.depths(w, np.zeros((1, 3, 3)) + 1e3)
        out["pen"] = max(out["pen"], pen * cm)
        out["below"] = max(out["below"], below * cm)
        out["tip"] = max(out["tip"], -float(tip(probe, w)[1]) * cm)
    bones = [m.index[s + b] for s in G.SIDES for b in ("Arm", "ForeArm", "Hand")]
    for a, b in zip(worlds, worlds[1:] + worlds[:1]):
        r = np.einsum("bji,bjk->bik", a[bones, :3, :3], b[bones, :3, :3])
        ang = np.degrees(np.arccos(np.clip((np.trace(r, axis1=1, axis2=2) - 1) / 2, -1, 1)))
        out["step"] = max(out["step"], float(ang.max()))
    return {k: round(v, 1) for k, v in out.items()}


def render(probe, w, view):
    m = probe.m
    centre = (probe.point(w, "LeftArm") + probe.point(w, "RightArm")) / 2
    shift = np.array([-centre[0], (G.HALF - 0.1) / m.bpp - centre[1], -centre[2]])
    moved = w.copy()
    moved[:, :3, 3] += shift
    loc = G.tac.locator(m, w)
    dots = [(loc[:3, 3] + shift, (240, 70, 60)), (tip(probe, w) + shift, (250, 220, 60))]
    return G.tac.render(m, moved, np.zeros((0, 3, 3)), view, size=G.SIZE, half=G.HALF, dots=dots)


def main():
    old_dir, new_dir, shots, metrics_path = sys.argv[1:5]
    models = sys.argv[5:]
    os.makedirs(shots, exist_ok=True)
    report = {}
    for name in models:
        model = G.loco.Model(os.path.join(new_dir, name))
        probe = G.Probe(model)
        sets = {which: json.load(open(os.path.join(d, name, "main.json")))["animations"]
                for which, d in (("old", old_dir), ("new", new_dir))}
        for clip_name in CLIPS:
            for item in ITEMS:
                e = env(item)
                row = {}
                for which, clips in sets.items():
                    clip = clips[clip_name]
                    length = G.armsheets.length(clip) or 2.0
                    row[which] = measure(probe, clip, e, length)
                report.setdefault(name, {})[f"{clip_name}:{item}"] = row
                print(name, clip_name, item, row, flush=True)
                if os.environ.get("HM_NO_SHEETS"):
                    continue
                rows = []
                for view in ("side", "front"):
                    for which, clips in sets.items():
                        clip = clips[clip_name]
                        length = G.armsheets.length(clip) or 2.0
                        tiles = [(f"{t:.2f}s", render(probe, S.pose(model, [(clip, t, False)], e), view))
                                 for t in (length * s / 6 for s in range(6))]
                        rows.append((f"{which} {view}", tiles))
                G.tac.sheet(rows, os.path.join(shots, f"{name}_prone_held_{clip_name}_{item}.png"),
                            f"{name} {clip_name} holding a {item} (old = today's rifle-pose held branch, new = the "
                            f"HumanMega arm with HeldItems' grip; red = right palm, yellow = sword tip)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    keys = ["hyper", "side", "roll_upper", "roll_fore", "roll_hand", "step", "pen", "below", "tip"]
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
