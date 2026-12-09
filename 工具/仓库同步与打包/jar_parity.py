#!/usr/bin/env python3
"""Imports every model of a full package with two jars and compares the springs and mesh of the GeoModels (sha256),
so a rebuilt jar can be checked against a released one on the released models' own humanoid.json files.

jar_parity.py <out.jsonl> <jar A> <jar B> [model folder ...]
env: PKG, PKG_SIZE, YSM_NATIVE_PATH, GD (GenGeoDump classes), CHK (Sha class dir), CP
"""
import json
import os
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/sf/nb")
from r2zip import open_zip  # noqa: E402

out, jar_a, jar_b = sys.argv[1:4]
z = open_zip(os.environ["PKG"], int(os.environ["PKG_SIZE"]))
models = {}
for info in z.infolist():
    p = info.filename.split("/")
    if len(p) >= 4 and p[0] == "ysm" and p[1] == "models" and p[-1].lower().endswith((".pmx", ".vrm", ".pmd")):
        models[p[2]] = info.filename
wanted = sys.argv[4:] or sorted(models)
java = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
done = set()
if os.path.exists(out):
    done = {json.loads(line)["model"] for line in open(out, encoding="utf-8")}
work = "/tmp/parity_work"
for name in wanted:
    if name in done:
        continue
    shutil.rmtree(work, ignore_errors=True)
    folder = f"ysm/models/{name}/"
    for info in z.infolist():
        n = info.filename
        if n.startswith(folder) and not n.endswith("/") and not n.lower().endswith(
                (".png", ".jpg", ".jpeg", ".tga", ".bmp", ".dds")) and not n.endswith("endfield_npr.json"):
            path = os.path.join(work, n[len(folder):])
            os.makedirs(os.path.dirname(path), exist_ok=True)
            open(path, "wb").write(z.read(info))
    model = os.path.join(work, models[name][len(folder):])
    row = {"model": name}
    for label, jar in (("a", jar_a), ("b", jar_b)):
        pb = os.path.join(work, label + ".pb")
        cp = os.environ["GD"] + ":" + jar + ":" + os.environ["CP"]
        gen = subprocess.run([java, "-Xmx2g", "-cp", cp, "com.elfmcys.ysm.format.parser.GenGeoDump", model, pb],
                             capture_output=True, text=True, timeout=900)
        if not os.path.exists(pb):
            row[label] = "error: " + " ".join((gen.stdout + gen.stderr).strip().splitlines()[-2:])[:300]
            continue
        sha = subprocess.run([java, "-cp", os.environ["CHK"] + ":" + jar + ":" + os.environ["CP"], "Sha", pb],
                             capture_output=True, text=True)
        row[label] = sha.stdout.strip()
    row["same"] = row.get("a") == row.get("b") and not str(row.get("a")).startswith("error")
    with open(out, "a", encoding="utf-8") as f:
        f.write(json.dumps(row, ensure_ascii=False) + "\n")
    print(name, row["same"], row.get("a"), row.get("b"), flush=True)
shutil.rmtree(work, ignore_errors=True)
