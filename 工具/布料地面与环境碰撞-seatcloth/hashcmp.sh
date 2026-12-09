#!/bin/bash
# hashcmp.sh: W60 / SIT / IDLE replays (no floor) of the three dumps with the base (384d6448) and the final test
# binaries; every run's pose hashes must match.
set -u
for m in aglina pelica _刘莳皮肤; do
  for v in old final; do
    YSM_TEST=/tmp/sc/$v/ysm-test HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/sc/boat.sh /tmp/sc/pb/$m.pb /tmp/sc/out/$v/$m W60 SIT IDLE > /dev/null 2>&1
  done
  for r in W60 SIT IDLE; do
    a=$(grep -o "pose hash [0-9a-f]*" /tmp/sc/out/old/$m/$r.log | tr '\n' ' ')
    b=$(grep -o "pose hash [0-9a-f]*" /tmp/sc/out/final/$m/$r.log | tr '\n' ' ')
    n=$(grep -c "pose hash" /tmp/sc/out/final/$m/$r.log)
    [ -n "$a" ] && [ "$a" = "$b" ] && echo "$m $r: $n runs identical ($b)" || echo "$m $r: DIFFERENT old [$a] new [$b]"
  done
done
