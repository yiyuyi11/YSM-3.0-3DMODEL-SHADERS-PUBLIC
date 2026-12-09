#!/usr/bin/env bash
# Startup check for a YSM jar, without Minecraft:
#  0. InitAll (this machine's java): every YSM class initialized against Forge's production classes; fails on a static
#     registry duplicate (v19: two protocol messages with id 37) or a linkage error between merged code.
# Then Wine runs a Windows JDK with the jar's own ysm.dll through
#  1. StorageProbe: directory discovery (the startup SQLite probe, local and %LOCALAPPDATA% global cache) and opening
#     the cache regions twice;
#  2. StartupProbe: the model system start (storage, builtin models, a catalog scan converting <model>), twice.
# The game folder is named like the user's Chinese modpack folder. A step exiting with 9 = 0xc0000409, a native fast
# fail (v19: std::ios::noreplace under MSVC's STL).
#
# Usage: run.sh <ysm jar> <models folder> <model> [work dir]
# Environment: WJAVA (Windows java.exe, JDK 17+), MC_LIBRARIES (.minecraft/libraries), WINEPREFIX; wine64 at
# /usr/lib/wine.
set -uo pipefail
jar=$(realpath "$1") models=$(realpath "$2") model=$3 work=${4:-/tmp/wincheck}
here=$(cd "$(dirname "$0")" && pwd)
: "${WJAVA:=$HOME/ysm/nativebuild/jdk-win/jdk-17.0.21+9/bin/java.exe}" "${MC_LIBRARIES:=$HOME/mc/client/libraries}"
export WINEPREFIX=${WINEPREFIX:-$HOME/ysm/nativebuild/wineprefix} WINEDEBUG=-all
winpath() { echo "Z:$(echo "$1" | tr '/' '\\')"; }

rm -rf "$work" && mkdir -p "$work/classes" "$work/game"
unzip -p "$jar" META-INF/native/ysm.dll > "$work/ysm.dll"
javac -nowarn -d "$work/classes" -cp "$jar:$(find "$MC_LIBRARIES" -name '*.jar' | tr '\n' ':')" \
    "$here/InitAll.java" "$here/StorageProbe.java" "$here/StartupProbe.java" 2>&1 | grep -v '^Note:'

# Production (SRG) Minecraft and Forge first, so the jar's reobfuscated member references resolve.
srg=$(find "$MC_LIBRARIES/net/minecraft/client" -name 'client-1.20.1-*-srg.jar' | head -1)
forge=$(find "$MC_LIBRARIES/net/minecraftforge/forge" -name 'forge-1.20.1-*-client.jar' | head -1)
universal=${forge%-client.jar}-universal.jar
(cd "$work" && java -Xmx1g -Djava.awt.headless=true -cp "$work/classes:$jar:$forge:$srg:$universal:$(find "$MC_LIBRARIES" \
    -name '*.jar' ! -name "$(basename "$srg")" ! -name "$(basename "$forge")" ! -name "$(basename "$universal")" \
    | tr '\n' ':')" InitAll "$jar" com/elfmcys/ysm/) > "$work/init.log" 2>&1
status=$?
echo "== init: exit $status"
grep -E '^(BROKEN|initialized)' "$work/init.log"
failed=$(( status != 0 ))

classpath="$(winpath "$work/classes");$(winpath "$jar")"
while IFS= read -r library; do classpath="$classpath;$(winpath "$library")"; done \
    < <(find "$MC_LIBRARIES" -name '*.jar' ! -name '*-sources.jar' | sort)
global="$WINEPREFIX/drive_c/users/$USER/AppData/Local/ysm"
rm -rf "$global"

step() {
    local name=$1; shift
    # From the work dir: YSM's log4j setup writes logs/ into the current directory.
    (cd "$work" && /usr/lib/wine/wine64 "$WJAVA" -Xmx2g -cp "$classpath" "$@") > "$work/$name.log" 2>&1
    local status=$?
    echo "== $name: exit $status"
    grep -E '^(round|game cache|paths)|Exception|Error' "$work/$name.log" | head -20
    [ $status -eq 0 ] || failed=1
}
step storage StorageProbe "$(winpath "$work/ysm.dll")" "$(winpath "$work/game")"
rm -rf "$global"
step startup StartupProbe "$(winpath "$work/ysm.dll")" "$(winpath "$jar")" "$(winpath "$work/game")" \
    "$(winpath "$models")" "$model"
exit $failed
