#!/usr/bin/env python3
"""tools/loco metrics: forward kinematics of LocoSim's frame dumps on the imported skeleton, then

- pose equality: rev28 vs loco on the eq_* scenarios (non-loco states, the model's loco clips present), and rev28 vs
  loco with the loco clips removed (loco_transitions=false) on every scenario; bit-exact over every animated bone;
- planted-foot world slide (cm): ankle (foot bone pivot) movement over the ground while the ankle is within 2.5 cm of its
  idle height, in the start window (1.2 s from the first moving tick) and the stop window (1.5 s from release);
- joint jumps: the largest per-frame (60 FPS) rotation change of any animated bone (degrees), in those windows, next to
  the steady loop's own largest (so a pop shows as a window maximum well above the loop's);
- contact sheets (side + front, REV 28 above loco) of the stops and the start of rest_walk_stop / rest_run_stop.

FK follows YSM's native bone transform (as tools/fpbench/fpb/ysm_arm.py): local = T(pivot + (-px, py, pz)) R S T(-pivot)
with R = Rz Ry Rx of the bone's rotation (rest included), pixels times the model's blocks per pixel; the model faces -Z.

Usage: metrics.py <work dir (models/, runs/)> <shots dir> <model>...
"""
import json
import math
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "fpbench"))
from fpb import raster  # noqa: E402

FPS = 60
PLANTED = 0.025  # blocks above the idle ankle height
SEGMENT_SCENARIOS = ["rest_walk_stop", "rest_run_stop", "run_walk_stop", "remote_walk", "remote_run"]
LOCO_SCENARIOS = ["rest_walk_stop", "rest_run_stop", "run_walk_stop", "sprint_stop", "stop_restart", "tap", "wall",
                  "remote_walk", "remote_run", "remote_restart", "step_down", "knockback", "teleport"]
EQ_SCENARIOS = ["eq_jump", "eq_sneak", "eq_swim", "eq_bfm", "eq_walk_back"]
GUN_CLASSES = {"rifle": "tacz:m4a1", "pistol": "tacz:glock_17"}
GUN_SCENARIOS = [f"gun_{kind}_{cls}" for cls in GUN_CLASSES for kind in ("walk_stop", "run_stop", "restart",
                                                                          "run_restart", "tap")]
GUN_SEGMENTS = ["gun_walk_stop_rifle", "gun_run_stop_rifle", "gun_restart_rifle", "gun_run_restart_rifle",
                "gun_walk_stop_pistol", "gun_run_stop_pistol"]
GUN_RUNS = [f"gun_{kind}_{cls}" for cls in GUN_CLASSES for kind in ("run_stop", "run_restart")]
# The runtime before the gun set (LocoSim mode tacpass: TACZ's main channel passed through, REVISION 29 to 33).
GUN_BEFORE = "REV 33"


class Model:
    def __init__(self, d):
        m = json.load(open(os.path.join(d, "model.json")))
        self.names = [b["name"] for b in m["bones"]]
        self.index = {n: i for i, n in enumerate(self.names)}
        self.parent = [self.index.get(b["parent"], -1) if b["parent"] else -1 for b in m["bones"]]
        self.pivot = np.array([b["pivot"] for b in m["bones"]], float)
        self.rest = np.array([b["rotate"] for b in m["bones"]], float)
        self.bpp = m["blocks_per_pixel"]
        clips = json.load(open(os.path.join(d, "main.json")))["animations"]
        self.loop_seconds = {g: clips[g]["animation_length"] for g in ("walk", "run", "tac:walk", "tac:run") if g in clips}
        c = m["counts"]
        nf = c["positions"] + c["normals"] + c["weights"]
        raw = np.fromfile(os.path.join(d, "mesh.bin"), "<f4", count=nf)
        # Mesh positions are blocks at 16 pixels per block (HumanoidImport); the skeleton is in pixels.
        self.positions = raw[:c["positions"]].reshape(-1, 3) * 16
        self.normals = raw[c["positions"]:c["positions"] + c["normals"]].reshape(-1, 3)
        self.weights = raw[c["positions"] + c["normals"]:].reshape(-1, 4)
        ints = np.fromfile(os.path.join(d, "mesh.bin"), "<i4", offset=4 * nf)
        self.joints = ints[:c["joints"]].reshape(-1, 4)
        self.triangles = ints[c["joints"]:c["joints"] + c["triangles"]].reshape(-1, 3)
        order, seen = [], set()

        def visit(i):
            if i in seen:
                return
            if self.parent[i] >= 0:
                visit(self.parent[i])
            seen.add(i)
            order.append(i)
        for i in range(len(self.names)):
            visit(i)
        self.order = order


class Run:
    def __init__(self, path):
        self.meta = json.load(open(path + ".json"))
        self.names = self.meta["bones"]
        frames = self.meta["frames"]
        self.f = len(frames)
        self.data = np.fromfile(path + ".bin", ">f4").reshape(self.f, len(self.names), 9).astype(float)
        self.t = np.array([fr[0] for fr in frames])
        self.x = np.array([fr[2] for fr in frames])
        self.y = np.array([fr[3] for fr in frames])
        self.chosen = [fr[5] for fr in frames]
        self.state = [fr[6] for fr in frames]
        # Since the gun runs: the legs' and the hold controller's clip and phase (cycles, -1 none).
        self.legs = [(fr[7], fr[8]) if len(fr) > 7 else ("", -1) for fr in frames]
        self.arms = [(fr[9], fr[10]) if len(fr) > 9 else ("", -1) for fr in frames]
        self.steps = self.meta["steps"]


def rot_zyx(e):
    cx, sx = np.cos(e[..., 0]), np.sin(e[..., 0])
    cy, sy = np.cos(e[..., 1]), np.sin(e[..., 1])
    cz, sz = np.cos(e[..., 2]), np.sin(e[..., 2])
    one, zero = np.ones_like(cx), np.zeros_like(cx)
    rx = np.stack([one, zero, zero, zero, cx, -sx, zero, sx, cx], -1).reshape(e.shape[:-1] + (3, 3))
    ry = np.stack([cy, zero, sy, zero, one, zero, -sy, zero, cy], -1).reshape(e.shape[:-1] + (3, 3))
    rz = np.stack([cz, -sz, zero, sz, cz, zero, zero, zero, one], -1).reshape(e.shape[:-1] + (3, 3))
    return rz @ ry @ rx


def channels(model, run, frames):
    """Per bone, per frame: rotation (rest included), position offset, scale."""
    n, f = len(model.names), len(frames)
    rot = np.broadcast_to(model.rest[:, None, :], (n, f, 3)).copy()
    pos = np.zeros((n, f, 3))
    scl = np.ones((n, f, 3))
    for j, name in enumerate(run.names):
        i = model.index.get(name)
        if i is not None:
            rot[i] = run.data[frames, j, 0:3]
            pos[i] = run.data[frames, j, 3:6]
            scl[i] = run.data[frames, j, 6:9]
    return rot, pos, scl


def world(model, run, frames):
    rot, pos, scl = channels(model, run, frames)
    n, f = len(model.names), len(frames)
    w = np.zeros((n, f, 4, 4))
    for i in model.order:
        r = rot_zyx(rot[i]) * scl[i][:, None, :]
        p = model.pivot[i]
        local = np.zeros((f, 4, 4))
        local[:, :3, :3] = r
        local[:, :3, 3] = p + pos[i] * np.array([-1.0, 1.0, 1.0]) - r @ p
        local[:, 3, 3] = 1
        w[i] = local if model.parent[i] < 0 else w[model.parent[i]] @ local
    return w


def ankles(model, run, w):
    """World ankles per foot: (frames, 3) as forward, height, lateral (blocks); model height of the ankle."""
    out = {}
    for side in ("LeftFoot", "RightFoot"):
        i = model.index[side]
        p = w[i, :, :3, :3] @ model.pivot[i] + w[i, :, :3, 3]
        fwd = run.x + (-p[:, 2]) * model.bpp
        out[side] = (np.stack([fwd, run.y + p[:, 1] * model.bpp, p[:, 0] * model.bpp], -1), p[:, 1] * model.bpp)
    return out


def events(run):
    """(kind, time) for each start (forward 0 -> 1) and stop (1 -> 0) of the scenario's input."""
    result, prev = [], 0
    for t0, fwd, _sprint, flag in run.steps:
        fwd = fwd if flag in ("", "gun") else 0
        if prev == 0 and fwd == 1:
            result.append(("start", t0))
        if prev == 1 and fwd == 0:
            result.append(("stop", t0))
        prev = fwd
    return result


def window(run, t0, length):
    return np.nonzero((run.t >= t0 - 1e-6) & (run.t < t0 + length))[0]


def metrics(model, run):
    frames = np.arange(run.f)
    w = world(model, run, frames)
    feet = ankles(model, run, w)
    idle_h = {k: v[1][0] for k, v in feet.items()}
    planted = {k: v[1] <= idle_h[k] + PLANTED for k, v in feet.items()}
    # Per-frame planted ankle travel over the ground (cm).
    slide = np.zeros(run.f)
    for k, (p, _h) in feet.items():
        d = np.linalg.norm(np.diff(p[:, [0, 2]], axis=0), axis=1) * 100
        d[d > 100] = 0  # a teleport, not a slide
        both = planted[k][1:] & planted[k][:-1]
        slide[1:] += np.where(both, d, 0)
    # Contact slide: the ball (toe joint) and heel (behind the ankle, at the ball's height) of each foot, fixed in the
    # foot bone; a point is down within 1 cm of its idle height, and a foot slides by its least-moving point that is
    # down, so heel-to-toe roll (the ankle moving over a planted ball) does not count.
    contact = np.zeros(run.f)
    for side, toe in (("LeftFoot", "Bip001_L_Toe0"), ("RightFoot", "Bip001_R_Toe0")):
        i, j = model.index[side], model.index.get(toe)
        if j is None:
            continue
        ankle, ball = model.pivot[i], model.pivot[j]
        heel = np.array([ankle[0], ball[1], ankle[2] + 0.5 * (ankle[2] - ball[2])])
        moves = []
        for point in (ball, heel):
            p = w[i, :, :3, :3] @ point + w[i, :, :3, 3]
            world_p = np.stack([run.x + (-p[:, 2]) * model.bpp, p[:, 0] * model.bpp], -1)
            down = p[:, 1] * model.bpp <= p[0, 1] * model.bpp + 0.01
            d = np.linalg.norm(np.diff(world_p, axis=0), axis=1) * 100
            d[d > 100] = 0
            moves.append(np.where(down[1:] & down[:-1], d, np.inf))
        least = np.minimum(moves[0], moves[1])
        contact[1:] += np.where(np.isfinite(least), least, 0)
    # Largest per-frame rotation change of an animated bone (degrees).
    rot, pos, _ = channels(model, run, frames)
    animated = [model.index[n] for n in run.names if n in model.index]
    r = rot_zyx(rot[animated])
    rel = np.einsum("bfji,bfjk->bfik", r[:, 1:], r[:, :-1])
    cos = np.clip((np.trace(rel, axis1=-2, axis2=-1) - 1) / 2, -1, 1)
    jump = np.zeros(run.f)
    jump[1:] = np.degrees(np.arccos(cos)).max(0)
    root = model.index.get("Root")
    root_jump = np.zeros(run.f)
    if root is not None:
        root_jump[1:] = np.linalg.norm(np.diff(pos[root], axis=0), axis=1) * model.bpp * 100
    # Frames where the controller changed clip (and the one after): pops of the runtime's hand-offs; the rest of a
    # window shows the clips' own motion (the importer's keys).
    switch = np.zeros(run.f, bool)
    for f in range(1, run.f):
        if run.state[f] != run.state[f - 1]:
            switch[f:f + 2] = True

    def summary(idx):
        sw, cl = idx[switch[idx]], idx[~switch[idx]]
        return {"slide_cm": float(slide[idx].sum()), "max_slide_cm_per_frame": float(slide[idx].max()),
                "max_jump_deg": float(jump[idx].max()),
                "switch_jump_deg": float(jump[sw].max()) if len(sw) else 0.0,
                "clip_jump_deg": float(jump[cl].max()) if len(cl) else 0.0,
                "max_root_cm": float(root_jump[idx].max())}
    out = {}
    for kind, t0 in events(run):
        out[f"{kind}@{t0:.2f}"] = summary(window(run, t0, 1.2 if kind == "start" else 1.5))
    # The steady loop: whole cycles (as the mode plays them: REV 28 at the clip's length, loco on its N-tick grid) up
    # to 1.5 s before the first stop; slide reported per cycle.
    stops = [t for k, t in events(run) if k == "stop"]
    if stops:
        before = int(np.argmin(np.abs(run.t - (stops[0] - 0.1))))
        gait = "run" if run.state[before].endswith("run") else "walk"
        period = model.loop_seconds[gait]
        if run.meta["mode"] == "loco":
            period = max(2, round(period * 20)) / 20
        cycles = max(1, int(1.5 // period))
        idx = window(run, stops[0] - cycles * period, cycles * period)
        out["loop"] = summary(idx)
        out["loop"]["cycles"] = cycles
        out["loop"]["slide_cm"] /= cycles
    series = {"slide": slide, "contact": contact, "jump": jump, "root": root_jump, "switch": switch}
    return out, w, feet, planted, series


def segment_windows(model, run):
    """The loco run's clips as time windows: start, stop, settle, and the first loop cycle after a start (N ticks)."""
    result, f = [], 0
    while f < run.f:
        g = f
        while g + 1 < run.f and run.state[g + 1] == run.state[f]:
            g += 1
        state = run.state[f].replace("Coded -> ", "")
        t0, t1 = run.t[f], run.t[g] + 1 / FPS
        if "_start" in state:
            kind = "start"
        elif "_stop_" in state:
            kind = "stop"
        elif "_settle_" in state:
            kind = "settle"
        elif state in ("walk", "run", "tac:walk", "tac:run") and result and result[-1][0] == "start":
            kind = "loop cycle 1"
            t1 = min(t1, t0 + max(2, round(model.loop_seconds[state] * 20)) / 20)
        elif state == "tac:idle" and result and result[-1][0] == "settle":
            kind = "stance"
        else:
            kind = None
        if kind:
            result.append((kind, state, t0, t1))
        f = g + 1
    return result


# ---- contact sheets ------------------------------------------------------------------------------------------------


def render(model, run, w, frame, view, center, half, size=(170, 250), dots=None, gun=None):
    m = w[:, frame]
    joints, weights = model.joints, model.weights
    mats = np.einsum("vk,vkij->vij", weights, m[joints])
    p = np.einsum("vij,vj->vi", mats[:, :3, :3], model.positions) + mats[:, :3, 3]
    n = np.einsum("vij,vj->vi", mats[:, :3, :3], model.normals)
    n /= np.maximum(np.linalg.norm(n, axis=1, keepdims=True), 1e-9)
    fwd = run.x[frame] + (-p[:, 2]) * model.bpp
    up = run.y[frame] + p[:, 1] * model.bpp
    lat = p[:, 0] * model.bpp
    W, H = size
    scale = H / (2 * half)
    if view == "side":
        sx, depth, light = (fwd - center) * scale + W / 2, lat, np.array([0.3, 0.8, 0.5])
        nn = np.stack([-n[:, 2], n[:, 1], n[:, 0]], -1)
    else:
        sx, depth, light = (lat - 0) * scale + W / 2, fwd, np.array([0.3, 0.8, 0.5])
        nn = np.stack([n[:, 0], n[:, 1], -n[:, 2]], -1)
    sy = H - (up - (-0.15)) * scale
    light /= np.linalg.norm(light)
    shade = 0.45 + 0.55 * np.abs(nn @ light)
    tri = model.triangles
    xy = np.stack([sx, sy], -1)[tri]
    iw = (1.0 / (100.0 - depth))[tri]
    frame_buf = raster.Frame(W, H, (34, 36, 42))
    raster.draw(frame_buf, raster.Textures(), xy, iw, np.zeros(tri.shape + (2,)), shade[tri],
                np.full(len(tri), -1), np.tile([[0.86, 0.80, 0.76]], (len(tri), 1)))
    if gun is not None:
        # The gun (tools/tac GunShape: TACZ model at RightHandLocator, item scale) in the same view.
        g = gun.world(model, m)[0]
        gf = run.x[frame] + (-g[..., 2]) * model.bpp
        gu = run.y[frame] + g[..., 1] * model.bpp
        gl = g[..., 0] * model.bpp
        gx, gd = ((gf - center) * scale + W / 2, gl) if view == "side" else (gl * scale + W / 2, gf)
        normal = np.cross(g[:, 1] - g[:, 0], g[:, 2] - g[:, 0])
        normal /= np.maximum(np.linalg.norm(normal, axis=1, keepdims=True), 1e-9)
        gs = np.repeat((0.45 + 0.55 * np.abs(normal @ np.array([0.3, 0.8, 0.5]) / np.linalg.norm([0.3, 0.8, 0.5])))
                       [:, None], 3, 1)
        raster.draw(frame_buf, raster.Textures(), np.stack([gx, H - (gu + 0.15) * scale], -1), 1.0 / (100.0 - gd),
                    np.zeros(g.shape[:2] + (2,)), gs, np.full(len(g), -1), np.tile([[0.30, 0.32, 0.38]], (len(g), 1)))
    image = Image.fromarray(frame_buf.color)
    d = ImageDraw.Draw(image)
    ground = H - (0 - (-0.15)) * scale
    d.line([(0, ground), (W, ground)], fill=(90, 160, 90))
    if view == "side":
        # A tick mark every 0.25 blocks of ground, fixed in the world: sliding feet move against them.
        for k in range(-8, 9):
            gx = (math.floor(center * 4) / 4 + k * 0.25 - center) * scale + W / 2
            d.line([(gx, ground), (gx, ground + 5)], fill=(90, 160, 90))
    for (fx, fy, ok) in dots or []:
        px = (fx - center) * scale + W / 2 if view == "side" else fx * scale + W / 2
        py = H - (fy + 0.15) * scale
        d.ellipse([px - 3, py - 3, px + 3, py + 3], fill=(60, 220, 90) if ok else (240, 70, 60))
    return image


def sheet(model, runs, ws, feets, planteds, t0, times, view, title, path, gun=None):
    tiles, labels = [], []
    for label in runs:
        run, w, feet, planted = runs[label], ws[label], feets[label], planteds[label]
        for dt in times:
            f = int(np.argmin(np.abs(run.t - (t0 + dt))))
            # Side view: the camera follows the body; the ground ticks stay fixed in the world.
            center = run.x[f] if view == "side" else 0
            dots = []
            for k in ("LeftFoot", "RightFoot"):
                p = feet[k][0]
                if planted[k][f]:
                    moving = f > 0 and planted[k][f - 1] and np.linalg.norm(p[f, [0, 2]] - p[f - 1, [0, 2]]) * 100 > 0.3
                    dots.append((p[f, 0] if view == "side" else p[f, 2], p[f, 1] - run.y[f], not moving))
            tiles.append(render(model, run, w, f, view, center, 1.15, dots=dots, gun=gun))
            labels.append(f"{label} +{dt:.2f}s {run.state[f].replace('Coded -> ', '').replace('loco:', '')[:22]}")
    cols = len(times)
    tw, th = tiles[0].size
    out = Image.new("RGB", (cols * tw, 2 * th + 24), (16, 16, 16))
    d = ImageDraw.Draw(out)
    d.text((6, 6), title, fill=(255, 255, 255))
    for i, (im, lab) in enumerate(zip(tiles, labels)):
        x, y = (i % cols) * tw, (i // cols) * th + 24
        out.paste(im, (x, y))
        d.rectangle([x, y, x + tw - 1, y + 12], fill=(0, 0, 0))
        d.text((x + 3, y + 1), lab, fill=(255, 230, 80))
    out.save(path)


# ---- main -----------------------------------------------------------------------------------------------------------


def same(runs_dir, sc, a, b):
    return bool(np.array_equal(np.fromfile(os.path.join(runs_dir, f"{sc}.{a}.bin"), ">f4"),
                               np.fromfile(os.path.join(runs_dir, f"{sc}.{b}.bin"), ">f4")))


def phase_error(run):
    """The sprint hold clip's phase against the legs' loop (cycles) over frames where both play run clips."""
    errors = [abs((arm[1] - leg[1] + 0.5) % 1 - 0.5) for leg, arm in zip(run.legs, run.arms)
              if leg[0] == "tac:run" and arm[0].startswith("tac:run")]
    return {"frames": len(errors), "max": max(errors) if errors else 0.0,
            "mean": float(np.mean(errors)) if errors else 0.0}


def main():
    work, shots, names = sys.argv[1], sys.argv[2], sys.argv[3:]
    os.makedirs(shots, exist_ok=True)
    sys.path.insert(0, os.path.join(HERE, "..", "tac"))
    sys.path.insert(0, os.path.join(HERE, "..", "..", "motion"))
    import sheets as tac  # noqa: E402 (tools/tac: the TACZ gun at RightHandLocator)
    jar = os.environ.get("FPBENCH_TACZ_JAR", os.path.expanduser("~/ysm/bfm-port/libs/tacz-forge-1.20.1-1.2.0-hotfix.jar"))
    guns = {cls: tac.GunShape(gid, jar, None) for cls, gid in GUN_CLASSES.items()}
    report = {"equality": {}, "metrics": {}}
    lines = ["# Loco harness metrics", ""]
    for name in names:
        model = Model(os.path.join(work, "models", name))
        runs_dir = os.path.join(work, "runs", name)
        eq = {}
        for sc in EQ_SCENARIOS + LOCO_SCENARIOS + GUN_SCENARIOS:
            entry = {"switch_off_equal": same(runs_dir, sc, "rev28", "loco.noloco")}
            if sc in EQ_SCENARIOS:
                entry["loco_equal"] = same(runs_dir, sc, "rev28", "loco")
            if sc in GUN_SCENARIOS:
                # loco_transitions=false with a gun: as before the gun set (TACZ's main channel passed through).
                entry["gun_off_equal"] = same(runs_dir, sc, "tacpass", "loco.noloco")
            else:
                # Without a gun the gun set never plays: as before it.
                entry["no_gun_equal"] = same(runs_dir, sc, "tacpass", "loco")
            eq[sc] = entry
        report["equality"][name] = eq
        per, series = {}, {}
        for sc in LOCO_SCENARIOS + GUN_SCENARIOS:
            before = GUN_BEFORE if sc in GUN_SCENARIOS else "REV 28"
            per[sc], series[sc] = {}, {}
            for label, suffix in ((before, ".tacpass" if sc in GUN_SCENARIOS else ".rev28"), ("loco", ".loco")):
                run = Run(os.path.join(runs_dir, sc + suffix))
                result = metrics(model, run)
                per[sc][label] = result[0]
                series[sc][label] = (run, result[4])
        # Per segment: the loco run's start, stop, settle, stance and first loop cycle, the run before over the same times.
        segments = []
        for sc in SEGMENT_SCENARIOS + GUN_SEGMENTS:
            before = GUN_BEFORE if sc in GUN_SCENARIOS else "REV 28"
            (loco_run, after), (rev_run, earlier) = series[sc]["loco"], series[sc][before]
            for kind, clip, t0, t1 in segment_windows(model, loco_run):
                row = {"scenario": sc, "segment": kind, "clip": clip, "t0": float(t0), "seconds": float(t1 - t0),
                       "before": before}
                for label, run, s in (("before", rev_run, earlier), ("loco", loco_run, after)):
                    idx = np.nonzero((run.t >= t0 - 1e-6) & (run.t < t1 - 1e-6))[0]
                    row[label] = {"slide_cm": float(s["slide"][idx].sum()), "contact_cm": float(s["contact"][idx].sum()),
                                  "jump_deg": float(s["jump"][idx].max()),
                                  "root_cm": float(s["root"][idx].max()),
                                  "states": sorted({run.state[i].replace("Coded -> ", "") for i in idx})}
                segments.append(row)
        per["segments"] = segments
        # The gun sprint's arms (hold_mainhand tac:run:<class>) against the legs' loop.
        phases = {}
        for sc in GUN_RUNS:
            phases[sc] = {mode: phase_error(Run(os.path.join(runs_dir, f"{sc}.{mode}")))
                          for mode in ("tacpass", "nofollow", "loco")}
        per["phase"] = phases
        report["metrics"][name] = per
        # Contact sheets: walk and run stops, walk start; with a gun (drawn in the right hand) the same against REV 33.
        for sc, kind, times in (("rest_walk_stop", "stop", [0, .1, .2, .3, .4, .5, .6, .8, 1.0, 1.3]),
                                ("rest_run_stop", "stop", [0, .1, .2, .3, .45, .6, .8, 1.0, 1.3, 1.6]),
                                ("rest_walk_stop", "start", [0, .08, .16, .24, .32, .45, .6, .75, .9, 1.05]),
                                ("gun_walk_stop_rifle", "stop", [0, .1, .2, .3, .4, .5, .6, .8, 1.0, 1.4]),
                                ("gun_run_stop_rifle", "stop", [0, .1, .2, .3, .45, .6, .8, 1.0, 1.3, 1.6]),
                                ("gun_run_stop_rifle", "start", [0, .08, .16, .24, .32, .45, .6, .75, .9, 1.05]),
                                ("gun_run_stop_pistol", "stop", [0, .1, .2, .3, .45, .6, .8, 1.0, 1.3, 1.6])):
            armed = sc.startswith("gun_")
            before = GUN_BEFORE if armed else "REV 28"
            runs, ws, feets, planteds = {}, {}, {}, {}
            for label, suffix in ((before, ".tacpass" if armed else ".rev28"), ("loco", ".loco")):
                run = Run(os.path.join(runs_dir, sc + suffix))
                _, w, feet, planted, _ = metrics(model, run)
                runs[label], ws[label], feets[label], planteds[label] = run, w, feet, planted
            t0 = [t for k, t in events(runs["loco"]) if k == kind][0]
            for view in ("side", "front"):
                path = os.path.join(shots, f"{name}_{sc}_{kind}_{view}.png")
                sheet(model, runs, ws, feets, planteds, t0, times, view,
                      f"{name} {sc} {kind} ({view}): {before} (top) vs loco (bottom); camera follows the body, ground "
                      "ticks every 0.25 block fixed in the world; dots = planted ankles, red = sliding", path,
                      gun=guns[sc.rsplit("_", 1)[1]] if armed else None)
        lines += [f"## {name}", "", "Planted-ankle slide over the ground (cm; loop row: per cycle), largest per-frame "
                  "bone rotation change (deg at 60 FPS) at clip hand-offs and inside clips, largest Root position "
                  f"change (cm/frame). Before (REV 28, with a gun {GUN_BEFORE}) / loco.", "",
                  "| scenario | window | slide | hand-off jump | in-clip jump | root jump |", "|---|---|---|---|---|---|"]
        for sc in LOCO_SCENARIOS + GUN_SCENARIOS:
            before, after = per[sc][GUN_BEFORE if sc in GUN_SCENARIOS else "REV 28"], per[sc]["loco"]
            for key in after:
                b, a = before.get(key, {}), after[key]
                nan = float("nan")
                lines.append(f"| {sc} | {key} | {b.get('slide_cm', nan):.1f} / {a['slide_cm']:.1f} | "
                             f"{b.get('switch_jump_deg', nan):.1f} / {a['switch_jump_deg']:.1f} | "
                             f"{b.get('clip_jump_deg', nan):.1f} / {a['clip_jump_deg']:.1f} | "
                             f"{b.get('max_root_cm', nan):.2f} / {a['max_root_cm']:.2f} |")
        lines += ["", f"Per segment (the loco run's clips; the run before, REV 28 or with a gun {GUN_BEFORE}, over "
                  "the same times): planted-ankle slide (cm), contact slide (cm: the least-moving of ball and heel while "
                  "down, so heel-to-toe roll does not count), largest per-frame bone rotation change (deg), largest Root "
                  "change (cm/frame). Before / loco.", "",
                  "| scenario | segment | loco clip | from s | length s | ankle slide | contact slide | jump | root | "
                  "before shows |", "|---|---|---|---|---|---|---|---|---|---|"]
        for row in segments:
            b, a = row["before"], row["loco"]
            lines.append(f"| {row['scenario']} | {row['segment']} | {row['clip'].replace('loco:', '')} | "
                         f"{row['t0']:.2f} | {row['seconds']:.2f} | {b['slide_cm']:.1f} / {a['slide_cm']:.1f} | "
                         f"{b['contact_cm']:.1f} / {a['contact_cm']:.1f} | "
                         f"{b['jump_deg']:.1f} / {a['jump_deg']:.1f} | {b['root_cm']:.2f} / {a['root_cm']:.2f} | "
                         f"{' + '.join(b['states'])} |")
        lines += ["", "Gun sprint: hold clip phase against the legs' loop (cycles), frames where both play run clips.", "",
                  f"| scenario | {GUN_BEFORE} max / mean | loco without following max / mean | loco max / mean |",
                  "|---|---|---|---|"]
        for sc, p in phases.items():
            lines.append(f"| {sc} | " + " | ".join(f"{p[m]['max']:.3f} / {p[m]['mean']:.3f} ({p[m]['frames']})"
                                                   for m in ("tacpass", "nofollow", "loco")) + " |")
        lines += ["", f"| scenario | switch off == REV 28 | loco == REV 28 (non-loco states) | no gun: loco == {GUN_BEFORE} | "
                  f"gun, switch off == {GUN_BEFORE} |", "|---|---|---|---|---|"]
        for sc, e in eq.items():
            lines.append(f"| {sc} | {e['switch_off_equal']} | {e.get('loco_equal', '-')} | {e.get('no_gun_equal', '-')} | "
                         f"{e.get('gun_off_equal', '-')} |")
        lines.append("")
        print(f"{name}: done")
    json.dump(report, open(os.path.join(work, "metrics.json"), "w"), indent=1)
    open(os.path.join(work, "metrics.md"), "w").write("\n".join(lines))
    print("\n".join(lines))


if __name__ == "__main__":
    main()
