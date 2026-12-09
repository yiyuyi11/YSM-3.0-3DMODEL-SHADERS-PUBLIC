# Paths for the model onboarding toolkit; every script sources this. Override any of them in the environment.
ONBOARD_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export ONBOARD_DIR
# The YSM jar whose importer is tested (this project's pelica-motion build; the delivered jar is the same file).
export YSM_JAR="${YSM_JAR:-$HOME/ysm/ysm-merge-up/build/libs/YSM-3.0-3D-1.20.1-Forge-47.4.29.jar}"
# Minecraft's client libraries (only read for the class path; never launch Minecraft from here).
export MC_LIBS="${MC_LIBS:-$HOME/mc/client/libraries}"
# The YSM native library for this platform (Linux build of YesSteveModel-Native).
export YSM_NATIVE_PATH="${YSM_NATIVE_PATH:-$HOME/ysm/upstream/libysm-fix.so}"
# 7-Zip 23 or newer: the system p7zip 16 cannot read RAR5 ("Unsupported Method").
export SEVENZ="${SEVENZ:-$HOME/ysm/bin/7zip/7zz}"
# Memory gate for Java runs (flock + limit); falls back to running directly.
export HEAVY="${HEAVY:-$HOME/ysm/bin/heavy.sh}"
export ONBOARD_BUILD="${ONBOARD_BUILD:-$ONBOARD_DIR/build}"
CP="$(find "$MC_LIBS" -name '*.jar' ! -name '*-sources.jar' 2>/dev/null | tr '\n' ':')"
# gate <command>: runs a Java command through $HEAVY when it exists (HEAVY_MEM defaults to 3000M), else directly.
gate() { if [ -x "$HEAVY" ]; then HEAVY_MEM="${HEAVY_MEM:-3000M}" "$HEAVY" "$@"; else "$@"; fi; }
export CP
