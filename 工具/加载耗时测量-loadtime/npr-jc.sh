#!/bin/bash
# npr-jc.sh [npr src root]: compile endfield_npr (src/main/java + CacheCheck) against the YSM worktree classes into ${OUT:-/tmp/lt/nprcls}.
set -euo pipefail
NPR=${1:-$HOME/ysm/npr/work-up}
D=$HOME/ysm/npr/mcdev
H=$HOME/ysm/ysm-merge-hm
CP="/home/user/.gradle/caches/modules-2/files-2.1/org.jetbrains/annotations/26.0.2/c7ce3cdeda3d18909368dfe5977332dfad326c6d/annotations-26.0.2.jar:/tmp/lt/cls:$H/build/classes/java/main:$H/build/resources/main:$D/forge-client-moj.jar:$D/client-moj.jar:$(ls $D/libs/*.jar | grep -v '/ysm-' | tr '\n' ':')$(ls $H/libs/*.jar | tr '\n' ':')"
rm -rf ${OUT:-/tmp/lt/nprcls} && mkdir -p ${OUT:-/tmp/lt/nprcls}
HEAVY_MEM=1500M ~/ysm/bin/heavy.sh ~/ysm/jdk/jdk-21.0.13.1+2/bin/javac -J-Xmx1g --release 17 -proc:none -nowarn -encoding UTF-8 -cp "$CP" -d ${OUT:-/tmp/lt/nprcls} \
  $(find "$NPR/src/main/java" -name '*.java') "$NPR/tools/package-check/com/ysmnpr/endfield/CacheCheck.java"
echo "npr classes: $(find ${OUT:-/tmp/lt/nprcls} -name '*.class' | wc -l)"
