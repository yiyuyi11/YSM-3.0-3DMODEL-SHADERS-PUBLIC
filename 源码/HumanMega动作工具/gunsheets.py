#!/usr/bin/env python3
"""HumanMega gun clips (TacReference's HumanMega path) offline: contact sheets old vs new with the TACZ default gun in
the right hand, and arm metrics per clip.

    python3 gunsheets.py <old dumps> <new dumps> <shots dir> <metrics.json> <TACZ jar> model...

Offline harness. A dump dir holds <model>/{main.json, model.json, mesh.bin} (LocoDump).
Clips are layered as YSM plays them prone with a gun: the main clip (climbing lying still, climb crawling), the hold
clip (tac:climbing:<class>, tac:climb:<class>) and the fire or reload clip, each replacing the channels it keys; Molang
with a gun in the main hand (ysm.has_mainhand, ctrl.tac_hold_gun 1), head pitch and yaw 0, everything else 0. The gun is
the class's first default-pack gun at the RightHandLocator (tools/tac/sheets.py, item scale 0.7). HM_GROUPS picks groups
(aim, fire, reload, crawl, stand_*, stand_draw, prone_draw), HM_CLASSES classes, HM_NO_SHEETS=1 metrics only. A draw
(tac:draw:<class> over tac:idle + the hold at its first key, tac:climbing:draw:<class> over climbing + the prone hold)
is compared with the hold alone (what plays today while TACZ draws); the gun is left out while the draw scales the
RightHandLocator down (sheathed).

Metrics per clip, old and new, sampled at 30 fps (a loop's seam included):
- anchor: left palm (LeftHandLocator) to the gun's anchor (rifle, rpg: the handguard's underside at the reference share,
  as TacReference places the hand; pistol: the grip), cm: mean and max; reloads: min, median and the share within 2 cm;
- hyper, side, roll_upper, roll_fore, roll_hand: as armsheets.py (degrees, both arms);
- pen: deepest forearm or hand point inside the trunk (armsheets.py's slab outline of the rest-pose trunk, the point
  taken into the chest's rest frame, so a lying body is cut as a standing one), points above the hip joints, cm;
- below: deepest elbow, wrist, palm or fingertip point under the ground (model y 0, where a prone body lies; the trunk's
  lowest vertex sits 0-1 px above it), cm; gun: the same for the gun's lowest point (drawn gun only);
- end_anchor (draws): the anchor distance at the draw's last frame, cm.
Rows of a sheet: old side, new side, old front, new front, framed on the shoulders.
"""
import json
import math
import os
import re
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.expanduser("~/ysm/pelica-fix/tools")
for sub in ("loco", "tac", "fpbench"):
    sys.path.insert(0, os.path.join(TOOLS, sub))
sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/motion"))
sys.path.insert(0, HERE)
import armsheets  # noqa: E402
import metrics as loco  # noqa: E402
import sheets as tac  # noqa: E402
import soldierdata  # noqa: E402

GUNS = {"rifle": "tacz:m4a1", "pistol": "tacz:glock_17", "rpg": "tacz:rpg7"}
SOLDIER = os.environ.get("TACZ_SOLDIER", os.path.expanduser("~/ysm/refs/kevin/derived/tacz_soldier.json"))
ENV = {"ysm.head_pitch": 0.0, "ysm.head_yaw": 0.0, "math.abs": abs, "ysm.has_mainhand": 1.0,
       "ctrl.tac_hold_gun": 1.0}
SIDES = ("Left", "Right")
ORDER = ("aim", "fire", "reload", "crawl", "prone_draw", "stand_hold", "stand_aim", "stand_hold_fire",
         "stand_aim_fire", "stand_hold_semi", "stand_aim_semi", "stand_reload", "stand_run", "stand_draw")
SIZE, HALF = (240, 200), 0.75


def pose(model, layers):
    """tools/tac/sheets.py pose() under ENV: world matrices (bones, 4, 4) in pixels, later layers replacing channels."""
    rot = model.rest.copy()
    pos = np.zeros_like(rot)
    for clip, t in layers:
        for bone, chans in clip.get("bones", {}).items():
            i = model.index.get(bone)
            if i is None:
                continue
            if "rotation" in chans:
                k = tac.channel(chans["rotation"], t, ENV)
                rot[i] = model.rest[i] + np.radians([-k[0], -k[1], k[2]])
            if "position" in chans:
                pos[i] = tac.channel(chans["position"], t, ENV)
    w = np.zeros((len(model.names), 4, 4))
    for i in model.order:
        r = loco.rot_zyx(rot[i][None])[0]
        p = model.pivot[i]
        local = np.eye(4)
        local[:3, :3] = r
        local[:3, 3] = p + pos[i] * np.array([-1.0, 1, 1]) - r @ p
        w[i] = local if model.parent[i] < 0 else w[model.parent[i]] @ local
    return w


def groups(clips, cls):
    """(group, layers(t), length, loop) for the class's prone gun clips the set has."""
    hold, still = clips.get(f"tac:climbing:{cls}"), clips.get("climbing", {})
    out = []
    if hold is not None:
        length = armsheets.length(hold)
        out.append(("aim", lambda t: [(still, 0.0), (hold, t % length if length else 0.0)], length, True))
        for group, name in (("fire", f"tac:climbing:fire:{cls}"), ("reload", f"tac:climbing:reload:{cls}")):
            if name in clips:
                clip = clips[name]
                out.append((group, lambda t, clip=clip: [(still, 0.0), (hold, 0.0), (clip, t)], armsheets.length(clip),
                            False))
    crawl, moving = clips.get(f"tac:climb:{cls}"), clips.get("climb", {})
    if crawl is not None and cls != "pistol":
        length = armsheets.length(crawl)
        main = armsheets.length(moving) or length
        out.append(("crawl", lambda t: [(moving, t % main), (crawl, t % length)], length, True))
    if hold is not None:
        draw = clips.get(f"tac:climbing:draw:{cls}")
        out.append(("prone_draw", (lambda t, d=draw: [(still, 0.0), (hold, 0.0), (d, t)]) if draw is not None
                    else (lambda t: [(still, 0.0), (hold, 0.0)]), armsheets.length(draw) if draw else None, False))
    return out


def shown(layers):
    """Whether the gun is drawn: not while the topmost layer scaling the RightHandLocator has it sheathed (before the
    key whose post value is 1)."""
    for clip, t in reversed(layers):
        scale = clip.get("bones", {}).get("RightHandLocator", {}).get("scale")
        if isinstance(scale, dict):
            for key in sorted(scale, key=float):
                value = scale[key]
                if isinstance(value, dict) and float(value.get("post", [0])[0]) >= 1.0:
                    return t >= float(key) - 1e-4
    return True


def stand_groups(clips, cls):
    """(group, layers(t), length, loop) for the class's standing gun clips the set has, layered as YSM plays them
    standing: tac:idle (legs) under the hold or aim loop, the shot or reload over the hold at its first key; the sprint
    carry over tac:run (legs)."""
    base, legs = clips.get("tac:idle", {}), clips.get("tac:run", {})
    out = []
    for kind in ("hold", "aim"):
        still = clips.get(f"tac:{kind}:{cls}")
        if still is None:
            continue
        length = armsheets.length(still)
        out.append((f"stand_{kind}", lambda t, s=still, n=length: [(base, 0.0), (s, t % n if n else 0.0)], length, True))
        fires = [(f"stand_{kind}_fire", f"tac:{kind}:fire:{cls}")]
        if cls == "rifle":
            fires.append((f"stand_{kind}_semi", f"tac:{kind}:fire$tacz:kar98"))
        for group, name in fires:
            if name in clips:
                fire = clips[name]
                out.append((group, lambda t, s=still, f=fire: [(base, 0.0), (s, 0.0), (f, t)], armsheets.length(fire),
                            False))
    hold, reload = clips.get(f"tac:hold:{cls}"), clips.get(f"tac:reload:{cls}")
    if hold is not None and reload is not None:
        out.append(("stand_reload", lambda t: [(base, 0.0), (hold, 0.0), (reload, t)], armsheets.length(reload), False))
    run = clips.get(f"tac:run:{cls}")
    if run is not None:
        length = armsheets.length(run)
        main = armsheets.length(legs) or length
        out.append(("stand_run", lambda t: [(legs, t % main), (run, t % length)], length, True))
    if hold is not None:
        draw = clips.get(f"tac:draw:{cls}")
        out.append(("stand_draw", (lambda t, d=draw: [(base, 0.0), (hold, 0.0), (d, t)]) if draw is not None
                    else (lambda t: [(base, 0.0), (hold, 0.0)]), armsheets.length(draw) if draw else None, False))
    return out


class Probe:
    def __init__(self, model):
        self.m = model
        self.arms = armsheets.Arms(model)
        rest = pose(model, [])
        self.rest = self.arms.profile(rest)
        self.hip = min(self.point(rest, "LeftLeg")[1], self.point(rest, "RightLeg")[1])
        self.chest = model.parent[model.index["Arm"]]
        # The head as HumanMegaArms.Head takes it: its skinned vertices without hair at rest, centre and 80th-percentile
        # radius (pixels).
        head = model.index["Head"]
        on_head = np.zeros(len(model.names), bool)
        for i in range(len(model.names)):
            j, hair = i, False
            while j >= 0:
                hair |= re.search(r"(?i)hair|髪", model.names[j]) is not None
                if j == head:
                    on_head[i] = not hair
                    break
                j = model.parent[j]
        main = model.joints[np.arange(len(model.joints)), np.argmax(model.weights, 1)]
        pts = model.positions[on_head[main]]
        self.head = (pts.mean(0), float(np.percentile(np.linalg.norm(pts - pts.mean(0), axis=1), 80)))

    def point(self, w, name):
        i = self.m.index[name]
        return w[i][:3, :3] @ self.m.pivot[i] + w[i][:3, 3]

    def angles(self, w):
        m = self.m
        out = {"hyper": 0.0, "side": 0.0, "roll_upper": 0.0, "roll_fore": 0.0, "roll_hand": 0.0}
        for side in SIDES:
            up, fo, ha = (m.index[side + b] for b in ("Arm", "ForeArm", "Hand"))
            a_up = self.arms.axis(side + "Arm", side + "ForeArm")
            a_fo = self.arms.axis(side + "ForeArm", side + "Hand")
            rel_up = armsheets.local_rot(m, w, up) @ armsheets.rest_local(m, up).T
            _, roll_up = armsheets.swing_twist(rel_up, armsheets.rest_local(m, up) @ a_up)
            rel_fo = armsheets.local_rot(m, w, fo) @ armsheets.rest_local(m, fo).T
            swing, roll_fo = armsheets.swing_twist(rel_fo, armsheets.rest_local(m, fo) @ a_fo)
            hinge = np.array([1.0, 0, 0]) - a_fo * a_fo[0]
            hinge /= np.linalg.norm(hinge)
            across = np.cross(a_fo, hinge)
            hp = m.parent[ha]
            rel_ha = w[hp][:3, :3].T @ w[ha][:3, :3] @ armsheets.rest_local(m, ha).T
            axis_h = w[hp][:3, :3].T @ w[fo][:3, :3] @ a_fo
            _, roll_ha = armsheets.swing_twist(rel_ha, axis_h / np.linalg.norm(axis_h))
            out["hyper"] = max(out["hyper"], -float(swing @ hinge))
            out["side"] = max(out["side"], abs(float(swing @ across)))
            out["roll_upper"] = max(out["roll_upper"], abs(roll_up))
            out["roll_fore"] = max(out["roll_fore"], abs(roll_fo))
            out["roll_hand"] = max(out["roll_hand"], abs(roll_ha))
        return out

    def depths(self, w, gun_tris):
        """(pen, below, gun below, head) in pixels."""
        into = np.linalg.inv(w[self.chest])
        hw = w[self.m.index["Head"]]
        centre = hw[:3, :3] @ self.head[0] + hw[:3, 3]
        pen = below = head = 0.0
        for side in SIDES:
            el, wr, pa = (self.point(w, side + b) for b in ("ForeArm", "Hand", "HandLocator"))
            tip = pa + (pa - wr) * 0.8
            for q in [el + (wr - el) * s for s in (0.25, 0.5, 0.75, 1.0)] + [pa, tip]:
                q0 = into[:3, :3] @ q + into[:3, 3]
                if q0[1] >= self.hip:
                    pen = max(pen, self.arms.depth(self.rest, q0))
                head = max(head, self.head[1] - float(np.linalg.norm(q - centre)))
            for q in (el, wr, pa, tip):
                below = max(below, -float(q[1]))
        return pen, below, max(0.0, -float(gun_tris[:, :, 1].min())), head


def measure(probe, gun, layers, length, loop, reload):
    m = probe.m
    cm = m.bpp * 100
    n = max(2, int(round(length * 30)))
    times = [length * k / n for k in range(n + (0 if loop else 1))] if length > 0 else [0.0]
    out = {"hyper": 0.0, "side": 0.0, "roll_upper": 0.0, "roll_fore": 0.0, "roll_hand": 0.0, "step": 0.0, "pen": 0.0,
           "head": 0.0, "below": 0.0, "gun": 0.0}
    anchor, worlds = [], []
    for t in times:
        w = pose(m, layers(t))
        worlds.append(w)
        for k, v in probe.angles(w).items():
            out[k] = max(out[k], v)
        visible = shown(layers(t))
        tris, spot = gun.world(m, w)
        anchor.append(float(np.linalg.norm(tac.palm(m, w) - spot)) * cm)
        pen, below, under, head = probe.depths(w, tris)
        out["pen"] = max(out["pen"], pen * cm)
        out["head"] = max(out["head"], head * cm)
        out["below"] = max(out["below"], below * cm)
        out["gun"] = max(out["gun"], under * cm if visible else 0.0)
    # The muzzle (the gun's -y in the locator): pitch above the horizon and yaw right of ahead, at the first key and
    # averaged over the clip.
    dirs = [tac.locator(m, w)[:3, :3] @ np.array([0.0, -1, 0]) for w in worlds]
    angles = [(math.degrees(math.atan2(d[1], math.hypot(d[0], d[2]))), math.degrees(math.atan2(d[0], -d[2])))
              for d in dirs]
    muzzle = [round(angles[0][0], 1), round(angles[0][1], 1)]
    muzzle_mean = [round(float(np.mean([a[0] for a in angles])), 1), round(float(np.mean([a[1] for a in angles])), 1)]
    bones = [m.index[s + b] for s in SIDES for b in ("Arm", "ForeArm", "Hand")]
    seq = list(range(len(worlds))) + ([0] if loop and len(worlds) > 1 else [])
    for a, b in zip(seq, seq[1:]):
        r = np.einsum("bji,bjk->bik", worlds[a][bones, :3, :3], worlds[b][bones, :3, :3])
        ang = np.degrees(np.arccos(np.clip((np.trace(r, axis1=1, axis2=2) - 1) / 2, -1, 1)))
        out["step"] = max(out["step"], float(ang.max()))
    out = {k: round(v, 1) for k, v in out.items()}
    out["muzzle"] = muzzle
    out["muzzle_mean"] = muzzle_mean
    a = np.array(anchor)
    out["anchor"] = ([round(float(a.min()), 2), round(float(np.median(a)), 2), round(float(np.mean(a < 2.0)), 2)]
                     if reload else [round(float(a.mean()), 2), round(float(a.max()), 2)])
    out["end_anchor"] = round(float(a[-1]), 2)
    return out


def render(probe, w, gun, view, visible=True):
    m = probe.m
    tris, spot = gun.world(m, w)
    if not visible:
        tris = tris[:0]
    centre = (probe.point(w, "LeftArm") + probe.point(w, "RightArm")) / 2
    shift = np.array([-centre[0], (HALF - 0.1) / m.bpp - centre[1], -centre[2]])
    moved = w.copy()
    moved[:, :3, 3] += shift
    dots = [(tac.palm(m, w) + shift, (60, 220, 90)), (spot + shift, (240, 70, 60))]
    return tac.render(m, moved, tris + shift, view, size=SIZE, half=HALF, dots=dots)


def main():
    old_dir, new_dir, shots, metrics_path, jar = sys.argv[1:6]
    models = sys.argv[6:]
    os.makedirs(shots, exist_ok=True)
    os.environ["FPBENCH_TACZ_JAR"] = jar
    resource = json.load(open(SOLDIER))
    guns = {}
    for cls, gid in GUNS.items():
        share = None
        if cls != "pistol":
            pts = soldierdata.tacz_points(gid, jar)
            share = resource["classes"][cls]["anchor"][1] / pts[:, :, 1].min()
        guns[cls] = tac.GunShape(gid, jar, share)
    wanted = os.environ.get("HM_GROUPS", "aim,fire,reload,crawl").split(",")
    classes = os.environ.get("HM_CLASSES", "rifle,pistol,rpg").split(",")
    report = {}
    for name in models:
        model = loco.Model(os.path.join(new_dir, name))
        probe = Probe(model)
        sets = {which: json.load(open(os.path.join(d, name, "main.json")))["animations"]
                for which, d in (("old", old_dir), ("new", new_dir))}
        for cls in classes:
            per = {which: {g[0]: g for g in groups(clips, cls) + stand_groups(clips, cls)}
                   for which, clips in sets.items()}
            # A draw the old set lacks: its hold alone over the new draw's time; a draw the new set lacks: none.
            for group, entry in list(per["old"].items()):
                if entry[2] is None:
                    if group in per["new"] and per["new"][group][2] is not None:
                        per["old"][group] = (group, entry[1], per["new"][group][2], entry[3])
                    else:
                        del per["old"][group]
            per["new"] = {g: e for g, e in per["new"].items() if e[2] is not None}
            for group in [g for g in ORDER if g in wanted and g in per["new"]]:
                row = {}
                for which in sets:
                    if group in per[which]:
                        _, layers, length, loop = per[which][group]
                        row[which] = measure(probe, guns[cls], layers, length, loop, group.endswith("reload"))
                report.setdefault(name, {})[f"{group}:{cls}"] = row
                print(name, group, cls, row, flush=True)
            if os.environ.get("HM_NO_SHEETS"):
                continue
            sheet_groups = [("prone", ["aim", "fire"]), ("prone_reload", ["reload"]), ("prone_crawl", ["crawl"]),
                            ("prone_draw", ["prone_draw"]),
                            ("stand", ["stand_hold", "stand_aim", "stand_hold_fire", "stand_aim_fire",
                                       "stand_hold_semi"]), ("stand_reload", ["stand_reload"]),
                            ("stand_run", ["stand_run"]), ("stand_draw", ["stand_draw"])]
            for stem, members in sheet_groups:
                members = [g for g in members if g in wanted and g in per["new"]]
                if not members:
                    continue
                rows = []
                for view in ("side", "front"):
                    for which in sets:
                        tiles = []
                        for group in members:
                            if group not in per[which]:
                                continue
                            _, layers, length, _ = per[which][group]
                            stamps = ((0.0, 1 / 30, 0.1) if group == "fire" else (1 / 15, 0.4)
                                      if group.startswith("stand_") and ("fire" in group or "semi" in group) else
                                      (0.0,) if group in ("stand_hold", "stand_aim") else
                                      tuple(length * s for s in (0, 1 / 4, 2 / 4, 3 / 4)) if group == "stand_run" else
                                      (0.0, length / 3, 2 * length / 3) if group == "aim" and len(members) > 1 else
                                      tuple(length * s / 6 for s in range(7)) if group.endswith("draw") else
                                      tuple(length * s for s in (0, 1 / 6, 2 / 6, 3 / 6, 4 / 6, 5 / 6)))
                            for t in stamps:
                                w = pose(model, layers(t))
                                tiles.append((f"{group} {t:.2f}s", render(probe, w, guns[cls], view,
                                                                          shown(layers(t)))))
                        if tiles:
                            rows.append((f"{which} {view}", tiles))
                tac.sheet(rows, os.path.join(shots, f"{name}_{stem}_{cls}.png"),
                          f"{name} {stem.replace('_', ' ')} {cls} (old = classic, new = HumanMega arms + gun; "
                          f"green = left palm, red = gun anchor)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    keys = ["anchor", "end_anchor", "hyper", "side", "roll_upper", "roll_fore", "roll_hand", "step", "pen", "head",
            "below", "gun", "muzzle", "muzzle_mean"]
    lines = ["| model | clip | " + " | ".join(f"{k} old / new" for k in keys) + " |", "|---|---|" + "---|" * len(keys)]
    fmt = lambda v: "/".join(f"{x:g}" for x in v) if isinstance(v, list) else f"{v:.1f}"
    for name, rows in report.items():
        for clip, row in rows.items():
            lines.append(f"| {name} | {clip} | " + " | ".join(
                f"{fmt(row['old'].get(k, 0.0)) if 'old' in row else '-'} / {fmt(row['new'][k])}" for k in keys) + " |")
    with open(os.path.splitext(metrics_path)[0] + ".md", "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
