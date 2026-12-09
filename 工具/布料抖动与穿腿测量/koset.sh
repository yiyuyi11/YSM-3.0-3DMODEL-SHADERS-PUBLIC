#!/bin/bash
# koset.sh <package folder> <tag> <jit mode> <replay env or -> [kept pb]: dump the model (unless a pb is given), then the
# standard knock-outs (ko.sh): base, no cloth pairs, no lateral links, no colliders on non-body bones (MMD bodies on
# simulated hair/skirt/ribbon bones), no leg colliders, no backstops, island off (cloth_group 0 everywhere), no colliders.
set -u
folder="$1"; tag="$2"; mode="$3"; renv="$4"; pb="${5:-}"
if [ -z "$pb" ]; then
    pb=/tmp/cj/pb/$tag.pb
    bash /tmp/cj/dump.sh "$folder" "$pb" > /dev/null
    own=1
fi
HEAVY_MEM=1500M ~/ysm/bin/heavy.sh /tmp/cj/ko.sh "$pb" "$tag" "$mode" "$renv" \
    "base;nopairs;nolinks;nocoll:.:^(?!.*Leg$|.*Thigh|.*Calf|DownBody|UpBody|AllBody|上半身|下半身|Hips|Spine|Chest|Neck|Head|.*Arm|.*Hand|Bip001|肩|腕|足|ひざ).*$;nocoll:.:(Leg|足|ひざ|Thigh|Calf)$;nobackstop:.;group:.:0;nocoll:."
[ -n "${own:-}" ] && rm -f "$pb" "$pb.gen"
