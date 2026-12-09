#!/bin/bash
# prof.sh <tag> <mode: none|wall|cpu> <class dir prefix or -> <model names...>: one JVM, models in order, under heavy.sh.
set -u
tag=$1; mode=$2; pre=$3; shift 3
J=~/ysm/jdk/jdk-21.0.13.1+2/bin/java
AP=/tmp/lt/async-profiler-3.0-linux-x64/lib/libasyncProfiler.so
agent=""
case $mode in
  wall) agent="-agentpath:$AP=start,event=wall,interval=5ms,threads,collapsed,file=/tmp/lt/run/$tag.wall.txt" ;;
  cpu) agent="-agentpath:$AP=start,event=ctimer,interval=5ms,threads,collapsed,file=/tmp/lt/run/$tag.cpu.txt" ;;
esac
cp=/tmp/lt/h:$(cat /tmp/lt/cp.txt)
[ "$pre" != - ] && cp="$pre:$cp"
models=()
for m in "$@"; do models+=("/tmp/lt/m/$m"); done
cd /tmp/lt/run
export YSM_NATIVE_PATH=${YSM_NATIVE_PATH:-/tmp/lt/libysm.so}
HEAVY_MEM=${HEAVY_MEM:-3600M} ~/ysm/bin/heavy.sh /usr/bin/time -f "TIME wall %e s user %U s sys %S s maxrss %M KB" \
  $J -Xmx${XMX:-2600m} ${JOPTS:-} $agent -cp "$cp" com.elfmcys.ysm.format.parser.LoadTimeProfile /tmp/lt/run/out ${REPEAT:+-repeat $REPEAT} "${models[@]}" \
  > /tmp/lt/run/$tag.log 2>&1
grep -E '^LTP|^TIME|Exception|Error' /tmp/lt/run/$tag.log | head -20
