"""dump.py <out dir> <classes dir or -> folder...: GenGeoDump of package model folders with the importer classes in
<classes dir> (before ysm-merge-hm build/classes on the classpath), stripped (no mesh / push-out, strip.py) into
<out dir>/<folder>.pb, importer log lines into <folder>.gen. Model files stream from R2 (fetch.py) one at a time."""
import os
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/cj")
from fetch import fetch  # noqa: E402

J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
out_dir, classes = sys.argv[1], sys.argv[2]
CP = ("" if classes == "-" else classes + ":") + "/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.environ.get("YSM_NATIVE_PATH",
                        os.path.expanduser("~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so"))
os.makedirs(out_dir, exist_ok=True)
for folder in sys.argv[3:]:
    out = f"{out_dir}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/hc/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    model = fetch(folder, dest)
    full = f"{out_dir}/{folder}.full.pb"
    env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
    with open(f"{out_dir}/{folder}.gen.full", "w") as log:
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g"] +
                       os.environ.get("EXTRA_JAVA", "").split() +
                       ["-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model, full],
                       env=env, stdout=log, stderr=subprocess.STDOUT)
    subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|ring|hip cloth|anti-clip|garment|endfield|Endfield|"
                   f"Exception|Error|hair' '{out_dir}/{folder}.gen.full' | cut -c1-3000 > '{out_dir}/{folder}.gen'",
                   shell=True)
    os.remove(f"{out_dir}/{folder}.gen.full")
    if os.path.exists(full):
        subprocess.run(["python3", "/tmp/cj/strip.py", full, out], check=True)
        os.remove(full)
    shutil.copy(os.path.join(dest, "humanoid.json"), f"{out_dir}/{folder}.json")
    shutil.rmtree(dest, ignore_errors=True)
    print(folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
