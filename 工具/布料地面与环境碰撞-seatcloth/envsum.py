"""envsum.py <dir>: per model and scene, before (0) / after (1): the 60 fps environment line and the rest jitter."""
import json, os, re, sys
d = sys.argv[1]
for m in sorted(os.listdir(d)):
    for s in "BPSL":
        for v in "01":
            p = f"{d}/{m}/{s}{v}.log"
            if not os.path.exists(p):
                continue
            lines = [l for l in open(p, errors="replace").read().splitlines() if l.startswith("  environment")]
            env = lines[1] if len(lines) > 1 else (lines[0] if lines else "-")
            env = re.sub(r"^  environment \((passed|not passed)\): ", "", env)
            jit = "-"
            jp = f"{d}/{m}/{s}{v}.json"
            if os.path.exists(jp):
                r = json.load(open(jp))
                parts = []
                for w in ("S1", "S2"):
                    t = r["windows"].get(w, {}).get("top", [])[:1]
                    if t:
                        parts.append(f"{w} {t[0]['vrms']:.3f} ({t[0]['joint'][:24]}, osc {t[0]['osc']:.1f})")
                jit = "; ".join(parts)
            print(f"{m[:10]:10s} {s}{v}: {env}\n                rest: {jit}")
