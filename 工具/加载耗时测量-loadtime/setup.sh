#!/bin/bash
# setup.sh: rebuilds the LoadTime scratch in /tmp/lt (wiped on reboot) from this folder: scripts, harness classes,
# YSM classpath, private motion-defaults resource, natives copy, async-profiler, the four models (/tmp/lt/m/*).
# Needs ~250 MB of /tmp. Afterwards: /tmp/lt/jc.sh, then /tmp/lt/prof.sh <tag> <none|cpu|wall> <class dir|-> <models...>.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
LT=/tmp/lt
J=~/ysm/jdk/jdk-21.0.13.1+2/bin
H=~/ysm/ysm-merge-hm
D=~/ysm/npr/mcdev
mkdir -p $LT/res $LT/models $LT/m $LT/run $LT/h
cp "$here"/*.sh "$here"/*.py $LT/
cp -r "$here/src" "$here/src2" $LT/
unzip -q -o ~/ysm/handoff/humanmega/out/ysm-humanmega-pelica80-r16.jar 'ysm_motion_defaults/*' -d $LT/res
cp ~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so $LT/libysm.so
ann=$(ls ~/.gradle/caches/modules-2/files-2.1/org.jetbrains/annotations/26.0.2/*/annotations-26.0.2.jar | head -1)
echo -n "$H/build/classes/java/main:$H/build/resources/main:$LT/res:$(ls $H/libs/*.jar | tr '\n' ':')$D/client-moj.jar:$D/forge-client-moj.jar:$(ls $D/libs/*.jar | grep -v '/ysm-' | tr '\n' ':')$ann" > $LT/cp.txt
$J/javac --release 17 -proc:none -nowarn -encoding UTF-8 -cp "$(cat $LT/cp.txt)" -d $LT/h \
    $LT/src/com/elfmcys/ysm/format/parser/LoadTimeProfile.java $LT/src2/com/elfmcys/ysm/format/parser/MolangStats.java
[ -d $LT/async-profiler-3.0-linux-x64 ] || (cd $LT && curl -sL https://github.com/async-profiler/async-profiler/releases/download/v3.0/async-profiler-3.0-linux-x64.tar.gz | tar xz)
[ -d $LT/models/chen ] || python3 $LT/fetchall.py chen $LT/models/chen
[ -d $LT/models/lili ] || python3 $LT/fetchall.py 鸣潮_莉莉_修模绑骨后 $LT/models/lili
ln -sfn ~/ysm/refs/v20/pkg/ysm/models/pelica $LT/m/pelica
ln -sfn "$HOME/ysm/refs/v20/pkg/ysm/models/明日方舟：终末地_小刻" $LT/m/xiaoke
ln -sfn $LT/models/chen $LT/m/chen
ln -sfn $LT/models/lili $LT/m/lili
echo "scratch ready in $LT"
