#!/bin/bash
# npr-check.sh <modeldata.bin...>: endfield_npr CacheCheck (map cache miss/hit timings, BC7 vs RGBA8) with /tmp/lt/nprcls
# over the YSM worktree classes (/tmp/lt/cls + build/classes); run npr-jc.sh first.
set -euo pipefail
D=$HOME/ysm/npr/mcdev
H=$HOME/ysm/ysm-merge-hm
G=$HOME/.gradle/caches/modules-2/files-2.1/org.lwjgl
NAT="$G/lwjgl/3.3.1/1de885aba434f934201b99f2f1afb142036ac189/lwjgl-3.3.1-natives-linux.jar:$G/lwjgl-stb/3.3.1/3ee7aec8686e52867677110415566a5342a80230/lwjgl-stb-3.3.1-natives-linux.jar:$G/lwjgl-jemalloc/3.3.1/33dbb017b6ed6b25f993ad9d56741a49e7937718/lwjgl-jemalloc-3.3.1-natives-linux.jar"
CP="${NPRCLS:-/tmp/lt/nprcls}:/tmp/lt/cls:$H/build/classes/java/main:$H/build/resources/main:$D/forge-client-moj.jar:$D/client-moj.jar:$(ls $D/libs/*.jar | grep -v '/ysm-' | tr '\n' ':')$(ls $H/libs/*.jar | tr '\n' ':')$NAT"
mkdir -p /tmp/lt/nprcache /tmp/lt/run
cd /tmp/lt/run
YSM_NATIVE_PATH=${YSM_NATIVE_PATH:-/tmp/lt/libysm.so} HEAVY_MEM=3000M ~/ysm/bin/heavy.sh ~/ysm/jdk/jdk-21.0.13.1+2/bin/java -Xmx2g \
  -cp "$CP" com.ysmnpr.endfield.CacheCheck /tmp/lt/nprcache "$@"
