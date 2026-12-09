"""stats.py: the section-1 counts from /tmp/cj/table.json: models settled everywhere, restless standing still (IDLE S2),
after the landing at 60 fps (W60 R2), only at 65+-5 / 144 fps, seated (SIT S2), severe (>= 0.5 m/s), per solver."""
import json
from collections import Counter

rows = json.load(open("/tmp/cj/table.json"))


def top(row, run, w):
    r = (row.get(run) or {}).get(w)
    return r["top"][0] if r and r["top"] else 0.0


n = len(rows)
idle = [r for r in rows if top(r, "IDLE", "S2") > 0.02]
w60 = [r for r in rows if top(r, "W60", "R2") > 0.02]
fps = [r for r in rows if top(r, "IDLE", "S2") <= 0.02 and top(r, "W60", "R2") <= 0.02 and
       max(top(r, "W65", "R2"), top(r, "W144", "R2")) > 0.02]
sit = [r for r in rows if top(r, "SIT", "S2") > 0.02]
anyr = [r for r in rows if max(top(r, x, y) for x, y in (("W60", "R2"), ("W65", "R2"), ("W144", "R2"), ("IDLE", "S2"),
                                                          ("SIT", "S2"))) > 0.02]
severe = [r for r in rows if max(top(r, x, y) for x, y in (("W60", "R2"), ("W65", "R2"), ("W144", "R2"), ("IDLE", "S2"),
                                                            ("SIT", "S2"))) >= 0.5]
print(f"models {n}; restless anywhere {len(anyr)}; severe {len(severe)}; standing still {len(idle)}; after landing 60 fps "
      f"{len(w60)}; only at 65/144 fps {len(fps)}; seated {len(sit)}")
print("by solver (restless/total):", {s: f"{sum(1 for r in anyr if r['solver'] == s)}/{c}"
                                      for s, c in Counter(r["solver"] for r in rows).items()})
print("severe:", sorted((r["model"][:20], round(max(top(r, x, y) for x, y in (("W60", "R2"), ("W65", "R2"), ("W144", "R2"),
                                                                             ("IDLE", "S2"), ("SIT", "S2"))), 2))
                        for r in severe))
