#!/bin/bash
# koall.sh <folder>:<tag>:<modes> ...: per model one dump, then the standard knock-out set (koset.sh) in each mode
# (idle = 9 s standing, w60 = the walk/run/jump script at 60 fps, sit = seated 1.4 rad), then the dump deleted.
set -u
for spec in "$@"; do
    IFS=':' read -r folder tag modes <<< "$spec"
    pb=/tmp/cj/pb/$tag.pb
    bash /tmp/cj/dump.sh "$folder" "$pb" > /dev/null 2>&1
    [ -s "$pb" ] || { echo "dump failed $folder"; continue; }
    for mode in ${modes//,/ }; do
        case $mode in
            idle) bash /tmp/cj/koset.sh "$folder" "$tag-idle" sit "YSM_SPRING_REPLAY_SIT=0.0001" "$pb" ;;
            sit) bash /tmp/cj/koset.sh "$folder" "$tag-sit" sit "YSM_SPRING_REPLAY_SIT=1.4" "$pb" ;;
            w60) bash /tmp/cj/koset.sh "$folder" "$tag-w60" walk - "$pb" ;;
            w144) bash /tmp/cj/koset.sh "$folder" "$tag-w144" walk "YSM_SPRING_REPLAY_RATE=144" "$pb" ;;
        esac
    done
    rm -f "$pb" "$pb.gen"
done
