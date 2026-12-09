"""final.py model...: per model before / after1 (game colliders) / after2 (+ fitted leg colliders): leg windows
(% frames > 1 cm deeper than rest, deepest cm), jitter (restless / severe joints summed over the 5 conditions), the
chosen variant and whether it ships (not worse than before: no leg window worse by > 5 points of frames or > 0.5 cm,
no more severe joints, no more restless joints standing still or seated; the swing 1-1.5 s after a landing is
Magica's look and only reported)."""
import json, os, re, subprocess, sys
W = (("W60", "walk"), ("W60", "run"), ("SIT", "held"), ("IDLE", "held"))
def legs(tag, m):
    out = []
    for run, w in W:
        p = f"/tmp/efc/s/{tag}/leg/{m}/{run}.leg.json"
        if not os.path.exists(p):
            return None
        x = json.load(open(p))["windows"][w]["sim"]
        out.append((x["pct"][1], max(x["deepest_cm"], 0.0)))
    return out
def jitter(tag, m):
    if not os.path.exists(f"/tmp/efc/s/{tag}/jit/{m}/done"):
        return None
    r = subprocess.run(["python3", "/tmp/cj/cmp.py", "/tmp/efc/s/before/jit", f"/tmp/efc/s/{tag}/jit", "--models", m],
                       capture_output=True, text=True).stdout
    rb = rn = sb = sn = 0
    qb = qn = 0.0
    rest = 0
    for line in r.splitlines():
        g = re.match(r"(\S+) (\S+) \| (\d+) -> (\d+) \| (\d+) -> (\d+) \| ([\d.]+) -> ([\d.]+)", line)
        if g:
            a, b, c, d = map(int, g.groups()[2:6]); rb += a; rn += b; sb += c; sn += d
            qb += float(g.group(7)); qn += float(g.group(8))
            if g.group(2) == "S2":
                rest += b - a
    return rb, rn, sb, sn, qb, qn, rest
def worse(base, new):
    return any(n[0] > b[0] + 5 or n[1] > b[1] + 0.5 for b, n in zip(base, new))
def score(v):
    return sum(p + 15 * d for p, d in v)
def fmt(v):
    return " / ".join(f"{p:.0f}% {d:.1f}" for p, d in v) if v else "-"
ship, rows = {}, []
print("| model | before (walk / run / seated / idle) | after1 | after2 | jitter restless / severe / rms sum m/s (before -> chosen) | choice |")
print("|---|---|---|---|---|---|")
for m in sys.argv[1:]:
    b, a1, a2 = legs("before", m), legs("after1", m), legs("after2", m)
    if not b or not (a1 or a2):
        print(f"| {m} | {fmt(b)} | {fmt(a1)} | {fmt(a2)} | - | incomplete |"); continue
    cands = [(score(v), t, v) for t, v in (("after1", a1), ("after2", a2)) if v]
    _, tag, v = min(cands)
    j = jitter(tag, m)
    bad = worse(b, v) or (j is not None and (j[3] > j[2] or j[6] > 0))
    choice = "exclude (worse)" if bad else (tag + (" fit_legs" if tag == "after2" else ""))
    if not bad:
        ship[m] = tag == "after2"
    js = f"{j[0]}->{j[1]} / {j[2]}->{j[3]} / {j[4]:.2f}->{j[5]:.2f}" if j else "-"
    print(f"| {m} | {fmt(b)} | {fmt(a1)} | {fmt(a2)} | {js} | {choice} |")
json.dump(ship, open("/tmp/efc/ship.json", "w"), indent=1)
print("ship:", ship)
