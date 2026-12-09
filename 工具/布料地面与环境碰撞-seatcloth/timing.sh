#!/bin/bash
# timing.sh <test binary> <out>: extraction / island P50 (ms) of the 60 fps run, environment not passed vs passed,
# 5 alternating repeats per scene, aglina and pelica. Scenes: far (standing, ground passed, a wall 3 blocks away:
# nothing near the cloth), wall (standing, a wall 0.25 behind), prone (lying on the ground), boat (seat floor).
T=$1; out=$2; : > $out
for m in aglina pelica; do
  for scene in far wall prone boat; do
    case $scene in
      far) args="YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_WALL=3" ;;
      wall) args="YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_WALL=0.25" ;;
      prone) args="YSM_SPRING_REPLAY_PRONE=1" ;;
      boat) args="YSM_SPRING_REPLAY_BOAT=0.125" ;;
    esac
    for rep in 1 2 3 4 5; do
      for f in 0 1; do
        line=$(env $args YSM_SPRING_REPLAY_FLOOR=$f YSM_SPRING_REPLAY_MAIN_ONLY=1 YSM_SPRING_REPLAY_MODEL=/tmp/sc/pb/$m.pb \
          $T --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -o "extraction P50 [0-9.]* ms P95 [0-9.]* ms; island P50 [0-9.]* ms")
        echo "$m $scene $f $line" >> $out
      done
    done
  done
done
python3 - "$out" <<'PY'
import re, sys, statistics as st
rows = {}
for line in open(sys.argv[1]):
    p = line.split()
    if len(p) < 4: continue
    m, scene, f = p[0], p[1], p[2]
    e = re.search(r"extraction P50 ([0-9.]+)", line); i = re.search(r"island P50 ([0-9.]+)", line)
    if e and i: rows.setdefault((m, scene, f), []).append((float(e.group(1)), float(i.group(1))))
for (m, scene) in sorted({(k[0], k[1]) for k in rows}):
    a = rows.get((m, scene, "0"), []); b = rows.get((m, scene, "1"), [])
    if not a or not b: continue
    ea, eb = st.median(x for x, _ in a), st.median(x for x, _ in b)
    ia, ib = st.median(y for _, y in a), st.median(y for _, y in b)
    print(f"{m:7s} {scene:6s} extraction {ea*1e6:8.0f} -> {eb*1e6:8.0f} ns ({(eb/ea-1)*100:+5.1f}%)  island {ia*1e6:8.0f} -> {ib*1e6:8.0f} ns ({(ib/ia-1)*100:+5.1f}%)")
PY
