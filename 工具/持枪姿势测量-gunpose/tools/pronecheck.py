#!/usr/bin/env python3
"""GunPose harness (private): the lying / crawling gun hands, set against set, on the gunsim runtime.

    python3 pronecheck.py <model> <label=dump dir>...

Per class (rifle, pistol, rpg) and state (lying relaxed, lying aiming, crawling aiming, crawling): the left palm's
distance (cm) to the grip place the generated clip (HumanMega prone aim) holds it at in the RightHandLocator frame,
the rifle's to the TACZ handguard anchor (tools/tac/sheets.py), and the muzzle (yaw, pitch; 0 = ahead, yaw > 0 left).
"""
import json
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gunsheet as G  # noqa: E402
import gunsim  # noqa: E402
import proneik as P  # noqa: E402

tac = G.tac
SCRIPT = [("stand", 0.5, {}), ("prone", 1.5, {"crawl": True}), ("prone_aim", 1.0, {"aiming": True}),
          ("crawl_aim", 1.0, {"forward": 1}), ("crawl", 1.0, {"aiming": False})]


def main():
    name = sys.argv[1]
    sets = [a.split("=", 1) for a in sys.argv[2:]]
    for cls in ("rifle", "pistol", "rpg"):
        for label, dump in sets:
            model = G.loco.Model(dump)
            rig = P.Rig(os.path.join(dump, "model.json"))
            cm = model.bpp * 100
            gen = json.load(open(os.path.join(dump, "main.json")))["animations"][f"tac:climbing:{cls}"]
            rot, pos = P.pose(rig, gen, 0.0, "V")
            w = P.world(rig, rot, pos, ["LeftHandLocator", "RightHandLocator"])
            loc = w[rig.index["RightHandLocator"]]
            grip = np.linalg.inv(loc) @ np.append(P.point(rig, w, "LeftHandLocator"), 1.0)
            share = None
            if cls == "rifle":
                anchor = json.load(open(G.SOLDIER))["classes"]["rifle"]["anchor"]
                pts = tac.soldierdata.tacz_points(G.GUNS["rifle"], G.JAR)
                share = anchor[1] / pts[:, :, 1].min()
            gun = tac.GunShape(G.GUNS[cls], G.JAR, share)
            clips = json.load(open(os.path.join(dump, "final.json")))["animations"]
            world = gunsim.GunWorld(clips, os.path.join(dump, "model.json"), "m14", cls)
            frames = world.run(SCRIPT)
            out = []
            for state in ("prone", "prone_aim", "crawl_aim", "crawl"):
                t, _, wm, ctl, _ = [f for f in frames if f[1] == state][-1]
                place = (wm[model.index["RightHandLocator"]] @ grip)[:3]
                palm = tac.palm(model, wm)
                text = f"{state} grip {np.linalg.norm(palm - place) * cm:5.1f}"
                if share is not None:
                    text += f" anchor {np.linalg.norm(palm - gun.world(model, wm)[1]) * cm:5.1f}"
                out.append(text + f" muzzle {G.muzzle(model, wm)}")
            print(f"{name} {cls} {label}: " + " | ".join(out), flush=True)


if __name__ == "__main__":
    main()
