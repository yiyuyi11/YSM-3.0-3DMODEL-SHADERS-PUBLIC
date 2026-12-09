#!/bin/bash
# mtest.sh: the 20 models reverted from magica in v19.61, each as shipped and with "cloth_solver": "magica" +
# hip_cloth_contacts, new importer (skin push, hem fix, re-keyed profiles), springs at 417792: leg replays (W60, SIT,
# IDLE) of both, jitter replays (5 runs) of the magica variant. Full dumps deleted after each model.
cd /tmp/cl
while read -r m; do
  [ -z "$m" ] && continue
  [ -e "/tmp/cl/s/mmag/$m/done" ] && [ -e "/tmp/cj/s/mmag/$m/done" ] && [ -e "/tmp/cl/s/mdef/$m/done" ] && continue
  python3 mdump.py /tmp/cl/mt/def - "$m" >> /tmp/cl/mt.log 2>&1
  python3 mdump.py /tmp/cl/mt/mag /tmp/cl/mt/hum "$m" >> /tmp/cl/mt.log 2>&1
  for v in def mag; do
    [ -s "/tmp/cl/mt/$v/$m.pb" ] || { echo "no pb $v $m" >> /tmp/cl/mt.log; continue; }
    [ -e "/tmp/cl/s/m$v/$m/done" ] || YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh \
        /tmp/cl/lrun.sh "/tmp/cl/mt/$v/$m.pb" "/tmp/cl/s/m$v/$m" >> /tmp/cl/mt.log 2>&1
  done
  if [ -s "/tmp/cl/mt/mag/$m.pb" ] && [ ! -e "/tmp/cj/s/mmag/$m/done" ]; then
    YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cj/runs.sh "/tmp/cl/mt/mag/$m.pb" \
        "/tmp/cj/s/mmag/$m" >> /tmp/cl/mt.log 2>&1
  fi
  rm -f "/tmp/cl/mt/def/$m.pb" "/tmp/cl/mt/mag/$m.pb"
  echo "mtest $m done" >> /tmp/cl/mt.log
done < /tmp/cl/mt/models.txt
echo MTEST-DONE >> /tmp/cl/mt.log
