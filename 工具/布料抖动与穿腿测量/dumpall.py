"""dumpall.py [folder ...]: every model of the v20.1 package (or the given folders): fetch the model file +
humanoid.json, GenGeoDump under heavy.sh, strip.py (no mesh / push-out: replay-only), keep /tmp/cj/pb/<folder>.pb,
.json (humanoid) and .gen (the importer's cloth lines); delete the model. Resumable (existing pbs are skipped)."""
import os
import shutil
import subprocess
import sys

sys.path.insert(0, "/tmp/cj")
from fetch import fetch  # noqa: E402

folders = [line.split("\t")[2].split("/")[2] for line in open("/tmp/cj/models.tsv", encoding="utf-8")]
order = sys.argv[1:] or folders
J = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")
CP = "/tmp/cj/gd:" + open("/tmp/cj/cp.txt").read().strip()
NATIVE = os.path.expanduser(os.environ.get(
    "DUMP_NATIVE", "~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so"))
PB = os.environ.get("DUMP_DIR", "/tmp/cj/pb")
os.makedirs(PB, exist_ok=True)
for i, folder in enumerate(order):
    out = f"{PB}/{folder}.pb"
    if os.path.exists(out):
        continue
    dest = f"/tmp/cj/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    try:
        model = fetch(folder, dest)
    except Exception as e:
        print("fetch failed", folder, repr(e)[:200], flush=True)
        model = None
    if model:
        full = f"{PB}/{folder}.full.pb"
        env = dict(os.environ, HEAVY_MEM="2600M", YSM_NATIVE_PATH=NATIVE)
        with open(f"{PB}/{folder}.gen.full", "w") as log:
            subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "timeout", "900", J, "-Xmx2g",
                            "-Dysm.cloth.debug=true", "-cp", CP, "com.elfmcys.ysm.format.parser.GenGeoDump", model,
                            full], env=env, stdout=log, stderr=subprocess.STDOUT)
        subprocess.run(f"grep -E 'cloth|island|spring|MMD physics|Garment|garment|ring|hip cloth|anti-clip|back_keep' "
                       f"'{PB}/{folder}.gen.full' | cut -c1-600 > '{PB}/{folder}.gen'", shell=True)
        os.remove(f"{PB}/{folder}.gen.full")
        if os.path.exists(full) and os.path.getsize(full) > 0:
            subprocess.run(["python3", "/tmp/cj/strip.py", full, out])
            shutil.copy(os.path.join(os.path.dirname(model), "humanoid.json"), f"{PB}/{folder}.json")
        else:
            print("no pb", folder, flush=True)
        if os.path.exists(full):
            os.remove(full)
    shutil.rmtree(dest, ignore_errors=True)
    print(i + 1, folder, os.path.getsize(out) if os.path.exists(out) else "-", flush=True)
