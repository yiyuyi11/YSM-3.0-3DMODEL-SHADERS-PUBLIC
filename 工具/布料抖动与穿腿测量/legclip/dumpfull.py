"""dumpfull.py folder...: full GenGeoDump (mesh + push-out kept) into /tmp/cl/full/<folder>.pb (+ .json, .gen).
Env: DUMP_DIR, DUMP_NATIVE, GD_CP (extra classpath dirs before cp.txt, e.g. changed importer classes)."""
import os, shutil, subprocess, sys
sys.path.insert(0, "/tmp/cj")
from fetch import fetch
J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
CP = os.environ.get("GD_CP", "") + "/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.path.expanduser(os.environ.get("DUMP_NATIVE", "~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so"))
PB = os.environ.get("DUMP_DIR", "/tmp/cl/full")
os.makedirs(PB, exist_ok=True)
for folder in sys.argv[1:]:
    out = f"{PB}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/cl/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    model = fetch(folder, dest)
    hj = os.environ.get("HUMANOID_" + folder)
    if hj:
        shutil.copy(hj, os.path.join(dest, "humanoid.json"))
    env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
    with open(f"{PB}/{folder}.gen.full", "w") as log:
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g",
                        "-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model, out],
                       env=env, stdout=log, stderr=subprocess.STDOUT)
    subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|Garment|garment|ring|hip cloth|anti-clip|back_keep' "
                   f"'{PB}/{folder}.gen.full' | cut -c1-3000 > '{PB}/{folder}.gen'", shell=True)
    os.remove(f"{PB}/{folder}.gen.full")
    shutil.copy(os.path.join(dest, "humanoid.json"), f"{PB}/{folder}.json")
    shutil.rmtree(dest, ignore_errors=True)
    print(folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
