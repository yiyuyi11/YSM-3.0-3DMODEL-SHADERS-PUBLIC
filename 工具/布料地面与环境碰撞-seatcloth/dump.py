"""dump.py <out dir> folder...: GenGeoDump (full, with mesh) of package model folders with the committed importer
classes (ysm-merge-hm build/classes) into <out dir>/<folder>.pb, log lines into <folder>.gen. Local package copy
(~/ysm/refs/v20/pkg) first, else the v20.1 package on R2 (fetch.py)."""
import os, shutil, subprocess, sys
sys.path.insert(0, "/tmp/cj")
from fetch import fetch
J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
out_dir = sys.argv[1]
CP = "/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.path.expanduser("~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so")
os.makedirs(out_dir, exist_ok=True)
for folder in sys.argv[2:]:
    out = f"{out_dir}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/sc/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    local = os.path.expanduser(f"~/ysm/refs/v20/pkg/ysm/models/{folder}")
    if os.path.isdir(local):
        shutil.copytree(local, dest, ignore=shutil.ignore_patterns("animations"))
        model = [os.path.join(dest, f) for f in os.listdir(dest) if f.lower().endswith((".vrm", ".pmx", ".pmd"))][0]
    else:
        model = fetch(folder, dest)
    env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
    with open(f"{out_dir}/{folder}.gen.full", "w") as log:
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g",
                        "-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model, out],
                       env=env, stdout=log, stderr=subprocess.STDOUT)
    subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|ring|hip cloth|anti-clip|garment|endfield|Endfield|Exception|Error|seat|Seat' "
                   f"'{out_dir}/{folder}.gen.full' | cut -c1-2000 > '{out_dir}/{folder}.gen'", shell=True)
    os.remove(f"{out_dir}/{folder}.gen.full")
    if os.path.exists(os.path.join(dest, "humanoid.json")):
        shutil.copy(os.path.join(dest, "humanoid.json"), f"{out_dir}/{folder}.json")
    shutil.rmtree(dest, ignore_errors=True)
    print(folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
