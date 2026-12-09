"""evalpush.py <model> [runs...]: rendered-surface leg clipping of the saved debug poses (dbg/<model>.<run>) with the
original dump's push-out (full/) and the new importer's (full2/), after checking the physics data is the same."""
import sys
import numpy as np
sys.path.insert(0, "/tmp/cl")
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import dbg
import pbread
m = sys.argv[1]
runs = sys.argv[2:] or ["W60"]
a = pbread.load(f"/tmp/cl/full/{m}.pb")["springs"]
b = pbread.load(f"/tmp/cl/full2/{m}.pb")["springs"]
same = all(np.allclose(np.atleast_1d(x[k]), np.atleast_1d(y[k])) for x, y in zip(a["joints"], b["joints"]) for k in x)
same &= a["chains"] == b["chains"] and a["links"] == b["links"] and len(a["colliders"]) == len(b["colliders"])
same &= all(np.allclose(x["head"], y["head"]) and abs(x["radius"] - y["radius"]) < 1e-9 for x, y in zip(a["body"], b["body"]))
print(m, "physics data same:", same, "body", len(a["body"]), "->", len(b["body"]),
      "pushed", int((a["push_share"] > 0).sum()), "->", int((b["push_share"] > 0).sum()))
for run in runs:
    mode = "sit" if run == "SIT" else "walk"
    for tag, d in (("old", "full"), ("new", "full2")):
        st = dbg.main(f"/tmp/cl/{d}/{m}.pb", f"/tmp/cl/dbg/{m}.{run}", mode)
        print(" ", run, tag, dbg.windows_of(st, mode), flush=True)
