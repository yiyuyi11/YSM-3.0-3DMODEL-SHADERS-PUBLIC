#!/bin/bash
# RuleProbe skeleton dumps of the 24 Endfield VRMs (current build classes + /tmp/efm/cls)
J=~/ysm/jdk/jdk-21.0.13.1+2/bin; CP=$(cat /tmp/cj/cp.txt)
for d in ~/ysm/efdata/models-20261118/*/; do r=$(basename $d); [ -f /tmp/efm/w/sk/$r/skeleton.json ] && continue; mkdir -p /tmp/efm/w/sk/$r
  YSM_NATIVE_PATH=~/ysm/ysm-merge-hm/src/main/resources/META-INF/native/libysm.so timeout 600 $J/java -Xmx1800m -cp "/tmp/efm/probecls:/tmp/efm/cls:$CP" com.elfmcys.ysm.format.parser.RuleProbe $d/$r.vrm /tmp/efm/w/sk/$r > /tmp/efm/w/sk/$r.log 2>&1
  rm -f /tmp/efm/w/sk/$r/rules.json /tmp/efm/w/sk/$r/classic.json
  echo "$r $(date +%T)"
done
