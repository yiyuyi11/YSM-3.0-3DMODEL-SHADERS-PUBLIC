#!/bin/bash
# vrun.sh <tag> <pb> [runs]: lrun.sh on a variant dump into /tmp/cl/s/<tag>/seraph (env passes through)
tag="$1"; pb="$2"; name="${3:-seraph}"
w=/tmp/cl/s/$tag/$name
[ -e "$w/done" ] && exit 0
HEAVY_MEM=${HEAVY_MEM:-2500M} ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh "$pb" "$w"
echo "$tag $name done"
