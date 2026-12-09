#!/bin/bash
# GunPose harness (private): the real import of a model folder (MotionProbe: clips.tsv, bones.tsv, main.json,
# model.json, mesh.bin + the import log) and its rule clips (RuleProbe: rules.json, current.json, classic.json,
# skeleton.json; for "fix" GunRuleProbe: rules.json after the repairs, rules_v20.json, repaired.json) with one class set.
#   probe.sh <m14|m11|fix> <model folder> <out dir>
# m14 = hm e3e13163 build classes (/tmp/gp/cls14); m11 = the parser files of a47aaf7b compiled over them
# (/tmp/gp/cls11); fix = the working tree's changed files compiled over them (/tmp/gp/clsfix, probe in /tmp/gp/gprobe).
set -euo pipefail
set_=$1; src=$2; out=$3
gp=/tmp/gp
cp="$gp/probe:$(cat $gp/cp14.txt)"
rule=com.elfmcys.ysm.format.parser.RuleProbe
[ "$set_" = m11 ] && cp="$gp/cls11:$cp"
if [ "$set_" = fix ]; then
    cp="$gp/clsfix:$gp/gprobe:$cp"
    rule=com.elfmcys.ysm.format.parser.GunRuleProbe
fi
export YSM_NATIVE_PATH=${YSM_NATIVE_PATH:-$HOME/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so}
J=$HOME/ysm/jdk/jdk-21.0.13.1+2/bin/java
mkdir -p "$out"
HEAVY_MEM=2500M ~/ysm/bin/heavy.sh $J -Xmx1800m -Djava.awt.headless=true -cp "$cp" \
    com.elfmcys.ysm.format.parser.MotionProbe model "$src" "$out" > "$out/probe.log" 2>&1
model=$(python3 - "$src" <<'EOF'
import json, os, sys
d = sys.argv[1]
y = os.path.join(d, "ysm.json")
if os.path.exists(y):
    print(os.path.join(d, json.load(open(y))["files"]["player"]["model"]["main"]))
else:
    fs = [f for f in os.listdir(d) if f.lower().endswith((".vrm", ".pmx", ".pmd", ".xps"))]
    print(os.path.join(d, max(fs, key=lambda f: os.path.getsize(os.path.join(d, f)))))
EOF
)
HEAVY_MEM=2500M ~/ysm/bin/heavy.sh $J -Xmx1800m -Djava.awt.headless=true -cp "$cp" \
    $rule "$model" "$out/rules" > "$out/rules.log" 2>&1
echo "done $out"
