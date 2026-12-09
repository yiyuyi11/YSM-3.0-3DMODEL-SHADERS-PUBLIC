#!/usr/bin/env bash
# Loco harness: walk / run starts and stops on YSM's real main controller, offline (no Minecraft).
#
#   tools/loco/run.sh [work dir (default /tmp/loco)] [models (default "pelica chen aglina")]
#
# 1. compiles mod/src (patched controller, LocoPlayback, LocoStateMachine, LocoDriver, the importer) and the harness
#    (tools/loco/java: LocoDump, LocoSim, stub overlay) against the v18 jar and the Minecraft libraries;
# 2. imports each model with this branch's importer (LocoDump: main animation JSON, skeleton, mesh) and bakes its
#    Molang key values for empty hands (numeric.py);
# 3. runs every LocoSim scenario four ways: rev28 (v18's own controller, REV 28 clip choice), tacpass (the patched
#    controller with the main set's starts and stops, TACZ's main channel passed through as in REVISION 29 to 33), loco
#    (also the gun set and the sprint hold following the legs), and loco with the model's loco:* and tac:loco:* clips
#    removed (loco_transitions=false); with a gun the hold_mainhand controller runs too (tac:hold / tac:run:<class>);
# 4. metrics.py: pose-equality (rev28 vs loco on the eq_* scenarios, tacpass vs loco on every scenario without a gun,
#    rev28 / tacpass vs loco without loco clips), planted-foot world slide and per-frame joint rotation jumps before /
#    after, the gun sprint's leg / arm phase error, contact sheets (side + front; the gun drawn in the right hand) into
#    $SHOTS (default ~/ysm/handoff/loco/shots), metrics into $WORK/metrics.json and metrics.md.
#
# Environment: V18 (YSM v18 jar), LIBS (Minecraft libraries dir), YSM_NATIVE_PATH (Linux libysm.so),
# MODELS_DIR (dir/<name>/<name>.vrm), LOCO_RESOURCE (endfield_locomotion.json with "transitions"), TACZ_SOLDIER (the
# gun clips' resource, tacz_soldier.json), FPBENCH_TACZ_JAR (TACZ jar for the gun models in the sheets), SHOTS,
# IMPORTER_SRC (mod/src whose importer generates the clips; default this checkout's, e.g. another branch's to test
# its clips on this runtime). Imports are cached in $WORK/models: delete a model's dir to import it again.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
work=${1:-/tmp/loco}
models=${2:-pelica chen aglina}
V18=${V18:-$HOME/ysm/pelica-full/06-YSM模组/mods/ysm-v18-win.jar}
LIBS=${LIBS:-$HOME/mc/client/libraries}
export YSM_NATIVE_PATH=${YSM_NATIVE_PATH:-$HOME/ysm/handoff/springtune/out/libysm-lod-linux.so}
MODELS_DIR=${MODELS_DIR:-$HOME/ysm/efdata/models-v14}
LOCO_RESOURCE=${LOCO_RESOURCE:-/tmp/lt/cls1/com/elfmcys/ysm/format/parser/endfield_locomotion.json}
TACZ_SOLDIER=${TACZ_SOLDIER:-/tmp/TacAnim/tacz_soldier.json}
export TACZ_SOLDIER
SHOTS=${SHOTS:-$HOME/ysm/handoff/loco/shots}
mkdir -p "$work"
cp="$V18:$(find "$LIBS" -name '*.jar' | tr '\n' ':')"

rm -rf "$work/cls" "$work/hcls" "$work/icls"
javac --release 17 -nowarn -encoding UTF-8 -d "$work/cls" -cp "$cp" $(find "$repo/mod/src" -name '*.java')
cp "$LOCO_RESOURCE" "$work/cls/com/elfmcys/ysm/format/parser/endfield_locomotion.json"
[ -f "$TACZ_SOLDIER" ] && cp "$TACZ_SOLDIER" "$work/cls/com/elfmcys/ysm/format/parser/tacz_soldier.json"
importer="$work/cls"
if [ -n "${IMPORTER_SRC:-}" ]; then
    importer="$work/icls"
    javac --release 17 -nowarn -encoding UTF-8 -d "$importer" -cp "$cp" $(find "$IMPORTER_SRC" -name '*.java')
    cp "$LOCO_RESOURCE" "$importer/com/elfmcys/ysm/format/parser/endfield_locomotion.json"
    [ -f "$TACZ_SOLDIER" ] && cp "$TACZ_SOLDIER" "$importer/com/elfmcys/ysm/format/parser/tacz_soldier.json"
fi
# The evaluation stub alone first: javac would otherwise take v18's inner-class flags from the controllers' class files.
javac --release 17 -nowarn -encoding UTF-8 -d "$work/hcls" -cp "$cp" \
    "$here/java/stubs/com/elfmcys/ysm/expression/aot/EntityExpressionRuntime.java"
javac --release 17 -nowarn -encoding UTF-8 -d "$work/hcls" -cp "$work/hcls:$work/cls:$cp" \
    "$here/java/stubs/com/elfmcys/ysm/client/entity/AnimatableEntity.java" \
    "$here/java/stubs/com/elfmcys/ysm/geckolib3/core/event/predicate/AnimationEvent.java" \
    "$here/java/sim/loco/LocoSim.java" "$here/java/sim/com/elfmcys/ysm/format/parser/LocoDump.java"

for m in $models; do
    if [ ! -f "$work/models/$m/model.json" ]; then
        java -Xmx2g -cp "$work/hcls:$importer:$cp" com.elfmcys.ysm.format.parser.LocoDump \
            "$MODELS_DIR/$m/$m.vrm" "$work/models/$m" | grep -v '^\['
    fi
    python3 "$here/numeric.py" "$work/models/$m/main.json" "$work/models/$m/main.num.json"
    mkdir -p "$work/runs/$m"
    # rev28: v18's own controller first on the classpath (this branch's classes behind it only resolve the harness's
    # references to the loco classes, which this mode never runs)
    java -cp "$work/hcls:$cp:$work/cls" loco.LocoSim rev28 "$work/models/$m" "$work/runs/$m"
    java -cp "$work/hcls:$work/cls:$cp" loco.LocoSim tacpass "$work/models/$m" "$work/runs/$m"
    java -cp "$work/hcls:$work/cls:$cp" loco.LocoSim loco "$work/models/$m" "$work/runs/$m"
    java -cp "$work/hcls:$work/cls:$cp" loco.LocoSim loco "$work/models/$m" "$work/runs/$m" --no-loco
    # The gun sprint without the hold clip following the legs, for the phase error it corrects.
    java -cp "$work/hcls:$work/cls:$cp" loco.LocoSim nofollow "$work/models/$m" "$work/runs/$m" gun_run_stop_rifle \
        gun_run_restart_rifle gun_run_stop_pistol gun_run_restart_pistol
done
python3 "$here/metrics.py" "$work" "$SHOTS" $models
