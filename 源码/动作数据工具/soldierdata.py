#!/usr/bin/env python3
"""Human Soldier clips (Female) -> tacz_soldier.json for TacReference.java.

The clips are motion data keyed by the author in Blender with AI assistance and brought back into Unity (made for the
author's own game in development). This script ships no animation data.

    python3 motion/soldierdata.py <HumanSoldierAnimationsFREE-GodotUnreal.zip> <FBX2glTF binary> <TACZ jar> <out.json>
        [--combatgirls <CombatGirls per-frame JSON folder>]

- FBX2glTF (godotengine release, 30 fps bake) turns each FBX into glTF; the rig reads in meters, Y up, facing +Z,
  character right at -X. Everything below is converted to YSM's model axes (facing -Z, right at +X): (x, y, z) ->
  (-x, y, -z).
- Per frame (30 fps): chest and head turns from the standing idle (Idle01 frame 0, arms down like the imported rest
  pose); palms (B-handProp) and elbows relative to each shoulder carried by the chest turn (meters); hand turns from
  idle; the world rotation the RightHandLocator needs for a TACZ gun to lie like the reference gun (weapons hang on
  B-handProp.R, offsets from the pack's Unity prefabs); the left palm on the gun (meters, from an anchor point on the
  gun, in the locator's axes) and how much the left hand is on the gun (0..1).
- Hold (tac:hold) is the aim pose (the gun stays raised; the importer uses the aim frames), reloads start and end on
  it.
- Carry (tac:run): the arms and gun of the pack's upper-body WeaponHold pose (rifle Rifle01, a diagonal low port;
  rpg Bazooka01), relative to the chest, so the importer layers it on the model's own sprint torso. The left palm sits
  at the class's anchor. Pistols have no WeaponHold pose and sprint one-handed (the importer keeps today's raised arm).
- TACZ: per class the anchor on the third-person gun (default pack m4a1 + ak47, glock_17 + deagle, rpg7, in
  RightHandLocator pixels before the model's item scale), and the default pack's reload times (class medians of the
  tactical feed / cooldown, plus guns more than 15 % off their class median within a 0.5-2.5x warp), and the same
  for empty reloads under reload.empty (TacReference makes tac:reload_empty clips from them).
- --combatgirls: the rifle's fire clips from CombatGirls 1.3.1 (same origin): aim_fire (the
  class's, for automatic guns) is one shot of R_AutoShoot, semi_fire (default-pack rifle-class guns that only fire
  single shots, listed under "semi") is R_Shoot at SEMI_SHARE of its motion; both keyed on every source key
  ("key_fps"). See cg_fire. The rifle's reload is R_Reload, mirrored so the gun stays in the right hand while the left
  hand works the magazine (cg_reload).
"""
import json
import math
import os
import re
import shutil
import statistics
import struct
import subprocess
import sys
import tempfile
import zipfile

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools", "fpbench"))

FPS = 30
CLASSES = {
    # class: (pack weapon folder / clip prefix, weapon model, prefab offset under B-handProp.R (Unity), TACZ
    # calibration guns)
    "rifle": ("AssaultRifle", "AssaultRifle", (0.0, 0.023, 0.0), ("tacz:m4a1", "tacz:ak47")),
    "pistol": ("Gun", "Gun", (0.0, 0.017, 0.003), ("tacz:glock_17", "tacz:deagle")),
    "rpg": ("Bazooka", "Bazooka", (0.0, 0.015, 0.0), ("tacz:rpg7",)),
}
# Every weapon prefab turns 90 degrees about Unity's Y (x, y, z, w); glTF mirrors x: (x, -y, -z, w).
PREFAB_ROTATION = (0.0, -0.7071068, 0.0, 0.7071068)
# Gun model (glTF mesh axes: forward +Z, up +Y, left +X) -> TACZ RightHandLocator axes (forward -Y, up -Z, left -X).
MESH_TO_LOCATOR = np.array([[-1.0, 0, 0], [0, 0, -1.0], [0, -1.0, 0]])
NATIVE = np.diag([-1.0, 1.0, -1.0])
OVERRIDE_SHARE = 0.15
# Palm centre below a handguard the left hand holds, meters (the TACZ anchor is the handguard's underside).
PALM_DROP = 0.008
# Source clips per class (aim, fire, reload): the pack's Gun_Aim01 is one-handed with the left hand at the hip, TACZ
# holds pistols in both hands, so pistols take Aim02 and the reload that starts from it.
SOURCE_CLIPS = {"rifle": ("Aim01", "Aim01_Shoot01", "Reload01"), "pistol": ("Aim02", "Aim02_Shoot01", "Reload02"),
                "rpg": ("Aim01", "Aim01_Shoot01", "Reload01")}
# Sprint carries: the WeaponHold pose per class.
CARRY = {"rifle": "Rifle01", "rpg": "Bazooka01"}
WARP_RANGE = (0.5, 2.5)


# ---------------------------------------------------------------------------------------------------------- glTF
def qmat(q):
    x, y, z, w = np.asarray(q, float) / np.linalg.norm(q)
    return np.array([[1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
                     [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
                     [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)]])


def mat_quat(m):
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


def trs(t, q, s=(1, 1, 1)):
    m = np.eye(4)
    m[:3, :3] = qmat(q) * np.asarray(s, float)
    m[:3, 3] = t
    return m


class Gltf:
    def __init__(self, path):
        self.d = json.load(open(path))
        base = os.path.dirname(path)
        self.bufs = [open(os.path.join(base, b["uri"]), "rb").read() for b in self.d["buffers"]]
        nodes = self.d["nodes"]
        self.names = [n.get("name") for n in nodes]
        self.idx = {n: i for i, n in enumerate(self.names)}
        self.parent = [-1] * len(nodes)
        for i, n in enumerate(nodes):
            for c in n.get("children", []):
                self.parent[c] = i
        self.rest = [(np.array(n.get("translation", [0, 0, 0]), float), np.array(n.get("rotation", [0, 0, 0, 1]), float),
                      np.array(n.get("scale", [1, 1, 1]), float)) for n in nodes]

    def accessor(self, i):
        a = self.d["accessors"][i]
        view = self.d["bufferViews"][a["bufferView"]]
        fmt, size = {5126: ("f", 4), 5123: ("H", 2), 5125: ("I", 4), 5121: ("B", 1)}[a["componentType"]]
        n = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}[a["type"]]
        offset = view.get("byteOffset", 0) + a.get("byteOffset", 0)
        stride = view.get("byteStride", size * n)
        buf = self.bufs[view["buffer"]]
        out = np.array([struct.unpack_from("<" + fmt * n, buf, offset + k * stride) for k in range(a["count"])], float)
        return out if n > 1 else out[:, 0]

    def frames(self):
        """Local matrices per frame (list of lists), on the longest channel's time grid."""
        a = self.d["animations"][0]
        chans, times = {}, None
        for c in a["channels"]:
            s = a["samplers"][c["sampler"]]
            t, v = self.accessor(s["input"]), self.accessor(s["output"])
            chans.setdefault(c["target"]["node"], {})[c["target"]["path"]] = (t, v)
            times = t if times is None or len(t) > len(times) else times
        out = []
        for f, time in enumerate(times):
            local = []
            for i, (t0, q0, s0) in enumerate(self.rest):
                ch = chans.get(i, {})
                vals = []
                for path, default in (("translation", t0), ("rotation", q0), ("scale", s0)):
                    if path in ch:
                        t, v = ch[path]
                        vals.append(np.array([np.interp(time, t, v[:, j]) for j in range(v.shape[1])]))
                    else:
                        vals.append(default)
                local.append(trs(*vals))
            out.append(local)
        return times, out

    def world(self, local):
        world = [None] * len(local)
        for i in range(len(local)):
            chain, j = [], i
            while j >= 0 and world[j] is None:
                chain.append(j)
                j = self.parent[j]
            for k in reversed(chain):
                p = self.parent[k]
                world[k] = local[k] if p < 0 else world[p] @ local[k]
        return world

    def positions(self):
        return np.concatenate([self.accessor(p["attributes"]["POSITION"]) for m in self.d["meshes"]
                               for p in m["primitives"]])


def convert(fbx2gltf, fbx, out_dir):
    name = os.path.splitext(os.path.basename(fbx))[0].split("@")[-1]
    subprocess.run([fbx2gltf, "--anim-framerate", "bake30", "-o", os.path.join(out_dir, name), fbx], check=True,
                   capture_output=True)
    return Gltf(os.path.join(out_dir, name + "_out", name + ".gltf"))


# ---------------------------------------------------------------------------------------------------------- TACZ
def tacz_chain(gun):
    """TACZ gun model space (blocks, fpbench part matrices) -> RightHandLocator frame (blocks): YSM's
    CustomPlayerItemInHandLayer (translate 0, -1/16, -0.1; X -90), ItemRenderer's -0.5 shift for the builtin/entity
    model, GunItemTransforms.apply (translate 0.5, 2, 0.5; scale -1, -1, 1; thirdperson_hand positioning node inverse
    with the display's thirdperson scale; the scale about y 1.5)."""
    from fpb import tacz_gun as T
    s = (gun.display.get("transform", {}).get("scale", {}) or {}).get("thirdperson") or [1, 1, 1]
    m = T.tr(0, -1 / 16, -0.1) @ T.rx(math.radians(-90)) @ T.tr(-.5, -.5, -.5) @ T.tr(.5, 2, .5) @ T.sc(-1, -1, 1)
    path, part = [], gun.parts.get("thirdperson_hand")
    while part is not None:
        path.append(part)
        part = gun.parts.get(part.parent) if part.parent else None
    m = m @ T.tr(0, 1.5, 0)
    for part in path:  # node first, root last (GunItemTransforms iterates the root-first path backwards)
        m = m @ T.rx(-part.rot[0]) @ T.ry(-part.rot[1]) @ T.rz(-part.rot[2])
        if part.parent is not None:
            m = m @ T.tr(-part.x * s[0] / 16, -part.y * s[1] / 16, -part.z * s[2] / 16)
        else:
            m = m @ T.tr(-part.x * s[0] / 16, (1.5 - part.y / 16) * s[1], -part.z * s[2] / 16)
    return m @ T.tr(0, -1.5, 0) @ T.tr(0, 1.5, 0) @ T.sc(*s) @ T.tr(0, -1.5, 0)


def tacz_points(gun_id, jar):
    """Drawn triangles of a default-pack gun in RightHandLocator pixels (before the model's item scale)."""
    os.environ["FPBENCH_TACZ_JAR"] = jar
    from fpb import tacz_gun as T
    T.DEFAULT_TACZ_JAR = jar
    gun = T.Gun(gun_id, packs=[jar])
    state, _, touched = gun.pose("static_idle", 0.0, sway=False)
    tris = gun.triangles(gun.matrices(state), touched)[0]
    m = tacz_chain(gun)
    return (np.einsum("ij,nkj->nki", m[:3, :3], tris) + m[:3, 3]) * 16


def underside(tris, along, width=1.5):
    """Lowest drawn point (largest z: the gun's up is -z) of the triangles spanning y = along near the centre line;
    long boxes have vertices only at their ends, so a triangle counts when its y range covers along."""
    lo, hi = tris[:, :, 1].min(1), tris[:, :, 1].max(1)
    near = tris[(lo <= along) & (hi >= along) & (np.abs(tris[:, :, 0]).min(1) < width)]
    return float(near[:, :, 2].max()) if len(near) else 0.0


def reload_times(jar, kind="tactical"):
    """Default pack: {class: (median feed, median cooldown, {gun: (feed, cooldown)}, far)} from kind's reloads
    (tactical or empty; a gun without that kind takes the other)."""
    other = "empty" if kind == "tactical" else "tactical"
    from fpb import tacz_gun as T
    src = T.Source(jar)
    per = {"rifle": [], "pistol": [], "rpg": []}
    skipped = []
    for gun_id, root in sorted(src.guns.items()):
        ns, path = gun_id.split(":")
        index = src.json(f"{root}data/{ns}/index/guns/{path}.json")
        dns, dpath = index["data"].split(":")
        exact = f"{root}data/{dns}/data/guns/{dpath}.json"
        candidates = [exact] if src.has(exact) else [f for f in src.files if f.endswith(f"/{dpath}.json")]
        data = src.json(candidates[0]) if candidates else {}
        reload = data.get("reload") or {}
        feed, cooldown = reload.get("feed") or {}, reload.get("cooldown") or {}
        f = feed.get(kind, feed.get(other))
        c = cooldown.get(kind, cooldown.get(other))
        cls = index["type"] if index["type"] in ("pistol", "rpg") else "rifle"
        if f is None or c is None or c <= f:
            skipped.append((gun_id, index["type"], f, c))
            continue
        per[cls].append((gun_id, float(f), float(c)))
    out = {}
    for cls, guns in per.items():
        feed = statistics.median(g[1] for g in guns)
        cooldown = statistics.median(g[2] for g in guns)
        overrides, far = {}, []
        for gun_id, f, c in guns:
            if abs(c - cooldown) > OVERRIDE_SHARE * cooldown:
                warp = (f / feed, (c - f) / (cooldown - feed))
                if all(WARP_RANGE[0] <= w <= WARP_RANGE[1] for w in warp):
                    overrides[gun_id] = (f, c)
                else:
                    far.append((gun_id, f, c))
        out[cls] = (feed, cooldown, overrides, far)
    return out, skipped


# ---------------------------------------------------------------------------------------------------------- clips
class Rig:
    """The reference rig in YSM model axes; the idle reference pose (Idle01 frame 0)."""

    def __init__(self, idle):
        _, frames = idle.frames()
        self.g = idle
        w = idle.world(frames[0])
        self.idle = {n: self.native(w[idle.idx[n]]) for n in self.BONES}
        arm = []
        for side in ("L", "R"):
            sh, el, wr = (self.idle[f"B-{b}.{side}"][1] for b in ("upperArm", "forearm", "hand"))
            arm.append(np.linalg.norm(el - sh) + np.linalg.norm(wr - el))
        self.arm = float(np.mean(arm))

    BONES = ("B-chest", "B-head", "B-upperArm.L", "B-upperArm.R", "B-forearm.L", "B-forearm.R", "B-hand.L", "B-hand.R",
             "B-handProp.L", "B-handProp.R")

    @staticmethod
    def native(m):
        return NATIVE @ m[:3, :3] @ NATIVE, NATIVE @ m[:3, 3]


def clip_frames(rig, clip, weapon, prefab, anchor_ref, anchor_kind, gun_points):
    """Per frame: dict of the quantities TacReference reads (see the module docstring)."""
    _, frames = clip.frames()
    idle = rig.idle
    gun_local = trs((-prefab[0], prefab[1], prefab[2]), PREFAB_ROTATION)
    out = []
    for local in frames:
        w = clip.world(local)
        n = {b: Rig.native(w[clip.idx[b]]) for b in Rig.BONES}
        chest = n["B-chest"][0] @ idle["B-chest"][0].T
        rec = {"chest": chest, "head": n["B-head"][0] @ idle["B-head"][0].T}
        for side, key in (("R", "r"), ("L", "l")):
            origin = n["B-chest"][1] + chest @ (idle[f"B-upperArm.{side}"][1] - idle["B-chest"][1])
            rec[key + "origin"] = origin
            rec[key + "palm"] = n[f"B-handProp.{side}"][1] - origin
            rec[key + "elbow"] = n[f"B-forearm.{side}"][1] - origin
            rec[key + "hand"] = n[f"B-hand.{side}"][0] @ idle[f"B-hand.{side}"][0].T
        gun = w[clip.idx["B-handProp.R"]] @ gun_local
        rec["gun"] = NATIVE @ gun[:3, :3] @ MESH_TO_LOCATOR.T
        inv = np.linalg.inv(gun)
        palm_l = inv @ np.r_[w[clip.idx["B-handProp.L"]][:3, 3], 1]
        # From the anchor in the gun's own axes; the palm hangs PALM_DROP below a handguard it holds.
        drop = np.zeros(3) if anchor_kind == "grip" else np.array([0, 0, PALM_DROP])
        rec["lt"] = MESH_TO_LOCATOR @ (palm_l[:3] - anchor_ref) + drop
        if anchor_kind == "grip":
            d = np.linalg.norm(w[clip.idx["B-handProp.L"]][:3, 3] - w[clip.idx["B-handProp.R"]][:3, 3])
            rec["w"] = smooth(d, 0.08, 0.16)
        else:
            d = np.min(np.linalg.norm(gun_points - palm_l[:3], axis=1))
            rec["w"] = smooth(d, 0.08, 0.16)
        out.append(rec)
    return out


def smooth(d, near, far):
    x = min(max((d - near) / (far - near), 0.0), 1.0)
    return 1.0 - x * x * (3 - 2 * x)


def carry(rec, pull=1.0):
    """A frame relative to its chest: palms and elbows (pulled toward the shoulders by pull), hands and gun in the
    chest's turn from idle; chest and head identity."""
    c = rec["chest"].T
    new = dict(rec, chest=np.eye(3), head=np.eye(3), gun=c @ rec["gun"])
    for key in ("r", "l"):
        new[key + "palm"] = c @ rec[key + "palm"] * pull
        new[key + "elbow"] = c @ rec[key + "elbow"] * pull
        new[key + "hand"] = c @ rec[key + "hand"]
    return new


def pack(frames):
    rows = []
    for r in frames:
        row = []
        for key in ("chest", "head"):
            row += list(mat_quat(r[key]))
        for key in ("r", "l"):
            row += list(r[key + "palm"]) + list(r[key + "elbow"]) + list(mat_quat(r[key + "hand"]))
        row += list(mat_quat(r["gun"])) + list(r["lt"]) + [r["w"]]
        rows.append([round(float(v), 5) for v in row])
    return rows


def insert_time(frames):
    """Magazine insert: the left hand back on the gun after the frame where it was farthest from it."""
    w = [r["w"] for r in frames]
    far = int(np.argmin(w))
    for k in range(far, len(w)):
        if w[k] > 0.95:
            return k / FPS
    return (len(w) - 1) / FPS


# ------------------------------------------------------------------------------------------------- CombatGirls
# Rifle shots from CombatGirls 1.3.1 (same origin, no data files in the repo): the per-frame JSON exported from its
# Unity project, 60 fps samples of
# 30 fps clips with Unity Humanoid roles (Unity space: left-handed, x right, y up, z forward, meters). Only a shot's own
# motion is taken, from the clip's first frame (the aim) on: how chest, head and gun turn and the gun grip moves against
# the hips. It is laid onto the aim, so a fire clip starts exactly on the hold / aim pose and both hands stay on the
# gun.
UNITY = np.diag([1.0, 1.0, -1.0])
# Share of R_Shoot's motion a single shot keeps: the full one climbs the muzzle 19 degrees and holds it 0.2-0.5 s,
# too much for a third-person view (Main, v19 review).
SEMI_SHARE = 0.5


class CgClip:
    def __init__(self, folder, stem):
        path = next(os.path.join(folder, f) for f in sorted(os.listdir(folder)) if f.startswith(stem + "."))
        d = json.load(open(path))
        self.step = round(d["sampleRate"] / d["importedFrameRate"])  # samples per key of the source clip
        assert d["sampleRate"] / self.step == FPS, path
        self.parent = [b["parent"] for b in d["bones"]]
        self.names = [b["name"] for b in d["bones"]]
        self.role = {b["role"]: i for i, b in enumerate(d["bones"]) if b.get("role")}
        self.index = {}
        for i, b in enumerate(d["bones"]):
            self.index.setdefault(b["name"], i)
        self.frames = np.array([f["localTransforms"] for f in d["frames"]], float).reshape(len(d["frames"]), -1, 10)

    def world(self, f):
        out = [None] * len(self.parent)
        for i, p in enumerate(self.parent):
            local = trs(self.frames[f, i, :3], self.frames[f, i, 3:7], self.frames[f, i, 7:10])
            out[i] = local if p < 0 else out[p] @ local
        return out

    def arm(self):
        w = self.world(0)
        a, b, c = (w[self.role[r]][:3, 3] for r in ("RightUpperArm", "RightLowerArm", "RightHand"))
        return float(np.linalg.norm(b - a) + np.linalg.norm(c - b))

    def shot(self, f, world=False):
        """Sample f against the first, in YSM model axes: chest, head and gun turns and the gun grip's move (meters),
        relative to the hips in frame 0's axes, or in the world (the reference's whole body jolts with a single shot;
        the hips of a model holding a gun stay put, so its gun takes the move the reference's makes in the world)."""
        hips, grip = self.role["Hips"], self.index["Hand_R_Socket"]
        w0, w = self.world(0), self.world(f)
        h0 = np.eye(3) if world else w0[hips][:3, :3]
        rel = (lambda m, i: m[i][:3, :3]) if world else (lambda m, i: m[hips][:3, :3].T @ m[i][:3, :3])
        turns = [UNITY @ h0 @ rel(w, i) @ rel(w0, i).T @ h0.T @ UNITY
                 for i in (self.role["UpperChest"], self.role["Head"], self.index["Weapon_Rifle"])]
        if world:
            return turns, UNITY @ (w[grip][:3, 3] - w0[grip][:3, 3])
        at = lambda m: m[hips][:3, :3].T @ (m[grip][:3, 3] - m[hips][:3, 3])
        return turns, UNITY @ h0 @ (at(w) - at(w0))


def turn_deg(m):
    return math.degrees(math.acos(min(1.0, max(-1.0, (np.trace(m) - 1) / 2))))


def partial_turn(m, share):
    """The turn m with its angle scaled by share (same axis)."""
    angle = math.radians(turn_deg(m))
    if angle < 1e-9:
        return np.eye(3)
    axis = np.array([m[2, 1] - m[1, 2], m[0, 2] - m[2, 0], m[1, 0] - m[0, 1]]) / (2 * math.sin(angle))
    k = np.array([[0, -axis[2], axis[1]], [axis[2], 0, -axis[0]], [-axis[1], axis[0], 0]])
    return np.eye(3) + math.sin(angle * share) * k + (1 - math.cos(angle * share)) * (k @ k)


def first_rest(clip):
    """The sample where an automatic clip's first shot is over: its first key after moving back within half a degree
    and 2 mm of the first frame."""
    moved = False
    for f in range(clip.step, clip.frames.shape[0], clip.step):
        turns, move = clip.shot(f)
        off = max(turn_deg(m) for m in turns), np.linalg.norm(move)
        if moved and off[0] < 0.5 and off[1] < 0.002:
            return f
        moved = moved or off[0] > 1.0
    raise ValueError("no rest after the first shot")


def cg_fire(clip, aim, rig, end, steady=False, share=1.0):
    """A fire clip: the aim frame moved by the shot on the source keys up to sample end. Chest, head and gun take
    the shot's turns (hands turn with the gun), the gun grip moves as the reference's (scaled to the rig's arm) and the
    left palm rides on the gun. Automatic (an R_AutoShoot twitch): turns and move against the hips, palms against the
    shoulders turned with the chest, so the gun kicks with the torso. steady (R_Shoot): turns and move in the world at
    share of the reference's, palms against the aim's shoulders (TacReference keeps them there: first_shoulders), so
    the chest twist does not swing the gun sideways."""
    scale = rig.arm / clip.arm()
    chest = aim["rorigin"] - aim["chest"] @ (rig.idle["B-upperArm.R"][1] - rig.idle["B-chest"][1])
    grip0, left0 = aim["rorigin"] + aim["rpalm"], aim["lorigin"] + aim["lpalm"]
    frames = []
    for f in range(0, end + 1, clip.step):
        turns, move = clip.shot(f, world=steady)
        dc, dh, dg = turns if share == 1.0 else (partial_turn(m, share) for m in turns)
        rec = dict(aim, chest=dc @ aim["chest"], head=dh @ aim["head"], gun=dg @ aim["gun"])
        grip = grip0 + move * scale * share
        for side, palm in (("r", grip), ("l", grip + dg @ (left0 - grip0))):
            origin = aim[side + "origin"] if steady else chest + dc @ (aim[side + "origin"] - chest)
            rec[side + "palm"] = palm - origin
            rec[side + "elbow"] = dc @ aim[side + "elbow"]
            rec[side + "hand"] = dg @ aim[side + "hand"]
        frames.append(rec)
    # Keyed on every source key (the shots snap within one or two of them; the importer's 20 keys a second blur them).
    return {"loop": False, "key_fps": FPS, **({"first_shoulders": True} if steady else {}), "frames": pack(frames)}


# The reference's right hand works the magazine while it is this close to the gun mesh's origin (the magwell).
CG_WORK = 0.10
MIRROR = np.diag([-1.0, 1.0, 1.0])


def cg_reload(clip, aim, rig):
    """A rifle reload from R_Reload, and the source second the magazine work ends (TacReference puts it on TACZ's feed
    time). The reference holds its gun on the add_weapon_r socket by the handguard and works the magazine with its right
    hand. Our gun stays in the right hand, so the reload is mirrored: the gun cants the other way and turns and moves in
    the world as the reference's (palms against the aim's shoulders: first_shoulders), chest and head turn the mirrored
    way, and the left hand leaves the handguard for the reference right hand's (mirrored) spots on the gun while that
    hand is at the magwell, easing there over the reference's approach and back over its return. On the source keys."""
    socket = clip.names.index("add_weapon_r")
    mesh = next(i for i, n in enumerate(clip.names)
                if n == "Weapon_Rifle" and clip.names[clip.parent[i]] == "Weapon_Rifle")
    right, left = clip.index["Hand_R_Socket"], clip.index["Hand_L_Socket"]
    w0 = clip.world(0)
    held = np.linalg.inv(w0[socket]) @ w0[mesh]
    on_gun = lambda w, gun, i: gun[:3, :3].T @ (w[i][:3, 3] - gun[:3, 3])
    to_aim = UNITY @ w0[mesh][:3, :3]  # the gun's axes -> model axes at the aim
    keys = list(range(0, clip.frames.shape[0], clip.step))
    worlds = {f: clip.world(f) for f in keys}
    guns = {f: worlds[f][socket] @ held for f in keys}
    near = [f for f in keys if np.linalg.norm(on_gun(worlds[f], guns[f], right)) < CG_WORK]
    start, end, last = near[0], near[-1], keys[-1]
    grip_on_gun = np.r_[on_gun(w0, w0[mesh], right), 1.0]
    hold_left = to_aim @ on_gun(w0, w0[mesh], left)
    mirrored = lambda m: MIRROR @ UNITY @ m @ UNITY @ MIRROR
    ease = lambda x: min(max(x, 0.0), 1.0) ** 2 * (3 - 2 * min(max(x, 0.0), 1.0))
    scale = rig.arm / clip.arm()
    grip0, left0 = aim["rorigin"] + aim["rpalm"], aim["lorigin"] + aim["lpalm"]
    frames = []
    for f in keys:
        w, gun = worlds[f], guns[f]
        dc, dh = (mirrored(w[i][:3, :3] @ w0[i][:3, :3].T) for i in (clip.role["UpperChest"], clip.role["Head"]))
        dg = mirrored(gun[:3, :3] @ w0[mesh][:3, :3].T)
        move = MIRROR @ UNITY @ (gun @ grip_on_gun - w0[mesh] @ grip_on_gun)[:3]
        share = ease(f / start) if f < start else ease((last - f) / (last - end)) if f > end else 1.0
        spot = hold_left + share * (MIRROR @ to_aim @ on_gun(w, gun, right) - hold_left)
        rec = dict(aim, chest=dc @ aim["chest"], head=dh @ aim["head"], gun=dg @ aim["gun"], w=1.0,
                   lt=aim["lt"] + aim["gun"].T @ (spot - hold_left) * scale)
        grip = grip0 + move * scale
        for side, palm in (("r", grip), ("l", grip + dg @ (left0 - grip0))):
            rec[side + "palm"] = palm - aim[side + "origin"]
            rec[side + "elbow"] = dc @ aim[side + "elbow"]
            rec[side + "hand"] = dg @ aim[side + "hand"]
        frames.append(rec)
    return frames, end / (clip.step * FPS)


def semi_guns(jar):
    """Default-pack guns of YSM's rifle class (neither pistol nor rpg) that fire single shots only."""
    from fpb import tacz_gun as T
    src = T.Source(jar)
    out = []
    for gun_id, root in sorted(src.guns.items()):
        ns, path = gun_id.split(":")
        index = src.json(f"{root}data/{ns}/index/guns/{path}.json")
        dns, dpath = index["data"].split(":")
        file = f"{root}data/{dns}/data/guns/{dpath}.json"
        modes = [m.lower() for m in (src.json(file).get("fire_mode") or [])] if src.has(file) else []
        if index["type"] not in ("pistol", "rpg") and modes == ["semi"]:
            out.append(gun_id)
    return out


def main():
    pack_zip, fbx2gltf, jar, out_path = sys.argv[1:5]
    # --combatgirls <folder of the CombatGirls per-frame JSON>: rifle shots from CombatGirls (see cg_fire).
    combatgirls = sys.argv[sys.argv.index("--combatgirls") + 1] if "--combatgirls" in sys.argv else None
    work = tempfile.mkdtemp(prefix="soldierdata-")
    try:
        with zipfile.ZipFile(pack_zip) as z:
            wanted = [n for n in z.namelist() if n.endswith(".fbx") and (
                "/Female/Combat/" in n or n.endswith("HumanF@Idle01.fbx") or n.startswith("Models/Weapons/")
                or "/Masked Poses/HumanF@WeaponHold_" in n)]
            for n in wanted:
                target = os.path.join(work, os.path.basename(n))
                with z.open(n) as src, open(target, "wb") as dst:
                    shutil.copyfileobj(src, dst)
        fbx = lambda name: os.path.join(work, name + ".fbx")
        rig = Rig(convert(fbx2gltf, fbx("HumanF@Idle01"), work))
        times, skipped = reload_times(jar)
        empties, _ = reload_times(jar, "empty")
        result = {
            "licence": "Motion data keyed by the author in Blender with AI assistance and brought back into Unity "
                       "(made for the author's own game in development).",
            "fps": FPS, "arm": round(rig.arm, 5), "classes": {}}
        report = []
        for cls, (folder, weapon, prefab, guns) in CLASSES.items():
            model = convert(fbx2gltf, fbx("Human_" + weapon), work)
            gun_mesh = model.positions()
            gun_local = trs((-prefab[0], prefab[1], prefab[2]), PREFAB_ROTATION)
            grip = (np.linalg.inv(gun_local) @ np.r_[0, 0, 0, 1.0])[:3]
            names = SOURCE_CLIPS[cls]
            clips = {k: convert(fbx2gltf, fbx(f"HumanF@{folder}_{name}"), work)
                     for k, name in zip(("Aim01", "Aim01_Shoot01", "Reload01"), names)}
            # Anchor: on the gun's underside below the aiming left palm (rifle, rpg) or the right palm (pistol).
            tacz = [tacz_points(g, jar) for g in guns]
            if cls == "pistol":
                kind, anchor_ref, anchor = "grip", grip, [0.0, 0.0, 0.0]
            else:
                kind = "underside"
                _, frames = clips["Aim01"].frames()
                palms = []
                for local in frames:
                    w = clips["Aim01"].world(local)
                    g = w[clips["Aim01"].idx["B-handProp.R"]] @ gun_local
                    palms.append((np.linalg.inv(g) @ np.r_[w[clips["Aim01"].idx["B-handProp.L"]][:3, 3], 1])[:3])
                # The reference left palm while aiming is the spot on its gun; its offset from there carries the hand
                # along the TACZ gun during reloads.
                anchor_ref = np.mean(palms, axis=0)
                along = float(anchor_ref[2])
                share = (along - grip[2]) / (gun_mesh[:, 2].max() - grip[2])
                anchors = []
                for pts in tacz:
                    y = share * pts[:, :, 1].min()
                    anchors.append([0.0, y, underside(pts, y)])
                anchor = list(np.mean(anchors, axis=0))
            aim = clip_frames(rig, clips["Aim01"], weapon, prefab, anchor_ref, kind, gun_mesh)
            fire = clip_frames(rig, clips["Aim01_Shoot01"], weapon, prefab, anchor_ref, kind, gun_mesh)
            reload = clip_frames(rig, clips["Reload01"], weapon, prefab, anchor_ref, kind, gun_mesh)
            if cls in CARRY:
                pose = clip_frames(rig, convert(fbx2gltf, fbx(f"HumanF@WeaponHold_{CARRY[cls]}"), work), weapon,
                                   prefab, anchor_ref, kind, gun_mesh)[0]
                pose["lt"], pose["w"] = np.array([0, 0, PALM_DROP]), 1.0
                carried = carry(pose)
            feed, cooldown, overrides, far = times[cls]
            empty_feed, empty_cooldown, empty_overrides, _ = empties[cls]
            insert = insert_time(reload)
            entry = {
                "anchor": [round(float(v), 4) for v in anchor],
                "reload": {"insert": round(insert, 4), "feed": feed, "cooldown": cooldown,
                           "guns": {g: list(v) for g, v in sorted(overrides.items())},
                           "empty": {"feed": empty_feed, "cooldown": empty_cooldown,
                                     "guns": {g: list(v) for g, v in sorted(empty_overrides.items())}}},
                "clips": {
                    "aim": {"loop": True, "frames": pack(aim)},
                    "aim_fire": {"loop": False, "frames": pack(fire)},
                    "reload": {"loop": False, "frames": pack(reload)},
                    **({"carry": {"loop": False, "frames": pack([carried])}} if cls in CARRY else {}),
                }}
            if cls == "rifle" and combatgirls:
                # Every shot restarts the fire clip. The class's clip (automatic guns, and any gun not in the default
                # pack) is one shot of R_AutoShoot, back at the aim after 1/6 s; guns that only fire single shots get
                # R_Shoot's kick and recovery, steady in the world at SEMI_SHARE, as their own clips.
                auto, single = CgClip(combatgirls, "R_AutoShoot"), CgClip(combatgirls, "R_Shoot")
                entry["clips"]["aim_fire"] = cg_fire(auto, aim[0], rig, first_rest(auto))
                entry["clips"]["semi_fire"] = cg_fire(single, aim[0], rig, single.frames.shape[0] - 1, steady=True,
                                                      share=SEMI_SHARE)
                entry["semi"] = semi_guns(jar)
                # The reload too (standing; YSM has no crouched channel, so the crouched one stays unused).
                frames, insert = cg_reload(CgClip(combatgirls, "R_Reload"), aim[0], rig)
                entry["clips"]["reload"] = {"loop": False, "first_shoulders": True, "frames": pack(frames)}
                entry["reload"]["insert"] = round(insert, 4)
                report.append(f"rifle reload: R_Reload, magazine work ends {insert:.3f} s of "
                              f"{(len(frames) - 1) / FPS:.3f} s, left hand on the gun throughout")
            result["classes"][cls] = entry
            yaw = lambda m: math.degrees(math.atan2(-(m @ [0, 0, -1.0])[0], -(m @ [0, 0, -1.0])[2]))
            report.append(
                f"{cls}: aim {len(aim)} f, loop gap palm {np.linalg.norm(aim[0]['rpalm'] - aim[-1]['rpalm']):.4f} m, "
                f"fire f0 vs aim f0 palm {np.linalg.norm(fire[0]['rpalm'] - aim[0]['rpalm']):.4f} m, chest yaw "
                f"{yaw(aim[0]['chest']):.1f} deg, aim w min {min(r['w'] for r in aim):.2f}, reload {len(reload)} f, "
                f"insert {insert:.3f} s, w min {min(r['w'] for r in reload):.2f}; anchor {np.round(anchor, 2)}; "
                f"reload median feed {feed} cooldown {cooldown}; {len(overrides)} overrides; beyond warp "
                f"{[g for g, _, _ in far]}")
        with open(out_path, "w") as f:
            json.dump(result, f, separators=(",", ":"))
        print("\n".join(report))
        print("skipped (no or per-shell reload):", skipped)
        print("arm", round(rig.arm, 4), "m; wrote", out_path, os.path.getsize(out_path), "bytes")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
