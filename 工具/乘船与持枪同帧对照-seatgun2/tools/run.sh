#!/bin/bash
# run.sh <mode> <arg> <out> [tag]   (SeatGunProbe with the m18 port jar)
set -euo pipefail
cd /tmp/sg2
export YSM_NATIVE_PATH=/tmp/sg2/libysm.so
J=~/ysm/jdk/jdk-21.0.13.1+2/bin/java
mkdir -p "$3"
HEAVY_MEM=${HEAVY_MEM:-2500M} ~/ysm/bin/heavy.sh $J -Xmx1800m -Djava.awt.headless=true -cp "${PRE:+$PRE:}cls:$(cat cp.txt)" \
    com.elfmcys.ysm.format.parser.SeatGunProbe "$@" > "$3/${4:-$1}.log" 2>&1
echo "done $3 ${4:-$1}"
