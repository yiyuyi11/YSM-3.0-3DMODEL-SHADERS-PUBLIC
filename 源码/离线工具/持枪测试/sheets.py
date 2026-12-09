#!/usr/bin/env python3
"""tac:* clips of imported models posed offline, with the TACZ default gun in the right hand; contact sheets and a
left-hand-to-grip metric, old clips (one dump) against new (another).

    python3 tools/tac/sheets.py <old dumps> <new dumps> <shots dir> <metrics.json> <TACZ jar> model...

A dump dir holds <model>/{main.json, model.json, mesh.bin} (tools/loco LocoDump). Clips are layered like YSM's
controllers (a later clip replaces the bones it keys): main (tac:idle) < hold_mainhand (tac:aim / tac:hold) < fire
(tac:*:fire, tac:reload). Keys follow YSM (rotation degrees, x and y negated, added to the rest; position x negated),
linear between keys; Molang with ysm.head_pitch at the sheet's pitch, everything else 0. The gun is the default pack's
model at the RightHandLocator through YSM's item layer and TACZ's third-person transform (motion/soldierdata.py
tacz_chain) at item scale 0.7. Metric: left palm (LeftHandLocator) to the gun's handguard anchor (rifle, rpg: the
underside at the reference hand's share of grip-to-muzzle, per gun) in cm.
"""
import json
import math
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "loco"))
sys.path.insert(0, os.path.join(HERE, "..", "fpbench"))
sys.path.insert(0, os.path.join(HERE, "..", "..", "motion"))
import metrics as loco  # noqa: E402
from fpb import molang, raster  # noqa: E402
import soldierdata  # noqa: E402

ITEM_SCALE = 0.7
SHARE = {"rifle": None, "rpg": None}  # filled from the resource's anchors when given, else measured below
GUNS = {"rifle": ("tacz:m4a1", "tacz:ak47"), "pistol": ("tacz:glock_17", "tacz:deagle"), "rpg": ("tacz:rpg7",)}


class Clips:
    def __init__(self, path):
        self.clips = json.load(open(path))["animations"]

    def length(self, name):
        c = self.clips[name]
        if "animation_length" in c:
            return float(c["animation_length"])
        last = 0.0
        for chans in c.get("bones", {}).values():
            for ch in chans.values():
                if isinstance(ch, dict) and "vector" not in ch:
                    last = max([last] + [float(k) for k in ch])
        return last


def value(v, env):
    if isinstance(v, list):
        return np.array([molang.evaluate(x, env) for x in (v if len(v) == 3 else v * 3)][:3], float)
    if isinstance(v, dict):
        return value(v.get("post", v.get("pre", v.get("vector"))), env)
    return np.array([molang.evaluate(v, env)] * 3, float)


def channel(ch, t, env):
    if isinstance(ch, list) or not isinstance(ch, dict) or "vector" in ch:
        return value(ch if not isinstance(ch, dict) else ch["vector"], env)
    keys = sorted(ch, key=float)
    times = [float(k) for k in keys]
    if t <= times[0]:
        return value(ch[keys[0]], env)
    if t >= times[-1]:
        return value(ch[keys[-1]], env)
    i = max(j for j, x in enumerate(times) if x <= t)
    a, b = ch[keys[i]], ch[keys[i + 1]]
    pre = b.get("pre", b.get("post")) if isinstance(b, dict) else b
    s = (t - times[i]) / (times[i + 1] - times[i])
    return value(a, env) * (1 - s) + value(pre, env) * s


def pose(model, layers, pitch):
    """layers: [(clip json, time)] lowest first; returns world matrices (bones, 4, 4) in pixels."""
    env = {"ysm.head_pitch": pitch, "ysm.head_yaw": 0.0, "math.abs": abs}
    rot = model.rest.copy()
    pos = np.zeros_like(rot)
    for clip, t in layers:
        for bone, chans in clip.get("bones", {}).items():
            i = model.index.get(bone)
            if i is None:
                continue
            if "rotation" in chans:
                k = channel(chans["rotation"], t, env)
                rot[i] = model.rest[i] + np.radians([-k[0], -k[1], k[2]])
            if "position" in chans:
                pos[i] = channel(chans["position"], t, env)
    w = np.zeros((len(model.names), 4, 4))
    for i in model.order:
        r = loco.rot_zyx(rot[i][None])[0]
        p = model.pivot[i]
        local = np.eye(4)
        local[:3, :3] = r
        local[:3, 3] = p + pos[i] * np.array([-1.0, 1, 1]) - r @ p
        w[i] = local if model.parent[i] < 0 else w[model.parent[i]] @ local
    return w


def locator(model, w):
    i = model.index["RightHandLocator"]
    m = w[i].copy()
    m[:3, 3] = w[i][:3, :3] @ model.pivot[i] + w[i][:3, 3]
    return m


class GunShape:
    """A default gun's triangles and anchor in RightHandLocator pixels (before the item scale)."""

    def __init__(self, gun_id, jar, share):
        self.tris = soldierdata.tacz_points(gun_id, jar)
        if share is None:
            self.anchor = np.zeros(3)
        else:
            y = share * self.tris[:, :, 1].min()
            self.anchor = np.array([0.0, y, soldierdata.underside(self.tris, y)])

    def world(self, model, w):
        m = locator(model, w)
        t = self.tris * ITEM_SCALE
        return np.einsum("ij,nkj->nki", m[:3, :3], t) + m[:3, 3], m[:3, :3] @ (self.anchor * ITEM_SCALE) + m[:3, 3]


def palm(model, w, side="Left"):
    i = model.index[side + "HandLocator"]
    return w[i][:3, :3] @ model.pivot[i] + w[i][:3, 3]


def clearance(model, w):
    """Smallest signed distance (pixels; negative = inside) from the right forearm and hand (points from elbow to
    wrist to palm) to the torso: skinned vertices whose main bone is under UpBody but not under an arm or the head,
    signed by the nearest vertex's normal."""
    if not hasattr(model, "torso"):
        def under(root):
            r = model.index.get(root, -2)
            out = np.zeros(len(model.names), bool)
            for i in range(len(model.names)):
                j = i
                while j >= 0 and j != r:
                    j = model.parent[j]
                out[i] = j == r
            return out
        main = model.joints[np.arange(len(model.joints)), np.argmax(model.weights, 1)]
        bones = under("UpBody") & ~under("RightArm") & ~under("LeftArm") & ~under("AllHead")
        model.torso = bones[main]
    joints, weights = model.joints[model.torso], model.weights[model.torso]
    mats = np.einsum("vk,vkij->vij", weights, w[joints])
    p = np.einsum("vij,vj->vi", mats[:, :3, :3], model.positions[model.torso]) + mats[:, :3, 3]
    n = np.einsum("vij,vj->vi", mats[:, :3, :3], model.normals[model.torso])
    pivot = lambda name: w[model.index[name]][:3, :3] @ model.pivot[model.index[name]] + w[model.index[name]][:3, 3]
    elbow, wrist, hand = pivot("RightForeArm"), pivot("RightHand"), pivot("RightHandLocator")
    samples = [elbow + (wrist - elbow) * s for s in np.linspace(0.2, 1, 5)] + [wrist + (hand - wrist) * 0.5, hand]
    best = np.inf
    for q in samples:
        d = np.linalg.norm(p - q, axis=1)
        k = int(np.argmin(d))
        best = min(best, d[k] * (1 if np.dot(q - p[k], n[k]) >= 0 else -1))
    return best


def seam(model, clips, cls):
    """Largest per-frame turn (degrees at 60 fps) of any bone tac:run:<cls> keys, world rotations with tac:run under
    it: (across the loop seam, everywhere else in the cycle)."""
    clip, legs = clips[f"tac:run:{cls}"], clips["tac:run"]
    length = float(legs["animation_length"])
    bones = [model.index[b] for b in clip["bones"] if b in model.index]
    times = [k / 60 for k in range(int(length * 60) + 2)]
    across = inside = 0.0
    previous = None
    for k, t in enumerate(times):
        r = pose(model, [(legs, t % length), (clip, t % length)], 0.0)[bones, :3, :3]
        if previous is not None:
            cos = (np.einsum("bij,bij->b", previous, r) - 1) / 2
            turn = float(np.degrees(np.arccos(np.clip(cos, -1, 1))).max())
            if int(times[k - 1] // length) != int(t // length):
                across = max(across, turn)
            else:
                inside = max(inside, turn)
        previous = r
    return across, inside


def render(model, w, gun_tris, view, size=(200, 280), half=1.15, dots=()):
    joints, weights = model.joints, model.weights
    mats = np.einsum("vk,vkij->vij", weights, w[joints])
    p = np.einsum("vij,vj->vi", mats[:, :3, :3], model.positions) + mats[:, :3, 3]
    b = model.bpp
    W, H = size
    scale = H / (2 * half)

    def project(pts):
        fwd, up, lat = -pts[..., 2] * b, pts[..., 1] * b, pts[..., 0] * b
        if view == "side":
            sx, depth = fwd * scale + W / 2, lat
        else:
            sx, depth = -lat * scale + W / 2, fwd
        return np.stack([sx, H - (up + 0.1) * scale], -1), 1.0 / (100.0 - depth)

    frame = raster.Frame(W, H, (34, 36, 42))
    light = np.array([0.3, 0.8, 0.5]) / np.linalg.norm([0.3, 0.8, 0.5])
    for tris, color in ((p[model.triangles], (0.86, 0.80, 0.76)), (gun_tris, (0.33, 0.35, 0.40))):
        n = np.cross(tris[:, 1] - tris[:, 0], tris[:, 2] - tris[:, 0])
        n /= np.maximum(np.linalg.norm(n, axis=1, keepdims=True), 1e-9)
        shade = np.repeat((0.45 + 0.55 * np.abs(n @ light))[:, None], 3, 1)
        xy, iw = project(tris)
        raster.draw(frame, raster.Textures(), xy, iw, np.zeros(tris.shape[:2] + (2,)), shade,
                    np.full(len(tris), -1), np.tile([color], (len(tris), 1)))
    image = Image.fromarray(frame.color)
    d = ImageDraw.Draw(image)
    for pt, col in dots:
        (x, y), _ = project(np.asarray(pt))
        d.ellipse([x - 3, y - 3, x + 3, y + 3], outline=col, width=2)
    return image


def sheet(rows, path, title):
    """rows: [(label, [(caption, image)])]."""
    tw, th = rows[0][1][0][1].size
    out = Image.new("RGB", (60 + tw * max(len(r[1]) for r in rows), 22 + (th + 14) * len(rows)), (20, 20, 24))
    d = ImageDraw.Draw(out)
    d.text((6, 4), title, fill=(230, 230, 230))
    for r, (label, tiles) in enumerate(rows):
        y = 22 + r * (th + 14)
        d.text((4, y + th // 2), label, fill=(230, 230, 120))
        for c, (caption, im) in enumerate(tiles):
            out.paste(im, (60 + c * tw, y + 12))
            d.text((62 + c * tw, y), caption, fill=(200, 200, 200))
    out.save(path)


def main():
    old_dir, new_dir, shots, metrics_path, jar = sys.argv[1:6]
    models = sys.argv[6:]
    os.makedirs(shots, exist_ok=True)
    resource = json.load(open(os.environ.get("TACZ_SOLDIER", "/tmp/TacAnim/tacz_soldier.json")))
    shares = {}
    for cls in ("rifle", "rpg"):
        anchor = resource["classes"][cls]["anchor"]
        pts = soldierdata.tacz_points(GUNS[cls][0], jar)
        shares[cls] = anchor[1] / pts[:, :, 1].min() if pts[:, :, 1].min() else 0.0
    guns = {g: GunShape(g, jar, shares.get(cls)) for cls, ids in GUNS.items() for g in ids}
    report = {}
    for name in models:
        rows_env = os.environ.get("TAC_ROWS")
        model = loco.Model(os.path.join(rows_env.split(",")[-1].split("=", 1)[1] if rows_env else new_dir, name))
        sets = {} if rows_env else {"old": Clips(os.path.join(old_dir, name, "main.json")).clips,
                                    "new": Clips(os.path.join(new_dir, name, "main.json")).clips}
        if os.environ.get("TAC_ROWS"):  # "label=dumps dir,..." in place of old / new, e.g. three revisions
            sets = {label: Clips(os.path.join(path, name, "main.json")).clips for label, path in
                    (row.split("=", 1) for row in os.environ["TAC_ROWS"].split(","))}
        lengths = {k: Clips.__new__(Clips) for k in sets}
        for k in sets:
            lengths[k].clips = sets[k]
        cm = model.bpp * 100
        idle = lambda clips: (clips["tac:idle"], 0.0) if "tac:idle" in clips else ({}, 0.0)

        def layers(clips, cls, state, extra=None, t=0.0):
            out = [idle(clips), (clips[f"tac:{state}:{cls}"], 0.0)]
            if extra:
                out.append((clips[extra], t))
            return out

        def run_layers(clips, cls, t):
            """Sprinting with a gun: tac:run (legs, main) and tac:run:<class> (hold) from the same start."""
            return [(clips["tac:run"], t % lengths[last].length("tac:run")), (clips[f"tac:run:{cls}"], t)]

        # ---- metric
        rep = report.setdefault(name, {})
        last = list(sets)[-1]
        classes = os.environ.get("TAC_CLASSES", "rifle,rpg,pistol").split(",")
        for cls in [c for c in ("rifle", "rpg", "pistol") if c in classes]:
            for which, clips in sets.items():
                for gid in GUNS[cls]:
                    gun = guns[gid]
                    row = {}
                    for state in ("aim", "hold"):
                        for fire in (None, f"tac:{state}:fire:{cls}"):
                            n = lengths[which].length(fire) if fire else 0.0
                            for pitch in (-45.0, 0.0, 45.0):
                                ds = []
                                for t in np.linspace(0, n, 9 if fire else 1):
                                    w = pose(model, layers(clips, cls, state, fire, t), pitch)
                                    ds.append(np.linalg.norm(palm(model, w) - gun.world(model, w)[1]) * cm)
                                row.setdefault(f"{state}{':fire' if fire else ''}", []).extend(ds)
                    rel = f"tac:reload:{cls}"
                    n = lengths[which].length(rel)
                    ds = [np.linalg.norm(palm(model, w) - gun.world(model, w)[1]) * cm for w in
                          (pose(model, layers(clips, cls, "hold", rel, t), 0.0) for t in np.linspace(0, n, 41))]
                    run = lengths[which].length("tac:run")
                    row["run"] = [np.linalg.norm(palm(model, w) - gun.world(model, w)[1]) * cm for w in
                                  (pose(model, run_layers(clips, cls, t), 0.0) for t in np.linspace(0, run, 13))]
                    if cls == "pistol":  # one-handed sprint: the gun arm's clearance to the torso instead
                        row["clear"] = [clearance(model, pose(model, run_layers(clips, cls, t), 0.0)) * cm
                                        for t in np.linspace(0, run, 13)]
                    out = {k: [round(float(np.mean(v)), 2), round(float(np.max(v)), 2)] for k, v in row.items()}
                    if "clear" in row:
                        out["clear"] = [round(float(np.min(row["clear"])), 2), round(float(np.mean(row["clear"])), 2)]
                    out["seam"] = [round(v, 1) for v in seam(model, clips, cls)]
                    out["reload"] = [round(float(np.min(ds)), 2), round(float(np.median(ds)), 2),
                                     round(float(np.mean(np.array(ds) < 2.0)), 2)]
                    rep.setdefault(cls, {}).setdefault(which, {})[gid] = out
        # ---- sheets
        for view in ("side", "front"):
            def tile(clips, cls, state, extra, t, pitch, gid, caption, run=False):
                w = pose(model, run_layers(clips, cls, t) if run else layers(clips, cls, state, extra, t), pitch)
                tris, anchor = guns[gid].world(model, w)
                return caption, render(model, w, tris, view, dots=[(palm(model, w), (60, 220, 90)),
                                                                   (anchor, (240, 70, 60))])

            def hold_tiles(clips, cls, gid):
                rel = f"tac:reload:{cls}"
                n = lengths[last].length(rel) if rel in clips else 0
                return ([tile(clips, cls, "hold", None, 0, p, gid, f"hold pitch {p:+.0f}") for p in (-45, 0, 45)]
                        + [tile(clips, cls, "hold", f"tac:hold:fire:{cls}", 0.1, 0, gid, "hold fire 0.10s"),
                           tile(clips, cls, "hold", rel, n / 2, 0, gid, f"reload {n / 2:.2f}s")])
            kinds = os.environ.get("TAC_SHEETS", "aim,fire,reload,run").split(",")
            if "hold" in kinds and "rpg" in classes:  # rifle and pistol come with the sheets below
                sheet([(which, hold_tiles(clips, "rpg", "tacz:rpg7")) for which, clips in sets.items()],
                      os.path.join(shots, f"{name}_rpg_hold_{view}.png"),
                      f"{name} rpg hold (tacz:rpg7, {view}; green = left palm, red = handguard anchor)")
            if "run" in kinds:
                for cls, gid in [(c, g) for c, g in (("rifle", "tacz:m4a1"), ("pistol", "tacz:glock_17"),
                                                    ("rpg", "tacz:rpg7")) if c in classes]:
                    n = lengths[last].length("tac:run")
                    rows = [(which, [tile(clips, cls, None, None, n * s, 0, gid, f"sprint {n * s:.2f}s", True)
                                     for s in (0, 1 / 6, 2 / 6, 3 / 6, 4 / 6, 5 / 6)]) for which, clips in sets.items()]
                    sheet(rows, os.path.join(shots, f"{name}_{cls}_run_{view}.png"),
                          f"{name} {cls} sprint ({gid}, {view}; tac:run legs + tac:run:{cls}; old = fitted default, new = "
                          f"WeaponHold carry on the Endfield sprint torso; green = left palm, red = gun anchor)")
            for cls, gid in (("rifle", "tacz:m4a1"), ("pistol", "tacz:glock_17")) if set(kinds) - {"run"} else ():
                rows = {"aim": [], "fire": [], "reload": [], "hold": []}
                for which, clips in sets.items():
                    rows["aim"].append((which, [tile(clips, cls, "aim", None, 0, p, gid, f"aim pitch {p:+.0f}")
                                                for p in (-45, 0, 45)]
                                        + [tile(clips, cls, "hold", None, 0, 0, gid, "hold")]))
                    rows["hold"].append((which, hold_tiles(clips, cls, gid)))
                    fire = f"tac:aim:fire:{cls}"
                    n = lengths[which].length(fire)
                    rows["fire"].append((which, [tile(clips, cls, "aim", fire, t, 0, gid, f"aim fire {t:.2f}s")
                                                 for t in (0, 0.05, 0.1, n / 2)]
                                         + [tile(clips, cls, "hold", f"tac:hold:fire:{cls}", 0.1, 0, gid,
                                                 "hold fire 0.10s")]))
                    rel = f"tac:reload:{cls}"
                    n = lengths[which].length(rel)
                    rows["reload"].append((which, [tile(clips, cls, "hold", rel, n * s, 0, gid, f"reload {n * s:.2f}s")
                                                   for s in (0, 0.2, 0.4, 0.5, 0.6, 0.8, 1.0)]))
                for kind, r in [(k, r) for k, r in rows.items() if k in kinds]:
                    sheet(r, os.path.join(shots, f"{name}_{cls}_{kind}_{view}.png"),
                          f"{name} {cls} {kind} ({gid}, {view}; old = TaczRetarget, new = TacReference; green = left "
                          f"palm, red = handguard anchor)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    lines = ["| model | class | gun | clips | aim mean/max | hold mean/max | aim fire mean/max | hold fire mean/max |"
             " sprint mean/max | sprint seam / interior max deg per frame | pistol sprint arm clearance min/mean |"
             " reload min / median / share < 2 cm |", "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for name, classes in report.items():
        for cls, whiches in classes.items():
            for which, per in whiches.items():
                for gid, out in per.items():
                    cell = lambda k: "/".join(f"{x:.1f}" for x in out.get(k, [])) or "-"
                    lines.append(f"| {name} | {cls} | {gid.split(':')[1]} | {which} | {cell('aim')} | {cell('hold')} | "
                                 f"{cell('aim:fire')} | {cell('hold:fire')} | {cell('run')} | {cell('seam')} | "
                                 f"{cell('clear')} | "
                                 f"{cell('reload')} |")
    with open(os.path.splitext(metrics_path)[0] + ".md", "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
