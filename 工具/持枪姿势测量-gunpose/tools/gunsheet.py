#!/usr/bin/env python3
"""GunPose harness (private): gun-hold contact sheets, one class set against another, on YSM's controllers offline.

    python3 gunsheet.py <shots dir> <model> <class> <label=dump dir> [<label=dump dir> ...]

A dump dir holds probe.sh's model.json / mesh.bin and finalset.py's final.json (the main set as the real import makes
it). Each labelled set runs gunsim's script (variant from the label: "m11..." never mirrors the jump, else the takeoff
flips the side as m14 does) with the class's default gun (rifle tacz:m4a1, pistol tacz:glock_17) drawn at the
RightHandLocator (tools/tac/sheets.py). Tiles: stand, aim, walk, run, crouch, jump 1 (rising, falling, landed +0.1 s,
+0.6 s), jump 2 (the same), prone, crawl. Rows: per label side, then per label front; green = left palm, red = the
rifle's handguard anchor. Also <model>_<class>.json: per tile the controllers' clips, the jump side, and the gun's
muzzle direction (yaw, pitch in degrees; 0 = straight ahead) and left palm to anchor (cm).
"""
import json
import math
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
TOOLS = os.path.expanduser("~/ysm/pelica-fix/tools")
for sub in ("loco", "tac", "fpbench"):
    sys.path.insert(0, os.path.join(TOOLS, sub))
sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/motion"))
import gunsim  # noqa: E402
import metrics as loco  # noqa: E402
import sheets as tac  # noqa: E402

JAR = os.path.expanduser("~/ysm/fitbox/deps/tacz-forge-1.20.1-1.2.0-hotfix.jar")
SOLDIER = os.path.expanduser("~/ysm/refs/kevin/derived/tacz_soldier.json")
GUNS = {"rifle": "tacz:m4a1", "pistol": "tacz:glock_17", "rpg": "tacz:rpg7"}
SCRIPT = [
    ("stand", 1.5, {}),
    ("aim", 1.0, {"aiming": True}),
    ("walk", 1.5, {"aiming": False, "forward": 1}),
    ("run", 1.5, {"sprint": True}),
    ("stop", 1.0, {"sprint": False, "forward": 0}),
    ("crouch", 1.0, {"sneak": True}),
    ("rise", 1.0, {"sneak": False}),
    ("jump1", 1.5, {"jump_next": True}),
    ("jump2", 1.5, {"jump_next": True}),
    ("prone", 1.5, {"crawl": True}),
    ("prone_aim", 1.0, {"aiming": True}),
    ("crawl", 1.0, {"aiming": False, "forward": 1}),
    ("crawl_aim", 1.0, {"aiming": True}),
]
TILES = [("stand", 1.4, "stand"), ("aim", 0.9, "aim"), ("walk", 1.3, "walk"), ("run", 1.3, "run"),
         ("crouch", 0.9, "crouch"), ("jump1", 0.1, "jump1 up"), ("jump1", 0.4, "jump1 fall"),
         ("jump1", 0.75, "land1 +0.1"), ("jump1", 1.25, "land1 +0.6"), ("jump2", 0.1, "jump2 up"),
         ("jump2", 0.4, "jump2 fall"), ("jump2", 0.75, "land2 +0.1"), ("jump2", 1.25, "land2 +0.6"),
         ("prone", 1.4, "prone"), ("prone_aim", 0.9, "prone aim"), ("crawl", 0.9, "crawl"),
         ("crawl_aim", 0.9, "crawl aim")]


def simulate(dump, variant, cls):
    clips = json.load(open(os.path.join(dump, "final.json")))["animations"]
    world = gunsim.GunWorld(clips, os.path.join(dump, "model.json"), variant, cls)
    frames = world.run(SCRIPT)
    starts, t = {}, 0.0
    for label, seconds, _ in SCRIPT:
        starts[label] = t
        t += seconds
    picked = []
    for label, offset, caption in TILES:
        target = starts[label] + offset
        k = min(range(len(frames)), key=lambda i: abs(frames[i][0] - target))
        picked.append((caption, frames[k]))
    return picked


def muzzle(model, w):
    """The gun's barrel direction in the model: the item's -y in RightHandLocator pixels (tacz_points puts the
    handguard at negative y): (yaw, pitch) degrees against -Z (straight ahead), yaw positive to the model's left."""
    m = tac.locator(model, w)
    d = m[:3, :3] @ np.array([0.0, -1.0, 0.0])
    d = d / np.linalg.norm(d)
    yaw = math.degrees(math.atan2(-d[0], -d[2]))
    pitch = math.degrees(math.asin(max(-1.0, min(1.0, d[1]))))
    return round(yaw, 1), round(pitch, 1)


def main():
    shots, name, cls = sys.argv[1:4]
    sets = [a.split("=", 1) for a in sys.argv[4:]]
    os.makedirs(shots, exist_ok=True)
    model = loco.Model(sets[-1][1])
    cm = model.bpp * 100
    share = None
    if cls != "pistol" and os.path.exists(SOLDIER):
        anchor = json.load(open(SOLDIER))["classes"][cls]["anchor"]
        pts = tac.soldierdata.tacz_points(GUNS[cls], JAR)
        share = anchor[1] / pts[:, :, 1].min() if pts[:, :, 1].min() else 0.0
    gun = tac.GunShape(GUNS[cls], JAR, share)
    runs = {label: simulate(path, "m11" if label.startswith("m11") else "fix" if label.startswith("fix") else "m14",
                            cls) for label, path in sets}
    report = {}
    rows = {"side": [], "front": []}
    for label, picked in runs.items():
        tiles = {"side": [], "front": []}
        for caption, (t, _, w, ctl, (y, ground, mirror)) in picked:
            tris, anchor = gun.world(model, w)
            palm = tac.palm(model, w)
            report.setdefault(caption, {})[label] = {
                "clips": {k: v for k, v in zip(("main", "air_legs", "offhand", "mainhand", "air_arms", "fire"), ctl)
                          if v},
                "mirror": bool(mirror), "y": round(y, 3), "muzzle_yaw_pitch": muzzle(model, w),
                "palm_anchor_cm": round(float(np.linalg.norm(palm - anchor)) * cm, 1) if share is not None else None}
            for view in ("side", "front"):
                shift = np.eye(4)
                if caption.startswith(("prone", "crawl")):
                    pts = w[:, :3, 3]
                    shift[2, 3] = -float(np.median(pts[:, 2])) if view == "side" else 0.0
                ws = np.einsum("ij,bjk->bik", shift, w)
                tris_s = tris + shift[:3, 3]
                img = tac.render(model, ws, tris_s, view, size=(170, 250), half=1.1,
                                 dots=[(palm + shift[:3, 3], (60, 220, 90))]
                                 + ([(anchor + shift[:3, 3], (240, 70, 60))] if share is not None else []))
                tag = ("R" if mirror else "") + (" air" if not ground else "")
                tiles[view].append((f"{caption}{(' ' + tag) if tag.strip() else ''}", img))
        for view in ("side", "front"):
            rows[view].append((f"{label} {view}", tiles[view]))
    out = os.path.join(shots, f"{name}_{cls}.png")
    tac.sheet(rows["side"] + rows["front"], out,
              f"{name} {cls} ({GUNS[cls]}): " + " vs ".join(l for l, _ in sets)
              + "  (R = mirrored jump side, air = airborne; green left palm, red handguard anchor)")
    json.dump(report, open(os.path.join(shots, f"{name}_{cls}.json"), "w"), indent=1)
    print(out)


if __name__ == "__main__":
    main()
