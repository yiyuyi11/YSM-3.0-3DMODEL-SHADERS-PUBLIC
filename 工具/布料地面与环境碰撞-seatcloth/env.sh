#!/bin/bash
# env.sh <pb> <work dir> [runs...]: environment scenes, 0 = not passed (before), 1 = passed (after):
#   B boat seat (hips 0.125 above the seat), P prone on the ground, S sitting (1.4 rad) on a slab (top 0.5) with the
#   legs over its edge, L standing still against a wall 0.25 behind the body. Poses of the main-rate run -> jit.py.
set -u
pb="$1"; work="$2"; shift 2
mkdir -p "$work"
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
run() {
    local tag="$1"; shift
    local fifo="$work/$tag.fifo"
    rm -f "$fifo"; mkfifo "$fifo"
    timeout 900 python3 /tmp/cj/jit.py "$pb" "$fifo" sit "$work/$tag.json" 2> "$work/$tag.jit.err" &
    local reader=$!
    env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 900 "$T" \
        --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$work/$tag.log"
    kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
    wait $reader
    rm -f "$fifo"
}
for r in ${@:-B0 B1 P0 P1 S0 S1 L0 L1}; do
    f=$([ "${r:1:1}" = 1 ] && echo YSM_SPRING_REPLAY_FLOOR=1 || echo YSM_SPRING_REPLAY_FLOOR=0)
    case ${r:0:1} in
        B) run $r YSM_SPRING_REPLAY_BOAT=0.125 $f ;;
        P) run $r YSM_SPRING_REPLAY_PRONE=1 $f ;;
        S) run $r YSM_SPRING_REPLAY_SIT=1.4 YSM_SPRING_REPLAY_SLAB=0.5 $f ;;
        L) run $r YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_WALL=0.25 $f ;;
    esac
done
touch "$work/done"
