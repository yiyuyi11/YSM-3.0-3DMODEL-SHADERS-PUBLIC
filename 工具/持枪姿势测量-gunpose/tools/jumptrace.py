#!/usr/bin/env python3
"""GunPose harness (private): the gun's muzzle direction through two standing jumps, a running jump and an aimed jump,
per 60 fps frame, for chosen variants.

    GS_FPS=60 python3 jumptrace.py <dump dir> <class> <variant>... [--rows]

Prints per variant the largest muzzle deviation from the ground hold (degrees, yaw and pitch) while airborne and in the
0.5 s after each landing, and the largest muzzle turn between two frames; --rows prints every third frame.
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheet as G  # noqa: E402
import gunsim  # noqa: E402

SCRIPT = [("stand", 1.0, {}), ("j1", 1.2, {"jump_next": True}), ("j2", 1.2, {"jump_next": True}),
          ("aimj", 1.2, {"aiming": True, "jump_next": True}), ("aimj2", 1.2, {"jump_next": True}),
          ("runup", 1.2, {"aiming": False, "forward": 1, "sprint": True}), ("runj", 1.0, {"jump_next": True}),
          ("runj2", 1.0, {"jump_next": True})]


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    dump, cls, variants = args[0], args[1], args[2:]
    model = G.loco.Model(dump)
    for variant in variants:
        clips = json.load(open(os.path.join(dump if variant != "m11" else dump.replace("/d14/", "/d11/"),
                                            "final.json")))["animations"]
        world = gunsim.GunWorld(clips, os.path.join(dump, "model.json"), variant, cls)
        frames = world.run(SCRIPT)
        rows, worst, step, landed = [], {}, 0.0, -1.0
        previous = None
        for k, (t, label, w, ctl, (y, ground, mirror)) in enumerate(frames):
            yaw, pitch = G.muzzle(model, w)
            if previous is not None and label != "stand" and not label.startswith("run"):
                step = max(step, abs(yaw - previous[0]) + abs(pitch - previous[1]))
            previous = (yaw, pitch)
            if not ground:
                landed = t
            if label in ("stand", "runup"):
                continue
            base = (0.5, -0.2)
            if label.startswith("run"):
                continue  # the sprint carry is not the hold: reported in the rows only
            phase = "air" if not ground else ("landing" if t - landed < 0.5 and landed > 0 else None)
            if phase:
                d = worst.setdefault(f"{label} {phase}", [0.0, 0.0])
                d[0] = max(d[0], abs(yaw - base[0]))
                d[1] = max(d[1], abs(pitch - base[1]))
            if "--rows" in sys.argv and k % 3 == 0:
                rows.append(f"{t:5.2f} {label:5s} y={y:4.2f} {'R' if mirror else ' '} yaw={yaw:6.1f} "
                            f"pitch={pitch:6.1f} {ctl[1] or '':22s} {ctl[3] or '':18s} {ctl[4] or ''}")
        print(f"== {variant}: largest frame-to-frame muzzle turn {step:.1f} deg (yaw + pitch)")
        for key, (dy, dp) in worst.items():
            print(f"   {key:16s} max |yaw| {dy:5.1f}  max |pitch| {dp:5.1f}")
        if rows:
            print("\n".join(rows))


if __name__ == "__main__":
    main()
