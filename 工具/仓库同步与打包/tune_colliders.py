#!/usr/bin/env python3
"""Per-model leg collider tuning: for each model, imports it with its package humanoid.json plus each candidate set of
cloth_collider_* keys, replays walk (65 fps) and seated (ReplayClothMetrics), and keeps the candidate with the lowest
score; writes <out>/best.json ({folder: keys to add}) and <out>/tune.jsonl (every run).

tune_colliders.py <out dir> [model folder ...]   (no folders: every model of the package)
env: PKG, PKG_SIZE, YSM_JAR, YSM_NATIVE_PATH, YSM_TEST, GD (GenGeoDump classes), CP
Score: walk + seated share of frames > 1 cm inside a thigh, + 10 x their deepest (cm), + walk normal flips / 10.
A candidate replaces the default only when it beats it by more than MARGIN (the replay is chaotic: small changes move
single models by several points).
"""
import json
import os
import re
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/sf/nb")
from r2zip import open_zip  # noqa: E402

CANDIDATES = [
    {},
    {"cloth_collider_skin": 0.006},
    {"cloth_collider_skin": 0.016},
    {"cloth_collider_skin": 0.02},
    {"cloth_collider_scale": {"thigh": 1.1}},
    {"cloth_collider_scale": {"thigh": 0.9}},
    {"cloth_collider_bands": {"thigh": 6}},
]
MARGIN = 5.0

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
z = open_zip(os.environ["PKG"], int(os.environ["PKG_SIZE"]))
models = {}
for info in z.infolist():
    p = info.filename.split("/")
    if len(p) >= 4 and p[0] == "ysm" and p[1] == "models" and p[-1].lower().endswith((".pmx", ".vrm", ".pmd")):
        models[p[2]] = info.filename
wanted = sys.argv[2:] or sorted(models)
java = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
cp = os.environ["GD"] + ":" + os.environ["YSM_JAR"] + ":" + os.environ["CP"]


def replay(pb, extra):
    env = dict(os.environ, YSM_SPRING_REPLAY_MODEL=pb, YSM_SPRING_REPLAY_RATE="65", **extra)
    log = subprocess.run([os.environ["YSM_TEST"], "--gtest_filter=SpringPhysicsTest.ReplayClothMetrics"],
                         capture_output=True, text=True, env=env, timeout=900)
    blocks = re.split(r"\n\s+(\d+ fps[^:]*):", log.stdout + log.stderr)
    if "65 fps" not in blocks:
        return None
    s = blocks[blocks.index("65 fps") + 1]
    th = re.search(r"by more than 1 cm in ([\d.]+)%.*?deepest ([\d.]+) cm", s)
    fl = re.search(r"normal flips (\d+)", s)
    return {"thigh1cm": float(th[1]), "deep": float(th[2]), "flips": int(fl[1])} if th and fl else None


best = json.load(open(os.path.join(out, "best.json"), encoding="utf-8")) if os.path.exists(
    os.path.join(out, "best.json")) else {}
for name in wanted:
    if name in best:
        continue
    rel = models[name].split("/", 3)[3]
    base = json.loads(z.read(f"ysm/models/{name}/humanoid.json"))
    if not base.get("cloth_colliders"):
        best[name] = {"skipped": "no cloth_colliders"}
        continue
    work = os.path.join(out, "work")
    shutil.rmtree(work, ignore_errors=True)
    model_path = os.path.join(work, rel)
    os.makedirs(os.path.dirname(model_path), exist_ok=True)
    open(model_path, "wb").write(z.read(models[name]))
    runs = []
    for keys in CANDIDATES:
        json.dump(dict(base, **keys), open(os.path.join(os.path.dirname(model_path), "humanoid.json"), "w"),
                  ensure_ascii=False)
        pb = os.path.join(work, "m.pb")
        subprocess.run([java, "-Xmx2g", "-cp", cp, "com.elfmcys.ysm.format.parser.GenGeoDump", model_path, pb],
                       capture_output=True, timeout=600)
        walk = replay(pb, {}) if os.path.exists(pb) else None
        sit = replay(pb, {"YSM_SPRING_REPLAY_SIT": "1.4"}) if walk else None
        score = None
        if walk and sit:
            score = walk["thigh1cm"] + sit["thigh1cm"] + 10 * (walk["deep"] + sit["deep"]) + walk["flips"] / 10
        runs.append({"keys": keys, "walk": walk, "sit": sit, "score": score})
        with open(os.path.join(out, "tune.jsonl"), "a", encoding="utf-8") as f:
            f.write(json.dumps({"model": name, **runs[-1]}, ensure_ascii=False) + "\n")
        if os.path.exists(pb):
            os.remove(pb)
    shutil.rmtree(work, ignore_errors=True)
    scored = [r for r in runs if r["score"] is not None]
    default = runs[0]["score"]
    pick = min(scored, key=lambda r: r["score"]) if scored else None
    if pick is None or default is None or pick["score"] > default - MARGIN:
        best[name] = {}
    else:
        best[name] = pick["keys"]
    json.dump(best, open(os.path.join(out, "best.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(name, best[name], [r["score"] and round(r["score"], 1) for r in runs], flush=True)
