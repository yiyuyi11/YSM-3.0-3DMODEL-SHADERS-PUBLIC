#!/usr/bin/env python3
"""HumanMega female motion (the Female clips of the MC / TACZ selection) -> humanmega_female.json for HumanMegaArms.java.

The clips are motion data keyed by the author in Blender with AI assistance and brought back into Unity (made for the
author's own game in development). This script ships no animation data.

    python3 humanmegadata.py <HumanMega_MC_TACZ_FBX.zip> <FBX2glTF binary> <out.json> [<HumanSoldierAnimationsFREE zip>
        [<TACZ jar>]]

The rig is the B-* rig of the Human Soldier clips (motion/soldierdata.py): FBX2glTF (godotengine release, 30 fps bake)
reads it in meters, Y up, facing +Z, character right at -X; everything here is in YSM's model axes (facing -Z, right at
+X): (x, y, z) -> (-x, y, -z).

Per clip, frames at 30 fps (the first frame again at the end of a loop is dropped), each a row of quaternions (x, y, z,
w) named by "fields":
- chest, head: their turns from the reference pose in world axes (informative; the importer keeps the model's torso);
- rclav, rupper, rfore, rhand, lclav, lupper, lfore, lhand: the arms relative to the source's own chest, each bone's
  turn from the reference pose taken in the chest's frame, D^T W W0^T (W the bone's world rotation, W0 the reference's,
  D the chest's turn from the reference). The importer applies them under each clip's chest of the imported model.
The reference pose is the rig's bind pose (a T-pose) with each arm turned down at the shoulder joint until the upper
arm hangs REST_OUT degrees out from vertical, elbow straight, palm toward the thigh: the imported rest pose (HumanoidImport
lowers every model's arms that way), so a neutral arm here gives the model's rest arm. Clavicles, chest and head keep
the bind pose.
Loops also carry "strike": the phase (0..1) at which the left ankle is furthest ahead of the hips; the importer meets it
with the same moment of the model's own leg cycle and stretches the clip to that cycle.

With the Human Soldier FREE pack (its weapon models: the guns the pack's gun clips hold), "guns" holds the gun clips for
TacReference's HumanMega path, per class (rifle, pistol, rpg) and kind (GUN_CLIPS), as rows of soldierdata.py's frames
(see TacReference.Solver.pose: 0 chest, 4 head, 8 / 18 right / left palm, 11 / 21 elbow, 14 / 24 hand turn, 28 gun,
32 left palm from the anchor, 35 left hand on the gun) taken in the source's own chest frame like the arms above: palms
and elbows from the shoulder the chest carries (meters, the chest's axes), hand turns from the reference pose and the
RightHandLocator's rotation for the gun (weapon on B-handProp.R at the FREE pack's prefab offset) as D^T W W0^T and
D^T G; chest and head are the source's turns (informative, the importer keeps the model's torso). The left palm's place
on the gun is from the anchor (rifle, rpg: where the class's aim holds it, the palm PALM_DROP below; pistol: the grip),
in the locator's axes, and how much that hand is on the gun (0..1); 36 is the shoulders' height above the floor (mean of
the two shoulders the chest carries, meters). "arm" is the reference arm length (meters); reloads carry "insert"
(seconds, the magazine in: the left hand back on the gun after it was farthest off). Draws (TacReference.addDraw) carry
"grab" (seconds: the right hand closes on the weapon, slowest before "out"; the gun shows from then on) and "out"
(seconds: the right palm highest in the chest's frame, the weapon clear of its sheath or holster; the importer blends
into the hold from there). With the TACZ jar each class also gets "draw": TACZ's draw time (gun data draw_time, the
draw cooldown) as the class median over the default pack's guns, plus "guns": the guns more than soldierdata's
OVERRIDE_SHARE off it within its WARP_RANGE, at their own.

"legs" holds the crawls' pelvis and legs (LEG_CLIPS, HumanMegaArms.crawlLegs), per frame quaternions named by its
"fields": hips as the source's hips turn from the reference taken in the chest's frame (D^T H, like the arms), thighs,
shins, feet and toes as their turns from the reference taken in the hips' frame (H^T W W0^T); the reference is the bind
pose (legs straight down, as the imported rest). Loops without the closing frame, with the clips' "strike".
"""
import json
import math
import os
import shutil
import sys
import tempfile
import zipfile

import numpy as np

sys.path.insert(0, os.path.expanduser("~/ysm/pelica-fix/motion"))
from soldierdata import (CLASSES as SOLDIER, MESH_TO_LOCATOR, NATIVE, OVERRIDE_SHARE, PALM_DROP,  # noqa: E402
                         PREFAB_ROTATION, WARP_RANGE, convert, insert_time, mat_quat, smooth, trs)

FPS = 30
FEMALE = "Female/"
# Resource name -> (pack file, loop). Phase 1 (arms on today's clips): idle, the gaits, crouching; the strikes and
# mining strokes for the tool swings.
CLIPS = {
    "Idle01": ("01_MC/Idles/HumanF@Idle01.fbx", True),
    "Walk01_Forward": ("01_MC/Movement/Walk/HumanF@Walk01_Forward.fbx", True),
    "Run01_Forward": ("01_MC/Movement/Run/HumanF@Run01_Forward.fbx", True),
    "Run01_Backward": ("01_MC/Movement/Run/HumanF@Run01_Backward.fbx", True),
    "Sprint01_Forward": ("01_MC/Movement/Sprint/HumanF@Sprint01_Forward.fbx", True),
    "Crouch01_Idle": ("02_TACZ/Crouch_Base/Idle/HumanF@Crouch01_Idle.fbx", True),
    "Crouch01_Walk_Forward": ("02_TACZ/Crouch_Base/CrouchWalk/HumanF@Crouch01_Walk_Forward.fbx", True),
    "Crouch01_Walk_Backward": ("02_TACZ/Crouch_Base/CrouchWalk/HumanF@Crouch01_Walk_Backward.fbx", True),
    "Prone01_Idle01": ("01_MC/Movement/Prone/HumanF@Prone01_Idle01.fbx", True),
    "Prone01_Crawling01_Forward": ("01_MC/Movement/Prone/Crawling/HumanF@Prone01_Crawling01_Forward01.fbx", True),
    "Swim01_Forward": ("01_MC/Movement/Swim/SwimMovement/HumanF@Swim01_Forward.fbx", True),
    "SwimIdle01": ("01_MC/Movement/Swim/HumanF@SwimIdle01.fbx", True),
    # Tool swings (HumanMegaArms.swingArms): the sword's forehand and backhand strikes, the one-handed mining strokes at a
    # wall (pickaxe) and the ground (shovel), the axe's chop (both hands on the handle).
    "Attack1H01_R": ("01_MC/Combat/1H/HumanF@Attack1H01_R.fbx", False),
    "Attack1H02_R": ("01_MC/Combat/1H/HumanF@Attack1H02_R.fbx", False),
    "MiningOneHand01_R_Wall": ("01_MC/Interactions/Mining/HumanF@MiningOneHand01_R - Wall.fbx", True),
    "MiningOneHand01_R_Ground": ("01_MC/Interactions/Mining/HumanF@MiningOneHand01_R - Ground.fbx", True),
    "TreeChopping01_Loop": ("01_MC/Interactions/Chopping/HumanF@TreeChopping01 - Loop.fbx", True),
}
# The imported rest pose's upper arms hang this many degrees out from vertical (HumanoidImport: LeftArm / RightArm rest).
REST_OUT = 15.0
FIELDS = ["chest", "head", "rclav", "rupper", "rfore", "rhand", "lclav", "lupper", "lfore", "lhand"]
BONES = {"chest": "B-chest", "head": "B-head", "clav": "B-shoulder", "upper": "B-upperArm", "fore": "B-forearm",
         "hand": "B-hand"}
GAIT = ("B-hips", "B-foot.L")
# Crawl legs (HumanMegaArms.crawlLegs): the crawls whose pelvis and legs replace the crawl clips' (climb and the pistol
# crawl take the plain crawl, tac:climb:rifle / rpg the rifle / bazooka crawl their arms come from).
LEG_CLIPS = {
    "Prone01_Crawling01_Forward": "01_MC/Movement/Prone/Crawling/HumanF@Prone01_Crawling01_Forward01.fbx",
    "Prone01_Rifle_Crawling01_Forward": "02_TACZ/Prone/Rifle/HumanF@Prone01_Rifle_Crawling01_Forward01.fbx",
    "Prone01_Bazooka_Crawling01_Forward": "02_TACZ/Prone/Launcher/HumanF@Prone01_Bazooka_Crawling01_Forward01.fbx",
}
LEG_FIELDS = ["hips", "lthigh", "lshin", "lfoot", "ltoe", "rthigh", "rshin", "rfoot", "rtoe"]
LEG_BONES = {"hips": "B-hips", "thigh": "B-thigh", "shin": "B-shin", "foot": "B-foot", "toe": "B-toe"}
# Gun clips for TacReference's HumanMega path, per class: (FREE pack weapon held, {kind: (pack file, loop)}). Pistols
# take Aim02 / AimPrecise02 and Reload02, both hands on the gun as TACZ holds pistols (the 01 ones are one-handed).
# Crawls carry the gun in the right hand; the rifle crawl's gun is the FREE pack's Rifle (placed with the
# AssaultRifle's prefab offset). Standing: aim = AimPrecise (TACZ's aim is down the sights), hold = Aim (raised),
# semi = the single-shot guns' own shot, carry = the sprint's WeaponHold pose (no pistol one in the pack). Draws:
# rifles and rpgs from the back over the right shoulder (UnsheatheBack01_R: the _Both variant's left hand leaves the
# weapon again at the end), pistols from the hip (UnsheatheHips01_R), lying prone from the side (UnsheatheGeneral01_R).
PRONE = "02_TACZ/Prone/"
STAND = "02_TACZ/Stand/"
DRAW = "02_TACZ/Draw_Holster/HumanF@"
GUN_CLIPS = {
    "rifle": ("AssaultRifle", {
        "prone_aim": (PRONE + "Assault_Rifle/HumanF@Prone01_AssaultRifle_Aim01.fbx", True),
        "prone_fire": (PRONE + "Assault_Rifle/HumanF@Prone01_AssaultRifle_Aim01_Shoot01.fbx", False),
        "prone_reload": (PRONE + "Assault_Rifle/HumanF@Prone01_AssaultRifle_Reload01.fbx", False),
        "prone_crawl": (PRONE + "Rifle/HumanF@Prone01_Rifle_Crawling01_Forward01.fbx", True, "Rifle"),
        "stand_aim": (STAND + "Assault_Rifle/HumanF@AssaultRifle_AimPrecise01.fbx", True),
        "stand_hold": (STAND + "Assault_Rifle/HumanF@AssaultRifle_Aim01.fbx", True),
        "stand_aim_fire": (STAND + "Assault_Rifle/HumanF@AssaultRifle_AimPrecise01_Shoot01.fbx", False),
        "stand_hold_fire": (STAND + "Assault_Rifle/HumanF@AssaultRifle_Aim01_Shoot01.fbx", False),
        "stand_semi_fire": (STAND + "Assault_Rifle/HumanF@AssaultRifle_Aim01_Shoot03.fbx", False),
        "stand_reload": (STAND + "Assault_Rifle/HumanF@AssaultRifle_Reload01.fbx", False),
        "stand_carry": (STAND + "Assault_Rifle/HumanF@WeaponHold_AssaultRifle01.fbx", False),
        "stand_draw": (DRAW + "UnsheatheBack01_R.fbx", False),
        "prone_draw": (DRAW + "Prone01_UnsheatheGeneral01_R.fbx", False),
    }),
    "pistol": ("Gun", {
        "prone_aim": (PRONE + "Handgun/HumanF@Prone01_Gun_Aim02.fbx", True),
        "prone_fire": (PRONE + "Handgun/HumanF@Prone01_Gun_Aim02_Shoot01.fbx", False),
        "prone_reload": (PRONE + "Handgun/HumanF@Prone01_Gun_Reload02.fbx", False),
        "stand_aim": (STAND + "Handgun/HumanF@Gun_AimPrecise02.fbx", True),
        "stand_hold": (STAND + "Handgun/HumanF@Gun_Aim02.fbx", True),
        "stand_aim_fire": (STAND + "Handgun/HumanF@Gun_AimPrecise02_Shoot01.fbx", False),
        "stand_hold_fire": (STAND + "Handgun/HumanF@Gun_Aim02_Shoot01.fbx", False),
        "stand_reload": (STAND + "Handgun/HumanF@Gun_Reload02.fbx", False),
        "stand_draw": (DRAW + "UnsheatheHips01_R.fbx", False),
        "prone_draw": (DRAW + "Prone01_UnsheatheGeneral01_R.fbx", False),
    }),
    "rpg": ("Bazooka", {
        "prone_aim": (PRONE + "Launcher/HumanF@Prone01_Bazooka_Aim01.fbx", True),
        "prone_fire": (PRONE + "Launcher/HumanF@Prone01_Bazooka_Aim01_Shoot01.fbx", False),
        "prone_reload": (PRONE + "Launcher/HumanF@Prone01_Bazooka_Reload01.fbx", False),
        "prone_crawl": (PRONE + "Launcher/HumanF@Prone01_Bazooka_Crawling01_Forward01.fbx", True),
        "stand_aim": (STAND + "Launcher/HumanF@Bazooka_AimPrecise01.fbx", True),
        "stand_hold": (STAND + "Launcher/HumanF@Bazooka_Aim01.fbx", True),
        "stand_aim_fire": (STAND + "Launcher/HumanF@Bazooka_AimPrecise01_Shoot01.fbx", False),
        "stand_hold_fire": (STAND + "Launcher/HumanF@Bazooka_Aim01_Shoot01.fbx", False),
        "stand_reload": (STAND + "Launcher/HumanF@Bazooka_Reload01.fbx", False),
        "stand_carry": (STAND + "Launcher/HumanF@WeaponHold_Bazooka01.fbx", False),
        "stand_draw": (DRAW + "UnsheatheBack01_R.fbx", False),
        "prone_draw": (DRAW + "Prone01_UnsheatheGeneral01_R.fbx", False),
    }),
}
GUN_BONES = ("B-chest", "B-head", "B-upperArm.L", "B-upperArm.R", "B-forearm.L", "B-forearm.R", "B-hand.L", "B-hand.R",
             "B-handProp.L", "B-handProp.R", "B-hips", "B-foot.L")


def bone(field):
    if field in ("chest", "head"):
        return BONES[field]
    return f"{BONES[field[1:]]}.{field[0].upper()}"


def worlds(gl, local):
    """World rotations (YSM axes) and positions of the named bones for one frame of local matrices."""
    w = gl.world(local)
    names = {bone(f) for f in FIELDS} | set(GAIT)
    return {n: (NATIVE @ w[gl.idx[n]][:3, :3] @ NATIVE, NATIVE @ w[gl.idx[n]][:3, 3]) for n in names}


def turn(a, b):
    """The shortest rotation taking direction a onto direction b."""
    a, b = a / np.linalg.norm(a), b / np.linalg.norm(b)
    axis, c = np.cross(a, b), float(np.dot(a, b))
    s = np.linalg.norm(axis)
    if s < 1e-9:
        return np.eye(3)
    k = np.array([[0, -axis[2], axis[1]], [axis[2], 0, -axis[0]], [-axis[1], axis[0], 0]]) / s
    angle = math.atan2(s, c)
    return np.eye(3) + math.sin(angle) * k + (1 - math.cos(angle)) * (k @ k)


def reference(gl, idle):
    """The bind pose with both arms lowered at the shoulder joint to the imported rest (REST_OUT out, palms in), and
    the clavicles as idle (Idle01's first frame) carries them on its chest: the bind pose raises them some 20 degrees,
    and the model's own rest clavicle is a relaxed one."""
    ref = worlds(gl, [trs(*r) for r in gl.rest])
    chest = ref[BONES["chest"]][0] @ idle[BONES["chest"]][0].T
    for side, out in (("L", -1.0), ("R", 1.0)):
        shoulder, elbow = ref[f"B-upperArm.{side}"][1], ref[f"B-forearm.{side}"][1]
        down = np.array([out * math.sin(math.radians(REST_OUT)), -math.cos(math.radians(REST_OUT)), 0.0])
        lower = turn(elbow - shoulder, down)
        for part in ("upper", "fore", "hand"):
            name = f"{BONES[part]}.{side}"
            ref[name] = (lower @ ref[name][0], shoulder + lower @ (ref[name][1] - shoulder))
        name = f"{BONES['clav']}.{side}"
        ref[name] = (chest @ idle[name][0], ref[name][1])
    return ref


def strike(frames):
    """Phase at which the left ankle is furthest ahead (-z) of the hips, refined between frames; and the gait cycles
    in the clip (how often the ankle passes the hips going forward)."""
    z = np.array([f[GAIT[1]][1][2] - f[GAIT[0]][1][2] for f in frames])
    n = len(z)
    k = int(np.argmin(z))
    a, b, c = z[(k - 1) % n], z[k], z[(k + 1) % n]
    d = a - 2 * b + c
    shift = 0.5 * (a - c) / d if d > 1e-12 else 0.0
    mean = float(z.mean())
    cycles = sum(1 for i in range(n) if z[i - 1] >= mean > z[i])
    return ((k + shift) / n) % 1.0, cycles, float(z.max() - z.min())


def clip_rows(frames, ref):
    rows = []
    for f in frames:
        d = f[BONES["chest"]][0] @ ref[BONES["chest"]][0].T
        row = []
        for field in FIELDS:
            name = bone(field)
            turn = f[name][0] @ ref[name][0].T
            q = mat_quat(turn if field in ("chest", "head") else d.T @ turn)
            row.append(q)
        rows.append(row)
    # One hemisphere per channel, frame to frame (keys are interpolated, never across a sign flip).
    for c in range(len(FIELDS)):
        for i in range(1, len(rows)):
            if np.dot(rows[i][c], rows[i - 1][c]) < 0:
                rows[i][c] = -rows[i][c]
    return [[round(float(v), 5) for q in row for v in q] for row in rows]


def turn_deg(a, b):
    return math.degrees(math.acos(min(1.0, max(-1.0, (np.trace(a @ b.T) - 1) / 2))))


def gun_worlds(gl, local):
    """One frame of a gun clip: native world rotations and positions of GUN_BONES, and the raw (glTF) world matrices of
    the right and left hand props."""
    w = gl.world(local)
    nat = {n: (NATIVE @ w[gl.idx[n]][:3, :3] @ NATIVE, NATIVE @ w[gl.idx[n]][:3, 3]) for n in GUN_BONES}
    return nat, w[gl.idx["B-handProp.R"]], w[gl.idx["B-handProp.L"]]


def gun_records(frames, ref, gun_local, kind, gun_points):
    """soldierdata's per-frame quantities in the source chest's frame (module docstring); the left palm on the gun in
    the gun mesh's axes (meters), its offset from the anchor follows once the anchor is known."""
    out = []
    for nat, prop_r, prop_l in frames:
        d = nat["B-chest"][0] @ ref["B-chest"][0].T
        rec = {"chest": d, "head": nat["B-head"][0] @ ref["B-head"][0].T, "height": 0.0}
        for side, key in (("R", "r"), ("L", "l")):
            origin = nat["B-chest"][1] + d @ (ref[f"B-upperArm.{side}"][1] - ref["B-chest"][1])
            rec[key + "palm"] = d.T @ (nat[f"B-handProp.{side}"][1] - origin)
            rec[key + "elbow"] = d.T @ (nat[f"B-forearm.{side}"][1] - origin)
            rec[key + "hand"] = d.T @ nat[f"B-hand.{side}"][0] @ ref[f"B-hand.{side}"][0].T
            rec["height"] += float(origin[1]) / 2
        gun = prop_r @ gun_local
        rec["world_gun"] = NATIVE @ gun[:3, :3] @ MESH_TO_LOCATOR.T
        rec["gun"] = d.T @ rec["world_gun"]
        rec["on_gun"] = (np.linalg.inv(gun) @ np.r_[prop_l[:3, 3], 1])[:3]
        if kind == "grip":
            rec["w"] = smooth(float(np.linalg.norm(prop_l[:3, 3] - prop_r[:3, 3])), 0.08, 0.16)
        else:
            rec["w"] = smooth(float(np.min(np.linalg.norm(gun_points - rec["on_gun"], axis=1))), 0.08, 0.16)
        out.append(rec)
    return out


def gun_rows(records, anchor_ref, kind):
    drop = np.zeros(3) if kind == "grip" else np.array([0, 0, PALM_DROP])
    rows = []
    for r in records:
        lt = MESH_TO_LOCATOR @ (r["on_gun"] - anchor_ref) + drop
        rows.append([mat_quat(r["chest"]), mat_quat(r["head"]), r["rpalm"], r["relbow"], mat_quat(r["rhand"]),
                     r["lpalm"], r["lelbow"], mat_quat(r["lhand"]), mat_quat(r["gun"]), lt, np.array([r["w"]]),
                     np.array([r["height"]])])
    # One hemisphere per quaternion, frame to frame (TacReference blends the components between frames).
    for c in (0, 1, 4, 7, 8):
        for i in range(1, len(rows)):
            if np.dot(rows[i][c], rows[i - 1][c]) < 0:
                rows[i][c] = -rows[i][c]
    return [[round(float(v), 5) for part in row for v in part] for row in rows]


def pitch(v):
    return math.degrees(math.atan2(v[1], math.hypot(v[0], v[2])))


def draw_moments(palms):
    """A draw's (grab, out) frames: out where the right palm is highest in the chest's frame (the weapon clear), grab
    where the palm moves slowest before that from the fourth frame on (the hand closing on the weapon)."""
    palms = np.array(palms)
    out = int(np.argmax(palms[:, 1]))
    speed = np.r_[0.0, np.linalg.norm(np.diff(palms, axis=0), axis=1)]
    grab = 3 + int(np.argmin(speed[3:out])) if out > 4 else 0
    return grab, out


def draw_times(jar):
    """The default pack's draw times (gun data draw_time: TACZ's draw cooldown, seconds): {class: (median, {gun:
    seconds})}, a gun listed when more than OVERRIDE_SHARE off its class median within WARP_RANGE of it."""
    import statistics
    from fpb import tacz_gun as T
    src = T.Source(jar)
    per = {"rifle": [], "pistol": [], "rpg": []}
    for gun_id, root in sorted(src.guns.items()):
        ns, path = gun_id.split(":")
        index = src.json(f"{root}data/{ns}/index/guns/{path}.json")
        dns, dpath = index["data"].split(":")
        exact = f"{root}data/{dns}/data/guns/{dpath}.json"
        candidates = [exact] if src.has(exact) else [f for f in src.files if f.endswith(f"/{dpath}.json")]
        seconds = (src.json(candidates[0]) if candidates else {}).get("draw_time")
        if isinstance(seconds, (int, float)) and seconds > 0:
            per[index["type"] if index["type"] in ("pistol", "rpg") else "rifle"].append((gun_id, float(seconds)))
    out = {}
    for cls, guns in per.items():
        median = statistics.median(s for _, s in guns)
        out[cls] = (median, {g: s for g, s in guns if abs(s - median) > OVERRIDE_SHARE * median
                             and WARP_RANGE[0] <= s / median <= WARP_RANGE[1]})
    return out


def guns(pack_zip, soldier_zip, fbx2gltf, work, ref, jar=None):
    """The "guns" section (module docstring) and one report line per clip."""
    with zipfile.ZipFile(soldier_zip) as z:
        weapons = {}
        for weapon in {"Rifle"} | {w for w, _ in GUN_CLIPS.values()}:
            fbx = os.path.join(work, f"Human_{weapon}.fbx")
            with open(fbx, "wb") as f:
                f.write(z.read(f"Models/Weapons/Human_{weapon}.fbx"))
            weapons[weapon] = convert(fbx2gltf, fbx, work).positions()
    arm = float(np.mean([np.linalg.norm(ref[f"B-forearm.{s}"][1] - ref[f"B-upperArm.{s}"][1])
                         + np.linalg.norm(ref[f"B-hand.{s}"][1] - ref[f"B-forearm.{s}"][1]) for s in ("L", "R")]))
    section = {"arm": round(arm, 5), "classes": {}}
    report = []
    draws = draw_times(jar) if jar else {}
    with zipfile.ZipFile(pack_zip) as z:
        for cls, (weapon, kinds) in GUN_CLIPS.items():
            prefab = SOLDIER[cls][2]
            gun_local = trs((-prefab[0], prefab[1], prefab[2]), PREFAB_ROTATION)
            kind = "grip" if cls == "pistol" else "underside"
            records = {}
            for name, (path, loop, *held) in kinds.items():
                fbx = os.path.join(work, os.path.basename(path))
                with open(fbx, "wb") as f:
                    f.write(z.read(FEMALE + path))
                gl = convert(fbx2gltf, fbx, work)
                times, frames = gl.frames()
                frames = [gun_worlds(gl, local) for local in frames]
                body = frames[:-1] if loop else frames
                records[name] = (float(times[-1]), loop, body,
                                 gun_records(body, ref, gun_local, kind, weapons[held[0] if held else weapon]))
            # The anchor: the grip, or where the class's aim holds the gun with the left palm (its offset from there
            # carries the hand along the TACZ gun): prone clips from the prone aim, standing ones from the hold.
            grip = (np.linalg.inv(gun_local) @ np.r_[0, 0, 0, 1.0])[:3]
            spot = {family: grip if kind == "grip" else np.mean([r["on_gun"] for r in records[aim][3]], axis=0)
                    for family, aim in (("prone", "prone_aim"), ("stand", "stand_hold"))}
            clips = {}
            for name, (seconds, loop, body, recs) in records.items():
                clip = {"loop": loop, "seconds": round(seconds, 4),
                        "frames": gun_rows(recs, spot[name.split("_")[0]], kind)}
                note = ""
                if loop and name.endswith("crawl"):
                    phase, cycles, swing = strike([nat for nat, _, _ in body])
                    clip["strike"] = round(phase, 4)
                    clip["cycles"] = cycles
                    note = f", strike {phase:.3f}, {cycles} cycle(s)"
                if name.endswith("reload"):
                    clip["insert"] = round(insert_time(recs), 4)
                    note = f", insert {clip['insert']:.3f} s"
                if name.endswith("draw"):
                    grab, out = draw_moments([r["rpalm"] for r in recs])
                    clip["grab"], clip["out"] = round(grab / FPS, 4), round(out / FPS, 4)
                    note = f", gun in hand at {clip['grab']:.3f} s, clear at {clip['out']:.3f} s"
                clips[name] = clip
                spine = [pitch(r["chest"] @ [0, 1.0, 0]) for r in recs]
                muzzle = [pitch(r["world_gun"] @ [0, -1.0, 0]) for r in recs]
                palms = [float(np.linalg.norm(nat["B-handProp.L"][1] - nat["B-handProp.R"][1])) for nat, _, _ in body]
                low = min(min(nat[b][1][1] for b in ("B-hips", "B-chest", "B-foot.L")) for nat, _, _ in body)
                report.append(f"{cls} {name}: {seconds:.3f} s, {len(recs)} frames{note}; left hand on gun "
                              f"{min(r['w'] for r in recs):.2f}..{max(r['w'] for r in recs):.2f}; source spine pitch "
                              f"{min(spine):.1f}..{max(spine):.1f}, muzzle pitch {min(muzzle):.1f}..{max(muzzle):.1f} "
                              f"deg; palms apart {min(palms) * 100:.1f}..{max(palms) * 100:.1f} cm; shoulders "
                              f"{min(r['height'] for r in recs) * 100:.1f}..{max(r['height'] for r in recs) * 100:.1f}"
                              f" cm above the floor (hips, chest, foot lowest {low * 100:.1f} cm)")
            section["classes"][cls] = {"clips": clips}
            if cls in draws:
                median, per_gun = draws[cls]
                section["classes"][cls]["draw"] = {"seconds": round(median, 4),
                                                   "guns": {g: round(s, 4) for g, s in sorted(per_gun.items())}}
                report.append(f"{cls} draw: median {median:.3f} s, {len(per_gun)} guns at their own "
                              + " ".join(f"{g.split(':')[-1]} {s:g}" for g, s in sorted(per_gun.items())))
    return section, report


def leg_bone(field):
    return LEG_BONES[field] if field == "hips" else f"{LEG_BONES[field[1:]]}.{field[0].upper()}"


def legs(pack_zip, fbx2gltf, work):
    """The "legs" section (module docstring) and one report line per clip."""
    names = {leg_bone(f) for f in LEG_FIELDS} | {"B-chest"}
    section = {"fields": LEG_FIELDS, "clips": {}}
    report = []
    with zipfile.ZipFile(pack_zip) as z:
        for name, path in LEG_CLIPS.items():
            fbx = os.path.join(work, os.path.basename(path))
            with open(fbx, "wb") as f:
                f.write(z.read(FEMALE + path))
            gl = convert(fbx2gltf, fbx, work)
            native = lambda w: {n: (NATIVE @ w[gl.idx[n]][:3, :3] @ NATIVE, NATIVE @ w[gl.idx[n]][:3, 3]) for n in names}
            ref = native(gl.world([trs(*r) for r in gl.rest]))
            section["leg"] = round(float(np.mean([np.linalg.norm(ref[f"B-shin.{s}"][1] - ref[f"B-thigh.{s}"][1])
                                                  + np.linalg.norm(ref[f"B-foot.{s}"][1] - ref[f"B-shin.{s}"][1])
                                                  for s in ("L", "R")])), 5)
            times, frames = gl.frames()
            rows, gait, knee, heights = [], [], [], []
            for local in frames[:-1]:
                f = native(gl.world(local))
                d = f["B-chest"][0] @ ref["B-chest"][0].T
                h = f["B-hips"][0] @ ref["B-hips"][0].T
                rows.append([mat_quat(d.T @ h)] + [mat_quat(h.T @ f[leg_bone(field)][0] @ ref[leg_bone(field)][0].T)
                                                   for field in LEG_FIELDS[1:]])
                gait.append({GAIT[0]: f["B-hips"], GAIT[1]: f["B-foot.L"]})
                knee.append(turn_deg(f["B-shin.L"][0] @ ref["B-shin.L"][0].T, f["B-thigh.L"][0] @ ref["B-thigh.L"][0].T))
                heights.append([round(float(f[f"B-shin.{s}"][1][1]), 4) for s in ("L", "R")])
            for c in range(len(LEG_FIELDS)):
                for i in range(1, len(rows)):
                    if np.dot(rows[i][c], rows[i - 1][c]) < 0:
                        rows[i][c] = -rows[i][c]
            phase, cycles, swing = strike(gait)
            section["clips"][name] = {"loop": True, "seconds": round(float(times[-1]), 4), "strike": round(phase, 4),
                                      "frames": [[round(float(v), 5) for q in row for v in q] for row in rows],
                                      "knees": heights}
            report.append(f"legs {name}: {times[-1]:.3f} s, {len(rows)} frames, strike {phase:.3f}, ankle sweep "
                          f"{swing * 100:.1f} cm, left knee {min(knee):.0f}..{max(knee):.0f} deg, knees "
                          f"{min(min(k) for k in heights) * 100:.1f}..{max(max(k) for k in heights) * 100:.1f} cm up")
    return section, report


def main():
    pack_zip, fbx2gltf, out_path = sys.argv[1:4]
    soldier_zip = sys.argv[4] if len(sys.argv) > 4 else None
    jar = sys.argv[5] if len(sys.argv) > 5 else None
    work = tempfile.mkdtemp(prefix="humanmega-")
    try:
        sampled = {}
        with zipfile.ZipFile(pack_zip) as z:
            for name, (path, loop) in CLIPS.items():
                fbx = os.path.join(work, os.path.basename(path))
                with open(fbx, "wb") as f:
                    f.write(z.read(FEMALE + path))
                gl = convert(fbx2gltf, fbx, work)
                times, frames = gl.frames()
                sampled[name] = (float(times[-1]), loop, [worlds(gl, local) for local in frames])
        ref = reference(gl, sampled["Idle01"][2][0])
        out = {"fields": FIELDS, "fps": FPS, "rest_out": REST_OUT, "clips": {}}
        for name, (seconds, loop, frames) in sampled.items():
            # A loop's last frame repeats its first: the cycle is the frames before it, lasting the clip's seconds.
            closure = max(turn_deg(frames[-1][bone(f)][0], frames[0][bone(f)][0]) for f in FIELDS[2:])
            body = frames[:-1] if loop else frames
            clip = {"loop": loop, "seconds": round(seconds, 4), "frames": clip_rows(body, ref)}
            note = ""
            if loop:
                phase, cycles, swing = strike(body)
                clip["strike"] = round(phase, 4)
                clip["cycles"] = cycles
                note = f"strike {phase:.3f}, {cycles} cycle(s), ankle sweep {swing * 100:.1f} cm, closure {closure:.2f} deg"
            out["clips"][name] = clip
            print(f"{name}: {seconds:.3f} s, {len(body)} frames {note}")
        out["legs"], report = legs(pack_zip, fbx2gltf, work)
        print("\n".join(report))
        if soldier_zip:
            out["guns"], report = guns(pack_zip, soldier_zip, fbx2gltf, work, ref, jar)
            print("\n".join(report))
        with open(out_path, "w") as f:
            json.dump(out, f, separators=(",", ":"))
        print(f"wrote {out_path} ({os.path.getsize(out_path) / 1024:.0f} KB)")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
