#!/bin/bash
# probe.sh <models dir> <model>: YSM's model system (StartupProbe: catalog scan, source capture, conversion, cache,
# two rounds) on one folder, with the current hm build classes (cp.txt) and EXTRA_CP (e.g. a resource dir) first.
set -u
src="$1"; m="$2"; scratch=/tmp/efnew/sp.$m
rm -rf "$scratch"; mkdir -p "$scratch"
CP="/tmp/efnew/probes:${EXTRA_CP:+$EXTRA_CP:}$(cat /tmp/cj/cp.txt):$HOME/ysm/refs/v20fix/ysm_motion_defaults-r3.zip"
export YSM_NATIVE_PATH=${YSM_NATIVE_PATH:-$HOME/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so}
cd "$scratch" && HEAVY_MEM=2500M ~/ysm/bin/heavy.sh timeout 1200 ~/ysm/jdk/jdk-21.0.13.1+2/bin/java -Xmx1800m \
    -Djava.awt.headless=true -cp "$CP" StartupProbe "$YSM_NATIVE_PATH" \
    ~/ysm/handoff/humanmega/out/ysm-humanmega-pelica80-r21.jar "$scratch" "$src" "$m" > /tmp/efnew/chk/$m.probe.log 2>&1
echo "exit $?"
grep -E '^round|Exception|Model source failed' /tmp/efnew/chk/$m.probe.log | cut -c1-300 | head -20
grep -c -i 'endfield_npr' -r "$scratch" 2>/dev/null | awk -F: '{s+=$2} END {print "npr mentions in cache:", s}'
du -sh "$scratch"
cd /tmp && rm -rf "$scratch"
