#!/bin/bash
# exp.sh <pb> <tag> <jit mode walk|sit> [VAR=value ...]: one ReplayClothMetrics run of a (possibly edited) dump, poses
# through a FIFO into jit.py (JIT_JOINTS / JIT_TRACE pass through); /tmp/cj/exp/<tag>.{json,log}. Run under heavy.sh.
set -u
pb="$1"; tag="$2"; mode="$3"; shift 3
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
mkdir -p /tmp/cj/exp
fifo="/tmp/cj/exp/$tag.fifo"
rm -f "$fifo"; mkfifo "$fifo"
env "$@" timeout 900 python3 /tmp/cj/jit.py "$pb" "$fifo" "$mode" "/tmp/cj/exp/$tag.json" 2> "/tmp/cj/exp/$tag.jit.err" &
reader=$!
env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 900 "$T" \
    --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "/tmp/cj/exp/$tag.log"
kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
wait $reader
rm -f "$fifo"
