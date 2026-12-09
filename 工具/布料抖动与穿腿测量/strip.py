"""strip.py <in.pb> <out.pb>: a GenGeoDump GeoModel without its mesh (field 4) and the springs' per-vertex push-out
(SpringBones push_share 5, push_allowance 6, push_capsules 7, push_margin 12): render-only data, the spring replay's
pose hashes are unchanged. Keeps the survey's dumps small enough to keep."""
import sys

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
sys.path.insert(0, "/tmp/cj")
import pbread  # noqa: E402
from pbedit import encode  # noqa: E402

src, dst = sys.argv[1:3]
out = []
for f, w, v in pbread.fields(memoryview(open(src, "rb").read())):
    if f == 4:
        continue
    if f == 5:
        v = encode([(f2, w2, v2) for f2, w2, v2 in pbread.fields(v) if f2 not in (5, 6, 7, 12)])
    out.append((f, w, v))
open(dst, "wb").write(encode(out))
