"""batch.py [folder ...]: every model of the v20.1 package (or the given folders), priority cases first: fetch the model
file + humanoid.json, one.sh under heavy.sh (one lock per model), then delete the model (one model folder on disk at a
time). Resumable: folders with out/<folder>/done are skipped."""
import os
import shutil
import subprocess
import sys


sys.path.insert(0, "/tmp/cj")
from fetch import fetch  # noqa: E402

PRIORITY = ["鸣潮_千咲1.03_最新", "鸣潮_莉莉_修模绑骨后", "鸣潮_莉莉_护士服_修模绑骨后", "鸣潮_爱弥斯_校服_绑骨修模后",
            "OTs14皮肤_改", "千咲_泳装", "_刘莳皮肤", "pelica", "鸣潮_秧秧玄翎1.04_衣服更新2026.7.13", "鸣潮_洛瑟拉-二形态",
            "鸣潮_绯雪皮肤_修模绑骨后-绯雪", "菲欧妮"]
folders = [line.split("\t")[2].split("/")[2] for line in open("/tmp/cj/models.tsv", encoding="utf-8")]
vrm = [f for f in folders if f.isascii() and f.islower() and f not in PRIORITY]
rest = [f for f in folders if f not in PRIORITY and f not in vrm]
order = sys.argv[1:] or (PRIORITY + vrm + rest)
todo = [f for f in order if not os.path.exists(f"/tmp/cj/out/{f}/done")]
print(len(todo), "to do", flush=True)

fetched = {}


def get(folder):
    dest = f"/tmp/cj/m/{folder}"
    shutil.rmtree(dest, ignore_errors=True)
    try:
        fetched[folder] = fetch(folder, dest)
    except Exception as e:  # recorded; the run skips it
        fetched[folder] = None
        print("fetch failed", folder, repr(e)[:200], flush=True)


for i, folder in enumerate(todo):
    get(folder)
    model = fetched.get(folder)
    if model:
        env = dict(os.environ, HEAVY_MEM="2600M")
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "/tmp/cj/one.sh", model, f"/tmp/cj/out/{folder}"],
                       env=env)
        os.makedirs(f"/tmp/cj/out/{folder}", exist_ok=True)
        shutil.copy(os.path.join(os.path.dirname(model), "humanoid.json"), f"/tmp/cj/out/{folder}/humanoid.json")
    shutil.rmtree(f"/tmp/cj/m/{folder}", ignore_errors=True)
    t = open(f"/tmp/cj/out/{folder}/time.txt").read().split("\n")[-2] if os.path.exists(
        f"/tmp/cj/out/{folder}/time.txt") else "no output"
    print(i + 1, folder, t, flush=True)
