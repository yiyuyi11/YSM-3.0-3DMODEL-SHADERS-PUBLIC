#!/bin/bash
# facescan_all.sh <roles...>: per role, the shipped VRM (+ humanoid.json) through TexDump face mode with the current hm
# classes (bug) and with the fixed FaceLayer first (fix); facescan.py on both; deletes the model files and dumps.
set -u
cd /tmp/claude-1000/tc
export YSM_NATIVE_PATH=$HOME/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so
J=~/ysm/jdk/jdk-21.0.13.1+2/bin/java
CP="probe:$(cat cp-tex.txt)"
for r in "$@"; do
  rm -rf m/$r && mkdir -p m/$r
  rm -rf sr.git && git init -q --bare sr.git && echo /tmp/p121/repo.git/objects > sr.git/objects/info/alternates
  git -C sr.git config remote.origin.url git@github-ustb:USTB-SkyCode/YSM-3.0-3DMODEL-SHADERS.git
  git -C sr.git config remote.origin.promisor true; git -C sr.git config remote.origin.partialclonefilter blob:none
  git -C sr.git config core.repositoryformatversion 1; git -C sr.git config extensions.partialclone origin
  (cd sr.git && unset GIT_NO_LAZY_FETCH && git cat-file -p 8009ec02:ysm/models/$r/$r.vrm > ../m/$r/$r.vrm \
     && git cat-file -p 8009ec02:ysm/models/$r/humanoid.json > ../m/$r/humanoid.json) || { echo "$r: fetch failed"; continue; }
  for v in bug fix; do
    cp=$CP; [ $v = fix ] && cp="fix:$CP"
    rm -rf dd/$v/$r; mkdir -p dd/$v
    HEAVY_MEM=2500M ~/ysm/bin/heavy.sh $J -Xmx1900m -Djava.awt.headless=true -Dorg.lwjgl.system.allocator=system \
      -cp "$cp" com.elfmcys.ysm.format.parser.TexDump m/$r/$r.vrm dd/$v/$r face > dd/$r.$v.log 2>&1 || { echo "$r $v: TexDump failed"; tail -3 dd/$r.$v.log; continue; }
    python3 ~/ysm/handoff/texcheck/tools/facescan.py dd/$v/$r "$r-$v" >> scan.jsonl
  done
  rm -rf m/$r sr.git dd/bug/$r dd/fix/$r
done
