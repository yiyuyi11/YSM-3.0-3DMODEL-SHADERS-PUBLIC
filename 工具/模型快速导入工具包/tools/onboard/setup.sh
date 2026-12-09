#!/bin/bash
# setup.sh: checks the prerequisites and compiles the two Java probes (GenCheck, LocoDump) against $YSM_JAR.
# Run once per YSM jar. Exit code 0 = ready.
set -u
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"
TOOLS="$ONBOARD_DIR/.."
fail=0
check() { if eval "$2" >/dev/null 2>&1; then echo "ok    $1"; else echo "MISS  $1 ($3)"; fail=1; fi; }
check "java 17+" "java -version 2>&1 | grep -Eq 'version \"(1[7-9]|2[0-9])'" "install a JDK 17 or newer"
check "javac" "command -v javac" "install a JDK"
check "python3 numpy pillow" "python3 -c 'import numpy, PIL'" "pip install numpy pillow"
check "gcc (offline renderer)" "command -v gcc" "install gcc"
check "rclone (R2 downloads)" "command -v rclone" "only needed for --r2"
check "YSM jar" "test -f '$YSM_JAR'" "set YSM_JAR"
check "Minecraft libraries" "test -n '$CP'" "set MC_LIBS"
check "YSM native" "test -f '$YSM_NATIVE_PATH'" "set YSM_NATIVE_PATH"
if [ ! -x "$SEVENZ" ]; then
  echo "fetching 7-Zip 25.01 to $SEVENZ"
  mkdir -p "$(dirname "$SEVENZ")"
  curl -sSL -o /tmp/7z.tar.xz https://www.7-zip.org/a/7z2501-linux-x64.tar.xz \
    && tar -xf /tmp/7z.tar.xz -C "$(dirname "$SEVENZ")" 7zz && rm -f /tmp/7z.tar.xz
fi
check "7-Zip with RAR5" "'$SEVENZ' i | grep -q Rar5" "download 7zz from https://www.7-zip.org/download.html"
javac --release 17 -nowarn -encoding UTF-8 -d "$ONBOARD_BUILD" -cp "$YSM_JAR:$CP" \
  "$TOOLS/ysmgen/src/com/elfmcys/ysm/format/parser/GenCheck.java" \
  "$TOOLS/loco/java/sim/com/elfmcys/ysm/format/parser/LocoDump.java" \
  "$TOOLS/wincheck/StartupProbe.java" 2>&1 | grep -v '^Note:'
ls "$ONBOARD_BUILD/com/elfmcys/ysm/format/parser/"{GenCheck,LocoDump}.class "$ONBOARD_BUILD/StartupProbe.class" \
  >/dev/null || { echo "compile failed"; exit 1; }
md5sum "$YSM_JAR" | cut -c1-32 > "$ONBOARD_BUILD/jar.md5"
echo "ready: probes built against $YSM_JAR ($(cat "$ONBOARD_BUILD/jar.md5"))"
