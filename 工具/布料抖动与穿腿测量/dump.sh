#!/bin/bash
# dump.sh <package folder> <out.pb> [humanoid.json override]: fetch the model, GenGeoDump it (JVM under heavy.sh),
# delete the model files.
set -eu
folder="$1"; out="$2"
d=/tmp/cj/m/x-$$
model=$(python3 /tmp/cj/fetch.py "$folder" "$d")
[ -n "${3:-}" ] && cp "$3" "$d/humanoid.json"
J=~/ysm/jdk/jdk-21.0.13.1+2/bin
YSM_NATIVE_PATH=~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so HEAVY_MEM=2600M \
    ~/ysm/bin/heavy.sh $J/java -Xmx2g -Dysm.cloth.debug=true -cp /tmp/cj/gd:"$(cat /tmp/cj/cp.txt)" \
    com.elfmcys.ysm.format.parser.GenGeoDump "$model" "$out" > "$out.gen.log" 2>&1 || true
grep -E 'cloth|island|MMD physics|ring|hip cloth|anti-clip|back_keep|garment' "$out.gen.log" | cut -c1-400 > "$out.gen" || true
rm -f "$out.gen.log"
rm -rf "$d"
ls -la "$out"
