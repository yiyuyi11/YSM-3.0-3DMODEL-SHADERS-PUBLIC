#!/bin/bash
# measure.sh <tag> <pb dir> model...: leg replays (lrun.sh: W60 SIT IDLE -> /tmp/efc/s/<tag>/leg/<model>) and jitter
# replays (runs.sh: W60 W65 W144 SIT IDLE -> /tmp/efc/s/<tag>/jit/<model>) of each dump, one heavy job at a time.
tag="$1"; pbdir="$2"; shift 2
for m in "$@"; do
  pb="$pbdir/$m.pb"
  [ -s "$pb" ] || { echo "$tag $m: no pb"; continue; }
  [ -e "/tmp/efc/s/$tag/leg/$m/done" ] || RUNS="W60 SIT IDLE" HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh "$pb" "/tmp/efc/s/$tag/leg/$m"
  [ -e "/tmp/efc/s/$tag/jit/$m/done" ] || HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cj/runs.sh "$pb" "/tmp/efc/s/$tag/jit/$m"
  echo "$tag $m done $(date +%T)"
done
echo "MEASURE $tag DONE"
