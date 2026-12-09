#!/usr/bin/env python3
"""Offline cloth replay of every model in a full package: for each folder, the model file plus two humanoid.json
configs (base package vs new package), GenGeoDump each, ReplayClothMetrics walk 65 fps and seated, collider debug.
Appends one JSON line per model to <out>/results.jsonl; resumable (skips done models).

cloth_batch.py <out dir> <tag> [model ...]
env: PKG_NEW, PKG_NEW_SIZE, HUM_OLD (json {zip path: humanoid}), YSM_JAR, YSM_NATIVE_PATH, YSM_TEST, GD (GenGeoDump
classes), CP
"""
import json
import os
import re
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/sf/nb")
from r2zip import open_zip  # noqa: E402

out, tag = sys.argv[1], sys.argv[2]
only = set(sys.argv[3:])
os.makedirs(out, exist_ok=True)
results = os.path.join(out, "results.jsonl")
done = set()
if os.path.exists(results):
    for line in open(results, encoding="utf-8"):
        r = json.loads(line)
        done.add((r["model"], r["tag"]))
z = open_zip(os.environ["PKG_NEW"], int(os.environ["PKG_NEW_SIZE"]))
old = json.load(open(os.environ["HUM_OLD"], encoding="utf-8"))
models = {}
for info in z.infolist():
    p = info.filename.split("/")
    if len(p) >= 4 and p[0] == "ysm" and p[1] == "models" and p[-1].lower().endswith((".pmx", ".vrm", ".pmd")):
        models[p[2]] = info.filename
java = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
cp = os.environ["GD"] + ":" + os.environ["YSM_JAR"] + ":" + os.environ["CP"]


def metrics(log):
    blocks = re.split(r"\n\s+(\d+ fps[^:]*):", log)
    if "65 fps" not in blocks:
        return None
    s = blocks[blocks.index("65 fps") + 1]
    th = re.search(r"by more than 2 mm in ([\d.]+)% of frames, by more than 1 cm in ([\d.]+)% \((\d+) joint-frames\), "
                   r"deepest ([\d.]+) cm", s)
    legs = re.search(r"legs ([\d.]+)% of frames \(deepest ([\d.]+) cm\)", s)
    ln = re.search(r"max stretch ([\d.]+)% \(each frame's largest ([\d.]+)%", s)
    fl = re.search(r"normal flips (\d+)", s)
    cr = re.search(r"crossing frames ([\d.]+)%", s)
    return {
        "thigh2mm": float(th[1]) if th else None, "thigh1cm": float(th[2]) if th else None,
        "thighDeep": float(th[4]) if th else None,
        "legs": float(legs[1]) if legs else None, "legsDeep": float(legs[2]) if legs else None,
        "linkMax": float(ln[1]) if ln else None, "linkAvg": float(ln[2]) if ln else None,
        "flips": int(fl[1]) if fl else None, "crossing": float(cr[1]) if cr else None,
    }


for name in sorted(models):
    if (only and name not in only) or (name, tag) in done:
        continue
    work = os.path.join(out, "work", name)
    shutil.rmtree(work, ignore_errors=True)
    rel = models[name].split("/", 3)[3]
    row = {"model": name, "tag": tag}
    try:
        data = z.read(models[name])
        new_hum = json.loads(z.read(f"ysm/models/{name}/humanoid.json"))
        old_hum = old.get(f"ysm/models/{name}/humanoid.json", {})
        configs = (("new", new_hum),) if os.environ.get("NEW_ONLY") else (("old", old_hum), ("new", new_hum))
        for cfg, hum in configs:
            d = os.path.join(work, cfg)
            os.makedirs(os.path.dirname(os.path.join(d, rel)), exist_ok=True)
            open(os.path.join(d, rel), "wb").write(data)
            json.dump(hum, open(os.path.join(os.path.dirname(os.path.join(d, rel)), "humanoid.json"), "w"),
                      ensure_ascii=False)
            pb = os.path.join(work, cfg + ".pb")
            gen = subprocess.run([java, "-Xmx2g", "-Dysm.cloth.debug=true", "-cp", cp,
                                  "com.elfmcys.ysm.format.parser.GenGeoDump", os.path.join(d, rel), pb],
                                 capture_output=True, text=True, timeout=600)
            if not os.path.exists(pb):
                row[cfg] = {"error": (gen.stdout + gen.stderr).strip().splitlines()[-1:]}
                continue
            res = {}
            if cfg == "new":
                txt = gen.stdout + gen.stderr
                bands = [float(x) for x in re.findall(r"band radius ([\d.]+)", txt)]
                clamps = [(float(a), float(b)) for a, b in re.findall(r"clamped ([\d.]+) -> (-?[\d.]+)", txt)]
                chains = re.findall(r"cloth chain (\S+): skirt", txt)
                res["bands"] = len(bands)
                res["skirtChains"] = len(chains)
                res["clamps"] = len(clamps)
                res["worstClamp"] = min((b / a for a, b in clamps if a > 0), default=1.0)
            for mode, extra in (("walk", {}), ("sit", {"YSM_SPRING_REPLAY_SIT": "1.4"})):
                env = dict(os.environ, YSM_SPRING_REPLAY_MODEL=pb, YSM_SPRING_REPLAY_RATE="65", **extra)
                rep = subprocess.run([os.environ["YSM_TEST"], "--gtest_filter=SpringPhysicsTest.ReplayClothMetrics"],
                                     capture_output=True, text=True, env=env, timeout=900)
                res[mode] = metrics(rep.stdout + rep.stderr)
            row[cfg] = res
    except Exception as e:  # recorded, next model
        row["error"] = repr(e)[:300]
    shutil.rmtree(work, ignore_errors=True)
    with open(results, "a", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False) + "\n")
    print(name, json.dumps({k: v for k, v in row.items() if k not in ("model", "tag")}, ensure_ascii=False)[:300],
          flush=True)
