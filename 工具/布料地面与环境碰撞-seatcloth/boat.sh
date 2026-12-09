#!/bin/bash
# boat.sh <pb> <work dir> [runs...]: ReplayClothMetrics runs of one dump with the test binary $YSM_TEST (default the
# build dir's), poses of the main-rate run through a FIFO into jit.py (sit windows S1 4.35-5.35 s, S2 8.35-9.35 s).
#   B0: seated in the boat (YSM_SPRING_REPLAY_BOAT=0.125, hips 0.125 above the seat), no floor (as before)
#   B1: the same with the seated floor (YSM_SPRING_REPLAY_FLOOR=1)
#   W60 / SIT / IDLE: the jitter set's walk, chair-sit (1.4 rad) and idle runs, no floor (hash check old vs new)
set -u
pb="$1"; work="$2"; shift 2
mkdir -p "$work"
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
run() {  # run <tag> <jit mode> <env...>
    local tag="$1" mode="$2"; shift 2
    local fifo="$work/$tag.fifo"
    rm -f "$fifo"; mkfifo "$fifo"
    timeout 900 python3 /tmp/cj/jit.py "$pb" "$fifo" "$mode" "$work/$tag.json" 2> "$work/$tag.jit.err" &
    local reader=$!
    env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 900 "$T" \
        --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$work/$tag.log"
    kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
    wait $reader
    rm -f "$fifo"
}
for r in ${@:-B0 B1 W60 SIT IDLE}; do
    case $r in
        B0) run B0 sit YSM_SPRING_REPLAY_BOAT=0.125 ;;
        B1) run B1 sit YSM_SPRING_REPLAY_BOAT=0.125 YSM_SPRING_REPLAY_FLOOR=1 ;;
        W60) run W60 walk ;;
        SIT) run SIT sit YSM_SPRING_REPLAY_SIT=1.4 ;;
        IDLE) run IDLE sit YSM_SPRING_REPLAY_SIT=0.0001 ;;
    esac
done
touch "$work/done"
