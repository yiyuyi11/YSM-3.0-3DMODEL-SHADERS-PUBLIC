#!/bin/bash
# runs.sh <pb> <work dir>: the five ReplayClothMetrics runs of one.sh (W60, W65 +-5 fps uneven, W144, SIT 1.4 rad,
# IDLE) on a kept dump, poses through a FIFO into jit.py. YSM_TEST picks the test binary; the environment (e.g.
# YSM_SPRING_FIX) passes through. Run under heavy.sh (one lock for the model).
set -u
pb="$1"; work="$2"
mkdir -p "$work"
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
: > "$work/time.txt"
run() {  # run <tag> <jit mode> <env...>
    local tag="$1" mode="$2"; shift 2
    local fifo="$work/$tag.fifo"
    rm -f "$fifo"; mkfifo "$fifo"
    timeout 900 python3 /tmp/cj/jit.py "$pb" "$fifo" "$mode" "$work/$tag.json" 2> "$work/$tag.jit.err" &
    local reader=$!
    local t0=$(date +%s)
    env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 900 "$T" \
        --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$work/$tag.log"
    kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
    wait $reader
    rm -f "$fifo"
    echo "$tag $(( $(date +%s) - t0 )) s" >> "$work/time.txt"
}
for r in ${RUNS:-W60 W65 W144 SIT IDLE}; do
    case $r in
        W60) run W60 walk ;;
        W65) run W65 walk YSM_SPRING_REPLAY_RATE=65 YSM_SPRING_REPLAY_RATE_SPREAD=5 ;;
        W144) run W144 walk YSM_SPRING_REPLAY_RATE=144 ;;
        SIT) run SIT sit YSM_SPRING_REPLAY_SIT=1.4 ;;
        IDLE) run IDLE sit YSM_SPRING_REPLAY_SIT=0.0001 ;;
    esac
done
touch "$work/done"
