#!/bin/bash
# one.sh <model file> <work dir>: GenGeoDump with the package humanoid.json beside the model, then ReplayClothMetrics
# runs (poses streamed through a FIFO into jit.py, never on disk): W60, W65 (+-5 fps uneven), W144, SIT (1.4 rad),
# IDLE (standing still 9.35 s). Logs and JSON in the work dir. Run under heavy.sh (one lock for the whole model).
set -u
model="$1"; work="$2"
mkdir -p "$work"
J=~/ysm/jdk/jdk-21.0.13.1+2/bin
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
export YSM_NATIVE_PATH=~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so
pb="$work/model.pb"
start=$(date +%s)
timeout 900 $J/java -Xmx2g -Dysm.cloth.debug=true -cp /tmp/cj/gd:"$(cat /tmp/cj/cp.txt)" \
    com.elfmcys.ysm.format.parser.GenGeoDump "$model" "$pb" > "$work/gen.full.log" 2>&1
grep -E 'cloth|island|spring|MMD physics|Garment|garment|ring|hip cloth|anti-clip|back_keep' "$work/gen.full.log" \
    | cut -c1-600 > "$work/gen.log"
rm -f "$work/gen.full.log"
echo "dump $(( $(date +%s) - start )) s" > "$work/time.txt"
[ -s "$pb" ] || { echo "no pb" >> "$work/time.txt"; exit 1; }
run() {  # run <tag> <jit mode> <env...>
    local tag="$1" mode="$2"; shift 2
    local fifo="$work/$tag.fifo"
    rm -f "$fifo"; mkfifo "$fifo"
    timeout 900 python3 /tmp/cj/jit.py "$pb" "$fifo" "$mode" "$work/$tag.json" 2> "$work/$tag.jit.err" &
    local reader=$!
    local t0=$(date +%s)
    env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$fifo" timeout 900 "$T" \
        --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$work/$tag.log"
    # a run that never opened the FIFO leaves the reader blocked in open(): one empty writer releases it
    kill -0 $reader 2>/dev/null && timeout 2 bash -c ": > '$fifo'" 2>/dev/null
    wait $reader
    rm -f "$fifo"
    echo "$tag $(( $(date +%s) - t0 )) s" >> "$work/time.txt"
}
run W60 walk
run W65 walk YSM_SPRING_REPLAY_RATE=65 YSM_SPRING_REPLAY_RATE_SPREAD=5
run W144 walk YSM_SPRING_REPLAY_RATE=144
run SIT sit YSM_SPRING_REPLAY_SIT=1.4
run IDLE sit YSM_SPRING_REPLAY_SIT=0.0001
[ -n "${KEEP_PB:-}" ] || rm -f "$pb"
echo "total $(( $(date +%s) - start )) s" >> "$work/time.txt"
touch "$work/done"
