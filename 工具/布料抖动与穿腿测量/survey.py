"""survey.py <tag> [folder ...]: runs.sh on every kept dump (/tmp/cj/pb/<folder>.pb, or the given folders) into
/tmp/cj/s/<tag>/<folder>/, one heavy.sh lock per model; resumable (done markers). Environment passes through
(YSM_SPRING_FIX, YSM_TEST, RUNS)."""
import os
import shutil
import subprocess
import sys
import time

tag = sys.argv[1]
folders = sys.argv[2:] or sorted(p[:-3] for p in os.listdir("/tmp/cj/pb") if p.endswith(".pb"))
base = f"/tmp/cj/s/{tag}"
os.makedirs(base, exist_ok=True)
start = time.time()
for i, folder in enumerate(folders):
    work = f"{base}/{folder}"
    if os.path.exists(f"{work}/done"):
        continue
    env = dict(os.environ, HEAVY_MEM=os.environ.get("HEAVY_MEM", "2000M"))
    subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), "/tmp/cj/runs.sh", f"/tmp/cj/pb/{folder}.pb", work],
                   env=env)
    if os.path.exists(f"/tmp/cj/pb/{folder}.json"):
        shutil.copy(f"/tmp/cj/pb/{folder}.json", f"{work}/humanoid.json")
    print(i + 1, folder, f"{time.time() - start:.0f} s", flush=True)
