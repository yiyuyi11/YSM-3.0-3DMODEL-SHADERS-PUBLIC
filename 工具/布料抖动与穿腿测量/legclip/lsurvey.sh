#!/bin/bash
# lsurvey.sh <tag> [models...]: lrun.sh on every full dump into /tmp/cl/s/<tag>/<model>; env passes through.
tag="$1"; shift
models="$@"
[ -z "$models" ] && models=$(cd /tmp/cl/full && ls *.pb | sed 's/\.pb$//')
for m in $models; do
    w=/tmp/cl/s/$tag/$m
    [ -e "$w/done" ] && continue
    HEAVY_MEM=${HEAVY_MEM:-2500M} ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh /tmp/cl/full/$m.pb "$w"
    echo "$tag $m done"
done
