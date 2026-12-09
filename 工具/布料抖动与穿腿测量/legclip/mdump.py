"""mdump.py <out dir> <humanoid dir or -> folder...: full GenGeoDump with the new importer classes (/tmp/cl/cls first)
into <out dir>/<folder>.pb; with a humanoid dir, <humanoid dir>/<folder>.json replaces the package humanoid.json."""
import os
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/cj")
from fetch import fetch  # noqa: E402

J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
CP = "/tmp/cl/cls:/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.path.expanduser("~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so")
out_dir, humanoids = sys.argv[1], sys.argv[2]
os.makedirs(out_dir, exist_ok=True)
for folder in sys.argv[3:]:
    out = f"{out_dir}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/cl/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    model = fetch(folder, dest)
    if humanoids != "-":
        shutil.copy(f"{humanoids}/{folder}.json", os.path.join(dest, "humanoid.json"))
    env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
    with open(f"{out_dir}/{folder}.gen.full", "w") as log:
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g",
                        "-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model, out],
                       env=env, stdout=log, stderr=subprocess.STDOUT)
    subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|ring|hip cloth|anti-clip|garment' "
                   f"'{out_dir}/{folder}.gen.full' | cut -c1-1500 > '{out_dir}/{folder}.gen'", shell=True)
    os.remove(f"{out_dir}/{folder}.gen.full")
    shutil.rmtree(dest, ignore_errors=True)
    print(folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
