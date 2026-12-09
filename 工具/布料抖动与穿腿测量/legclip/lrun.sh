#!/bin/bash
# lrun.sh <full pb> <work dir>: ReplayClothMetrics runs (RUNS, default W60 SIT IDLE) on a full dump, poses through a FIFO
# into legsurf.py. YSM_TEST picks the test binary; YSM_SPRING_FIX etc. pass through. Run under heavy.sh.
set -u
pb="$1"; work="$2"
mkdir -p "$work"
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
run() {
    local tag="$1" mode="$2"; shift 2
    local fifo="$work/$tag.fifo"
    rm -f "$fifo"; mkfifo "$fifo"
    timeout 1200 python3 /tmp/cl/legsurf.py "$pb" "$fifo" "$mode" "$work/$tag.leg.json" 2> "$work/$tag.leg.err" &
    local reader=$!
    env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 1200 "$T" \
        --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$work/$tag.log"
    kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
    wait $reader
    rm -f "$fifo"
}
for r in ${RUNS:-W60 SIT}; do
    case $r in
        W60) run W60 walk ;;
        W65) run W65 walk YSM_SPRING_REPLAY_RATE=65 YSM_SPRING_REPLAY_RATE_SPREAD=5 ;;
        SIT) run SIT sit YSM_SPRING_REPLAY_SIT=1.4 ;;
        IDLE) run IDLE sit YSM_SPRING_REPLAY_SIT=0.0001 ;;
    esac
done
touch "$work/done"
