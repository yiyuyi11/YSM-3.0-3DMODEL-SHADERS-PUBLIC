#!/bin/bash
# jit.sh <tag> <pb dir> model...: the five jitter replays (/tmp/cj/runs.sh: W60 W65 W144 SIT IDLE, poses into jit.py),
# main-rate run only, into /tmp/hc/j/<tag>/<model>; one heavy.sh lock per model; resumable.
tag="$1"; pbdir="$2"; shift 2
for m in "$@"; do
  [ -e "/tmp/hc/j/$tag/$m/done" ] && continue
  YSM_SPRING_REPLAY_MAIN_ONLY=1 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cj/runs.sh "$pbdir/$m.pb" "/tmp/hc/j/$tag/$m"
  echo "$tag $m $(date +%T)"
done
