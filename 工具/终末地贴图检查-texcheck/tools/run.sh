#!/bin/bash
# run.sh <model.vrm> <outdir>
set -u
cd /tmp/claude-1000/tc
export YSM_NATIVE_PATH=$HOME/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so
HEAVY_MEM=2500M ~/ysm/bin/heavy.sh ~/ysm/jdk/jdk-21.0.13.1+2/bin/java -Xmx1900m -Djava.awt.headless=true \
  -Dorg.lwjgl.system.allocator=system -cp "probe:$(cat cp-tex.txt)" com.elfmcys.ysm.format.parser.TexDump "$1" "$2"
