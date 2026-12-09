#!/bin/bash
T=$1; out=$2; : > $out
for m in aglina pelica; do for scene in w05 w035; do
  case $scene in w05) z=0.5 ;; w035) z=0.35 ;; esac
  for rep in 1 2 3 4 5 6; do for f in 0 1; do
    line=$(YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_WALL=$z YSM_SPRING_REPLAY_FLOOR=$f YSM_SPRING_REPLAY_MAIN_ONLY=1 YSM_SPRING_REPLAY_MODEL=/tmp/sc/pb/$m.pb \
      $T --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -E -o "extraction P50 [0-9.]* ms P95 [0-9.]* ms; island P50 [0-9.]* ms|into the blocks [0-9.]*" | tr '\n' ' ')
    echo "$m $scene $f $line" >> $out
  done; done
done; done
python3 - "$out" <<'PY'
import re, sys, statistics as st
rows = {}; depth = {}
for line in open(sys.argv[1]):
    p = line.split()
    m, scene, f = p[0], p[1], p[2]
    e = re.search(r"extraction P50 ([0-9.]+)", line); i = re.search(r"island P50 ([0-9.]+)", line)
    d = re.search(r"into the blocks ([0-9.]+)", line)
    if e and i: rows.setdefault((m, scene, f), []).append((float(e.group(1)), float(i.group(1))))
    if d: depth[(m, scene, f)] = d.group(1)
for (m, scene) in sorted({(k[0], k[1]) for k in rows}):
    a = rows[(m, scene, "0")]; b = rows[(m, scene, "1")]
    ea, eb = st.median(x for x, _ in a), st.median(x for x, _ in b)
    ia, ib = st.median(y for _, y in a), st.median(y for _, y in b)
    print(f"{m:7s} {scene:5s} into blocks {depth.get((m,scene,'0'))} -> {depth.get((m,scene,'1'))}; extraction {ea*1e6:7.0f} -> {eb*1e6:7.0f} ns ({(eb/ea-1)*100:+5.1f}%), island {ia*1e6:7.0f} -> {ib*1e6:7.0f} ns ({(ib/ia-1)*100:+5.1f}%)")
PY
