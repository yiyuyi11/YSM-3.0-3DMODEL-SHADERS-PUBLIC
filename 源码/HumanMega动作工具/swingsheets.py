#!/usr/bin/env python3
"""HumanMega tool swings (ToolSwings with HumanMegaArms.swings) offline: contact sheets old vs new and arm metrics.

    python3 swingsheets.py <old dumps> <new dumps> <shots dir> <metrics.json> model...

Offline harness. A dump dir holds <model>/{main.json, model.json, mesh.bin} (LocoDump).
Swings are layered as YSM plays them standing: idle at its first key (the hold pose) under swing:<kind> (it replaces the
bones it keys); the sword's forehand with v.tool_slash 1, its backhand with 0; the mining strokes (parallel6) as offsets
added onto the hold while mining (v.tool_mining 1, the strokes' clock from 0), the main hand holding the tool (in
#minecraft:tools, as vanilla tools are: the hold is HeldItems' tool hold), standing (ctrl.idle 1: the carry layer and
the swings' carry undo both stay off, as in game; without it the swing's undo of the absent layer bent the arms). Head
pitch 0 (a level look), every other query 0. Metrics per swing, old and new, sampled at 30 fps (both arms):
- hyper, side, roll_upper, roll_fore, roll_hand, step (degrees): as gunsheets.py / armsheets.py; step_b: step with a held
  item outside #minecraft:tools (HeldItems' item hold instead of the tool hold);
- pen: deepest forearm or hand point inside the trunk (cm), head: inside the head sphere (cm);
- strike: where the right palm (RightHandLocator, the tool's grip; the tool turns with the hand, the swings key no
  locator) is at the swing's strike moment, from the right shoulder (cm, x right, y up, z ahead), and its speed there
  (m/s); shift: how far the new grip is from the old one at that moment (cm); tip / tipshift: the same for the tool's
  head as ToolSwings was fitted with it (from the grip along the locator's -z, 10 degrees toward the fingers, 9.7 px
  sword, 6 pick and axe, 8.5 shovel).
"""
import json
import math
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheets  # noqa: E402
from gunsheets import loco, tac  # noqa: E402
from fpb import molang  # noqa: E402

# Swing: (clip, extra env (tool: the held tool's kind), strike moments (start, cocked, strike, follow-through, recovery)
# in seconds, additive layer).
SWINGS = {
    "forehand": ("swing:sword", {"v.tool_slash": 1.0, "tool": "sword"}, (0.035, 0.08, 0.15, 0.21, 0.265), False),
    "backhand": ("swing:sword", {"v.tool_slash": 0.0, "tool": "sword"}, (0.035, 0.08, 0.15, 0.21, 0.265), False),
    "pickaxe": ("swing:pickaxe", {"tool": "pickaxe"}, (0.025, 0.07, 0.135, 0.165, 0.185), False),
    "axe": ("swing:axe", {"tool": "axe"}, (0.025, 0.075, 0.14, 0.17, 0.185), False),
    "shovel": ("swing:shovel", {"tool": "shovel"}, (0.025, 0.07, 0.13, 0.165, 0.185), False),
}
PERIOD = 0.55
for kind in ("pickaxe", "axe", "shovel"):
    # parallel6 strokes: their phase t.s = (life_time - 0.2) mod 0.55 / 0.55 with the strokes' clock at 0.
    SWINGS[kind + "_stroke"] = ("parallel6", {"v.tool_mining": 1.0, "tool": kind}, tuple(
        0.2 + PERIOD * s for s in (0.13, 0.49, 0.6, 0.7, 0.85)), True)
REACH = {"forehand": 9.7, "backhand": 9.7, "pickaxe": 6.0, "axe": 6.0, "shovel": 8.5}
TOOL = np.array([0.0, math.sin(math.radians(-10)), -math.cos(math.radians(-10))])


def holding(tool, tagged=True):
    """ctrl.hold for a main hand holding tool (a kind), in #minecraft:tools when tagged."""
    return lambda hand, what: 1.0 if hand == "mainhand" and (what == ":" + tool or (
        tagged and what == "#minecraft:tools")) else 0.0


def evaluate(text, env):
    """Molang with statements: assignments to t.* and a closing return."""
    if not isinstance(text, str) or ";" not in text:
        return molang.evaluate(text, env)
    env = dict(env)
    for statement in [s.strip() for s in text.split(";") if s.strip()]:
        if statement.startswith("return "):
            return molang.evaluate(statement[7:], env)
        name, expression = statement.split("=", 1)
        env[name.strip()] = molang.evaluate(expression, env)
    return 0.0


def value(v, env):
    if isinstance(v, list):
        return np.array([evaluate(x, env) for x in v][:3], float)
    if isinstance(v, dict):
        return value(v.get("post", v.get("pre", v.get("vector"))), env)
    return np.array([evaluate(v, env)] * 3, float)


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
    s = (t - times[i]) / (times[i + 1] - times[i])
    return value(a, env) * (1 - s) + value(b.get("pre", b.get("post")) if isinstance(b, dict) else b, env) * s


def pose(model, layers, env):
    """World matrices (bones, 4, 4) in pixels: layers (clip, time, additive) lowest first."""
    deg = np.zeros_like(model.rest)
    pos = np.zeros_like(model.rest)
    for clip, t, additive in layers:
        # While mining every tick swings again: the last swing started now.
        e = dict(env, **{"query.life_time": t}, **({"v.tool_start": t} if "v.tool_mining" in env else {}))
        for bone, chans in clip.get("bones", {}).items():
            i = model.index.get(bone)
            if i is None:
                continue
            if "rotation" in chans:
                k = channel(chans["rotation"], t, e)
                deg[i] = deg[i] + k if additive else k
            if "position" in chans and not additive:
                pos[i] = channel(chans["position"], t, e)
    rot = model.rest + np.radians(deg * np.array([-1.0, -1, 1]))
    w = np.zeros((len(model.names), 4, 4))
    for i in model.order:
        r = loco.rot_zyx(rot[i][None])[0]
        p = model.pivot[i]
        local = np.eye(4)
        local[:3, :3] = r
        local[:3, 3] = p + pos[i] * np.array([-1.0, 1, 1]) - r @ p
        w[i] = local if model.parent[i] < 0 else w[model.parent[i]] @ local
    return w


def layers(clips, kind, tagged=True):
    name, extra, moments, additive = SWINGS[kind]
    clip, idle = clips.get(name), clips.get("idle", {})
    if clip is None:
        return None
    extra = dict(extra)
    env = {"ysm.head_pitch": 0.0, "ysm.head_yaw": 0.0, "math.abs": abs, "ysm.has_mainhand": 1.0, "ctrl.idle": 1.0,
           "math.clamp": lambda x, a, b: min(max(x, a), b), "math.mod": lambda a, b: math.fmod(a, b),
           "ctrl.hold": holding(extra.pop("tool"), tagged), **extra}
    if additive:
        swing = clips.get("swing:" + kind.split("_")[0], {})
        return (lambda t: [(idle, 0.0, False), (swing, 0.0, False), (clip, t, True)]), env, moments, PERIOD
    return (lambda t: [(idle, 0.0, False), (clip, t, False)]), env, moments, armlength(clip)


def armlength(clip):
    return float(clip.get("animation_length", 0.3))


def steps(m, layer, env, length, offset):
    """Largest world turn of an arm bone (both arms) between 30 fps samples, degrees."""
    n = max(2, int(round(length * 30)))
    worlds = [pose(m, layer(offset + length * k / n), env) for k in range(n + 1)]
    bones = [m.index[s + b] for s in gunsheets.SIDES for b in ("Arm", "ForeArm", "Hand")]
    best = 0.0
    for a, b in zip(worlds, worlds[1:]):
        r = np.einsum("bji,bjk->bik", a[bones, :3, :3], b[bones, :3, :3])
        ang = np.degrees(np.arccos(np.clip((np.trace(r, axis1=1, axis2=2) - 1) / 2, -1, 1)))
        best = max(best, float(ang.max()))
    return best


def measure(probe, layer, env, moments, length, offset, reach):
    m = probe.m
    cm = m.bpp * 100
    n = max(2, int(round(length * 30)))
    times = [offset + length * k / n for k in range(n + 1)]
    out = {"hyper": 0.0, "side": 0.0, "roll_upper": 0.0, "roll_fore": 0.0, "roll_hand": 0.0, "step": 0.0, "pen": 0.0,
           "head": 0.0}
    empty = np.zeros((1, 3, 3))
    for t in times:
        w = pose(m, layer(t), env)
        for k, v in probe.angles(w).items():
            out[k] = max(out[k], v)
        pen, _, _, head = probe.depths(w, empty)
        out["pen"] = max(out["pen"], pen * cm)
        out["head"] = max(out["head"], head * cm)
    out["step"] = steps(m, layer, env, length, offset)
    out = {k: round(v, 1) for k, v in out.items()}
    strike, dt = moments[2], 1 / 60
    at = [pose(m, layer(strike + d), env) for d in (-dt, 0.0, dt)]
    grip = [tac.palm(m, w, "Right") for w in at]
    shoulder = probe.point(at[1], "RightArm")
    rel = (grip[1] - shoulder) * cm
    out["strike"] = [round(float(rel[0]), 1), round(float(rel[1]), 1), round(float(-rel[2]), 1)]
    out["speed"] = round(float(np.linalg.norm(grip[2] - grip[0]) / (2 * dt) * m.bpp), 2)
    out["grip"] = grip[1]
    locator = at[1][m.index["RightHandLocator"]][:3, :3]
    tip = grip[1] + locator @ TOOL * reach
    rel = (tip - shoulder) * cm
    out["tip"] = [round(float(rel[0]), 1), round(float(rel[1]), 1), round(float(-rel[2]), 1)]
    out["tipat"] = tip
    return out


def main():
    old_dir, new_dir, shots, metrics_path = sys.argv[1:5]
    models = sys.argv[5:]
    os.makedirs(shots, exist_ok=True)
    report = {}
    for name in models:
        model = loco.Model(os.path.join(new_dir, name))
        probe = gunsheets.Probe(model)
        sets = {which: json.load(open(os.path.join(d, name, "main.json")))["animations"]
                for which, d in (("old", old_dir), ("new", new_dir))}
        for kind in SWINGS:
            row = {}
            per = {which: layers(clips, kind) for which, clips in sets.items()}
            if per["new"] is None:
                continue
            for which, found in per.items():
                if found is None:
                    continue
                layer, env, moments, length = found
                offset = 0.2 if SWINGS[kind][3] else 0.0
                row[which] = measure(probe, layer, env, moments, length, offset, REACH[kind.split("_")[0]])
                untagged = layers(sets[which], kind, tagged=False)
                row[which]["step_b"] = round(steps(model, untagged[0], untagged[1], length, offset), 1)
            if "old" in row:
                row["new"]["shift"] = round(float(np.linalg.norm(row["new"]["grip"] - row["old"]["grip"])
                                                  * model.bpp * 100), 1)
                row["new"]["tipshift"] = round(float(np.linalg.norm(row["new"]["tipat"] - row["old"]["tipat"])
                                                     * model.bpp * 100), 1)
            for r in row.values():
                r.pop("grip")
                r.pop("tipat")
            report.setdefault(name, {})[kind] = row
            print(name, kind, row, flush=True)
            if os.environ.get("HM_NO_SHEETS"):
                continue
            rows = []
            for view in ("side", "front"):
                for which, found in per.items():
                    if found is None:
                        continue
                    layer, env, moments, _ = found
                    tiles = []
                    for t in moments:
                        w = pose(model, layer(t), env)
                        centre = (probe.point(w, "LeftArm") + probe.point(w, "RightArm")) / 2
                        shift = np.array([-centre[0], (gunsheets.HALF - 0.1) / model.bpp - centre[1], -centre[2]])
                        moved = w.copy()
                        moved[:, :3, 3] += shift
                        dots = [(tac.palm(model, w, "Right") + shift, (240, 70, 60)),
                                (tac.palm(model, w) + shift, (60, 220, 90))]
                        tiles.append((f"{kind} {t:.3f}s", tac.render(model, moved, np.zeros((0, 3, 3)), view,
                                                                    size=gunsheets.SIZE, half=gunsheets.HALF, dots=dots)))
                    rows.append((f"{which} {view}", tiles))
            tac.sheet(rows, os.path.join(shots, f"{name}_swing_{kind}.png"),
                      f"{name} {kind} (old = ToolSwings, new = HumanMega arms; red = right palm / tool grip, green = left "
                      f"palm; at start, cocked, strike, follow-through, recovery)")
    with open(metrics_path, "w") as f:
        json.dump(report, f, indent=1)
    keys = ["hyper", "side", "roll_upper", "roll_fore", "roll_hand", "step", "step_b", "pen", "head", "strike", "speed",
            "tip"]
    fmt = lambda v: "/".join(f"{x:g}" for x in v) if isinstance(v, list) else f"{v:g}"
    lines = ["| model | swing | " + " | ".join(f"{k} old / new" for k in keys) + " | shift | tipshift |",
             "|---|---|" + "---|" * (len(keys) + 2)]
    for name, rows in report.items():
        for kind, row in rows.items():
            lines.append(f"| {name} | {kind} | " + " | ".join(
                f"{fmt(row['old'][k]) if 'old' in row else '-'} / {fmt(row['new'][k])}" for k in keys)
                + f" | {row['new'].get('shift', '-')} | {row['new'].get('tipshift', '-')} |")
    with open(os.path.splitext(metrics_path)[0] + ".md", "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
