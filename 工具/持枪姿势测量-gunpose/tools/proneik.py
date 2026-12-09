#!/usr/bin/env python3
"""GunPose prototype (private): the lying gun clips' left hand put on the gun by IK, offline, before the Java rule.

    python3 proneik.py <dump dir> <class> [out.json]

Reads <dump>/final.json (the set as imported) and <dump>/main.json (generated: the HumanMega prone aim whose left hand
the solver put on the TACZ anchor). For tac:climbing:<class> every key's two endpoints (relaxed V, aim A of the
"return (V)+((A)-(V))*v.ads_mix" keys) are posed (YSM FK, Molang at neutral); per endpoint:
- relaxed only: the right hand turns about the wrist so the gun's barrel takes the aim endpoint's direction lowered by
  LOWER degrees (about the chest's sideways axis);
- the left palm and hand go to where the generated clip holds them in the gun's (RightHandLocator) frame at the same
  phase: two-bone IK of LeftArm / LeftForeArm (elbow kept on its side), LeftHand turned to the grip.
Prints per endpoint the left palm's distance to that grip place and the muzzle direction before / after; writes the
clip set with the repaired clip when out.json is given.
"""
import copy
import json
import math
import os
import re
import sys

import numpy as np

sys.path.insert(0, os.path.expanduser("~/ysm/tools/v20fix"))
from molang import Ctx, compile_expr  # noqa: E402
from v20sim import rot_zyx  # noqa: E402

ADS = re.compile(r"return \(([-+.eE\d]+)\)\+\(\(([-+.eE\d]+)\)-\(([-+.eE\d]+)\)\)\*v\.ads_mix;$")
LOWER = float(os.environ.get("PIK_LOWER", "10"))
LEFT = ("LeftArm", "LeftForeArm", "LeftHand")


class Rig:
    def __init__(self, model_json):
        m = json.load(open(model_json))
        self.names = [b["name"] for b in m["bones"]]
        self.index = {n: i for i, n in enumerate(self.names)}
        self.parent = [self.index.get(b["parent"], -1) if b["parent"] else -1 for b in m["bones"]]
        self.pivot = np.array([b["pivot"] for b in m["bones"]], float)
        self.rest = np.array([b["rotate"] for b in m["bones"]], float)

    def chain(self, name):
        out, i = [], self.index[name]
        while i >= 0:
            out.append(i)
            i = self.parent[i]
        return out[::-1]


def component(value, endpoint, ctx):
    """One key component at an endpoint: (V, A) of an ADS-mix key, else the Molang value at neutral."""
    if isinstance(value, str):
        m = ADS.search(value)
        if m:
            return float(m.group(1)) if endpoint == "V" else float(m.group(2))
        return float(compile_expr(value)(ctx))
    return float(value)


def channel(ch, t, endpoint, ctx):
    """Linear key interpolation (the lying clips are keyed densely) of a channel at t, as three floats."""
    def vec(v):
        if isinstance(v, dict):
            v = v.get("post", v.get("pre", v.get("vector")))
        if not isinstance(v, list):
            v = [v] * 3
        return np.array([component(x, endpoint, ctx) for x in v])
    if not isinstance(ch, dict) or "post" in ch or "pre" in ch or "vector" in ch:
        return vec(ch)
    keys = sorted(ch, key=float)
    times = [float(k) for k in keys]
    if t <= times[0]:
        return vec(ch[keys[0]])
    if t >= times[-1]:
        return vec(ch[keys[-1]])
    i = max(j for j, x in enumerate(times) if x <= t)
    s = (t - times[i]) / (times[i + 1] - times[i])
    return vec(ch[keys[i]]) * (1 - s) + vec(ch[keys[i + 1]]) * s


def pose(rig, clip, t, endpoint, override=None):
    """Local rotation offsets (radians, YSM: x, y negated) and positions per bone index for the clip at t."""
    ctx = Ctx({}, {})
    rot, pos = {}, {}
    for bone, chans in clip.get("bones", {}).items():
        i = rig.index.get(bone)
        if i is None:
            continue
        if "rotation" in chans:
            k = channel(chans["rotation"], t, endpoint, ctx)
            rot[i] = np.radians([-k[0], -k[1], k[2]])
        if "position" in chans:
            pos[i] = channel(chans["position"], t, endpoint, ctx)
    for i, r in (override or {}).items():
        rot[i] = r
    return rot, pos


def world(rig, rot, pos, upto):
    """World 4x4 of the bones on the chains to the named bones (model pixels)."""
    out = {}
    for name in upto:
        for i in rig.chain(name):
            if i in out:
                continue
            r = rot_zyx(rig.rest[i] + rot.get(i, np.zeros(3)))
            p = rig.pivot[i]
            local = np.eye(4)
            local[:3, :3] = r
            local[:3, 3] = p + pos.get(i, np.zeros(3)) * np.array([-1.0, 1, 1]) - r @ p
            out[i] = local if rig.parent[i] < 0 else out[rig.parent[i]] @ local
    return out


def point(rig, w, name):
    i = rig.index[name]
    return w[i][:3, :3] @ rig.pivot[i] + w[i][:3, 3]


def local_euler(rig, i, world_rot, parent_rot):
    """The YSM rotation key (degrees) giving bone i the world rotation under its parent's world rotation."""
    r = parent_rot.T @ world_rot  # rot_zyx(rest + e)
    # rot_zyx = Rz Ry Rx: extract ZYX
    sy = -r[2, 0]
    y = math.asin(max(-1.0, min(1.0, sy)))
    x = math.atan2(r[2, 1], r[2, 2])
    z = math.atan2(r[1, 0], r[0, 0])
    e = np.array([x, y, z]) - rig.rest[i]
    e = (e + math.pi) % (2 * math.pi) - math.pi
    return np.degrees([-e[0], -e[1], e[2]])


def rodrigues(axis, angle):
    axis = axis / np.linalg.norm(axis)
    k = np.array([[0, -axis[2], axis[1]], [axis[2], 0, -axis[0]], [-axis[1], axis[0], 0]])
    return np.eye(3) + math.sin(angle) * k + (1 - math.cos(angle)) * k @ k


def between(a, b):
    a, b = a / np.linalg.norm(a), b / np.linalg.norm(b)
    c = np.cross(a, b)
    s, d = np.linalg.norm(c), float(np.dot(a, b))
    if s < 1e-9:
        return np.eye(3)
    return rodrigues(c, math.atan2(s, d))


def two_bone(shoulder, elbow, wrist, target):
    """Turns (world, about the shoulder and the elbow) bringing the wrist to target, the elbow kept in its plane side."""
    a = np.linalg.norm(elbow - shoulder)
    b = np.linalg.norm(wrist - elbow)
    d = np.linalg.norm(target - shoulder)
    d = min(max(d, abs(a - b) + 1e-4), a + b - 1e-4)
    # current bend plane normal (keeps the elbow's side)
    n = np.cross(elbow - shoulder, wrist - elbow)
    if np.linalg.norm(n) < 1e-6:
        n = np.cross(elbow - shoulder, np.array([0.0, 1, 0]))
    n /= np.linalg.norm(n)
    to = (target - shoulder) / np.linalg.norm(target - shoulder)
    cos_a = (a * a + d * d - b * b) / (2 * a * d)
    ang = math.acos(max(-1.0, min(1.0, cos_a)))
    # elbow direction: rotate 'to' about the bend normal (projected onto the plane containing 'to')
    n = n - to * np.dot(n, to)
    n /= np.linalg.norm(n)
    elbow_dir = rodrigues(n, ang) @ to
    new_elbow = shoulder + elbow_dir * a
    r_upper = between(elbow - shoulder, new_elbow - shoulder)
    wrist_after = new_elbow + r_upper @ (wrist - elbow)
    r_fore = between(wrist_after - new_elbow, target - new_elbow)
    return r_upper, r_fore


def muzzle_dir(w, rig):
    i = rig.index["RightHandLocator"]
    return w[i][:3, :3] @ np.array([0.0, -1.0, 0.0])


def repair(rig, clip, generated, cls_len_gen, report):
    """The lying clip with its left arm on the gun at both endpoints (and the relaxed gun lowered on the aim line)."""
    out = copy.deepcopy(clip)
    bones = out["bones"]
    length = float(clip.get("animation_length", 0) or 0)
    keyed = sorted({float(k) for b in LEFT + ("RightHand",) for k in bones[b]["rotation"]})
    ix = {n: rig.index[n] for n in LEFT + ("RightArm", "RightForeArm", "RightHand", "RightHandLocator",
                                            "LeftHandLocator")}
    new = {b: {} for b in LEFT + ("RightHand",)}
    for t in keyed:
        u = t / length if length else 0.0
        # grip place: the generated clip's left palm and hand in the locator's frame
        grot, gpos = pose(rig, generated, u * cls_len_gen, "V")
        gw = world(rig, grot, gpos, ["LeftHandLocator", "RightHandLocator"])
        L = gw[ix["RightHandLocator"]]
        Linv = np.linalg.inv(L)
        grip_palm = Linv[:3, :3] @ point(rig, gw, "LeftHandLocator") + Linv[:3, 3]
        grip_hand = L[:3, :3].T @ gw[ix["LeftHand"]][:3, :3]
        values = {}
        for endpoint in ("V", "A"):
            rot, pos = pose(rig, clip, t, endpoint)
            w = world(rig, rot, pos, ["LeftHandLocator", "RightHandLocator"])
            before = muzzle_dir(w, rig)
            if endpoint == "V":
                # the aim endpoint's barrel line, lowered
                arot, apos = pose(rig, clip, t, "A")
                aw = world(rig, arot, apos, ["RightHandLocator", "UpBody"])
                aim = muzzle_dir(aw, rig)
                side = np.cross(aim, np.array([0.0, 1, 0]))
                target = rodrigues(side, math.radians(-LOWER)) @ aim if np.linalg.norm(side) > 1e-6 else aim
                turn = between(before, target)
                hand = ix["RightHand"]
                hw = turn @ w[hand][:3, :3]
                rot[hand] = np.radians(np.array([-1, -1, 1]) * local_euler(rig, hand, hw, w[rig.parent[hand]][:3, :3]))
                w = world(rig, rot, pos, ["LeftHandLocator", "RightHandLocator"])
                values.setdefault("RightHand", {})[endpoint] = local_euler(rig, hand, w[hand][:3, :3],
                                                                          w[rig.parent[hand]][:3, :3])
            L = w[ix["RightHandLocator"]]
            palm_t = L[:3, :3] @ grip_palm + L[:3, 3]
            hand_t = L[:3, :3] @ grip_hand
            # wrist target: the palm's offset from the wrist kept in the hand frame
            hand_w = w[ix["LeftHand"]]
            palm_off = hand_w[:3, :3].T @ (point(rig, w, "LeftHandLocator") - point(rig, w, "LeftHand"))
            wrist_t = palm_t - hand_t @ palm_off
            s, e, wr = point(rig, w, "LeftArm"), point(rig, w, "LeftForeArm"), point(rig, w, "LeftHand")
            ru, rf = two_bone(s, e, wr, wrist_t)
            ua, fa, ha = ix["LeftArm"], ix["LeftForeArm"], ix["LeftHand"]
            upper_w = ru @ w[ua][:3, :3]
            fore_w = rf @ ru @ w[fa][:3, :3]
            par = w[rig.parent[ua]][:3, :3]
            eu = local_euler(rig, ua, upper_w, par)
            ef = local_euler(rig, fa, fore_w, upper_w)
            eh = local_euler(rig, ha, hand_t, fore_w)
            for b, e_ in (("LeftArm", eu), ("LeftForeArm", ef), ("LeftHand", eh)):
                values.setdefault(b, {})[endpoint] = e_
            # check
            rot2 = dict(rot)
            for b, e_ in (("LeftArm", eu), ("LeftForeArm", ef), ("LeftHand", eh)):
                rot2[ix[b]] = np.radians([-e_[0], -e_[1], e_[2]])
            w2 = world(rig, rot2, pos, ["LeftHandLocator", "RightHandLocator"])
            miss = np.linalg.norm(point(rig, w2, "LeftHandLocator") - palm_t)
            report.setdefault(endpoint, []).append((t, float(np.linalg.norm(point(rig, w, "LeftHandLocator") - palm_t)),
                                                    float(miss), before, muzzle_dir(w2, rig)))
        for b, ends in values.items():
            new[b][t] = ends
    for b, track in new.items():
        if not track:
            continue
        old = bones[b]["rotation"]
        for t, ends in track.items():
            key = min(old, key=lambda k: abs(float(k) - t))
            v, a = ends.get("V"), ends.get("A")
            comps = []
            for c in range(3):
                vv = round(float(v[c]), 4) if v is not None else None
                aa = round(float(a[c]), 4) if a is not None else None
                if vv is None:
                    comps.append(aa)
                elif aa is None:
                    comps.append(vv)
                else:
                    comps.append("t.ads = ctrl.tac_is_aim ? 1 : 0; t.now = query.life_time; t.dt = math.clamp("
                                 "t.now-v.ads_last,0,0.2); v.ads_mix = v.ads_mix + math.clamp(t.ads-v.ads_mix,"
                                 f"-t.dt*5,t.dt*5); v.ads_last=t.now; return ({vv})+(({aa})-({vv}))*v.ads_mix;")
            old[key] = comps
    return out


def main():
    dump, cls = sys.argv[1], sys.argv[2]
    rig = Rig(os.path.join(dump, "model.json"))
    final = json.load(open(os.path.join(dump, "final.json")))["animations"]
    gen = json.load(open(os.path.join(dump, "main.json")))["animations"]
    name = f"tac:climbing:{cls}"
    report = {}
    fixed = repair(rig, final[name], gen[name], float(gen[name].get("animation_length", 0) or 0), report)
    for endpoint, rows in report.items():
        before = [r[1] for r in rows]
        after = [r[2] for r in rows]
        bpp = json.load(open(os.path.join(dump, "model.json")))["blocks_per_pixel"]
        def yp(d):
            return (round(math.degrees(math.atan2(-d[0], -d[2])), 1), round(math.degrees(math.asin(d[1] / np.linalg.norm(d))), 1))
        print(f"{name} {endpoint}: left palm to grip place before max {max(before) * bpp * 100:.1f} cm, after max "
              f"{max(after) * bpp * 100:.2f} cm; muzzle first key {yp(rows[0][3])} -> {yp(rows[0][4])}")
    if len(sys.argv) > 3:
        final = dict(final)
        final[name] = fixed
        json.dump({"format_version": "1.8.0", "animations": final}, open(sys.argv[3], "w"), ensure_ascii=False)


if __name__ == "__main__":
    main()
