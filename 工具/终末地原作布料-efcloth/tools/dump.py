"""dump.py <out dir> <classes dir or -> folder...: GenGeoDump (full) of package model folders with the importer classes
in <classes dir> (before ysm-merge-hm build/classes) into <out dir>/<folder>.pb, log lines into <folder>.gen."""
import os, shutil, subprocess, sys
sys.path.insert(0, "/tmp/cj")
from fetch import fetch
J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
out_dir, classes = sys.argv[1], sys.argv[2]
CP = ("" if classes == "-" else classes + ":") + "/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.environ.get("YSM_NATIVE_PATH", os.path.expanduser("~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so"))
os.makedirs(out_dir, exist_ok=True)
for folder in sys.argv[3:]:
    out = f"{out_dir}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/efc/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    local = os.path.expanduser(f"~/ysm/refs/v20/pkg/ysm/models/{folder}")
    if os.path.isdir(local):
        shutil.copytree(local, dest, ignore=shutil.ignore_patterns("animations"))
        model = [os.path.join(dest, f) for f in os.listdir(dest) if f.lower().endswith((".vrm", ".pmx", ".pmd"))][0]
    else:
        model = fetch(folder, dest)
    hj = os.environ.get("HUMANOID_DIR")
    if hj and os.path.exists(f"{hj}/{folder}.json"):
        shutil.copy(f"{hj}/{folder}.json", os.path.join(dest, "humanoid.json"))
    env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
    with open(f"{out_dir}/{folder}.gen.full", "w") as log:
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g"] + os.environ.get("EXTRA_JAVA", "").split() + [
                        "-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model, out],
                       env=env, stdout=log, stderr=subprocess.STDOUT)
    subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|ring|hip cloth|anti-clip|garment|endfield|Endfield|Exception|Error' "
                   f"'{out_dir}/{folder}.gen.full' | cut -c1-2000 > '{out_dir}/{folder}.gen'", shell=True)
    os.remove(f"{out_dir}/{folder}.gen.full")
    shutil.rmtree(dest, ignore_errors=True)
    print(folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
