#!/bin/bash
# queue4.sh: legs of 417792 (resume), legs of the 20 reverted models (both variants), jitter gate of 417792 on the
# 46-model list
cd /tmp/cl
YSM_SPRING_FIX=417792 ./lsurvey.sh d417792 >> /tmp/cl/q.log 2>&1
while read -r m; do
  [ -z "$m" ] && continue
  if [ ! -e "/tmp/cl/s/mdef/$m/done" ] || [ ! -e "/tmp/cl/s/mmag/$m/done" ]; then
    python3 mdump.py /tmp/cl/mt/def - "$m" >> /tmp/cl/mt.log 2>&1
    python3 mdump.py /tmp/cl/mt/mag /tmp/cl/mt/hum "$m" >> /tmp/cl/mt.log 2>&1
    grep -o "cloth island (XPBD).\{0,60\}" /tmp/cl/mt/mag/$m.gen | sed "s/^/$m: /" >> /tmp/cl/mt.log
    for v in def mag; do
      [ -s "/tmp/cl/mt/$v/$m.pb" ] && [ ! -e "/tmp/cl/s/m$v/$m/done" ] && YSM_SPRING_FIX=417792 HEAVY_MEM=2500M \
        ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh "/tmp/cl/mt/$v/$m.pb" "/tmp/cl/s/m$v/$m" >> /tmp/cl/mt.log 2>&1
    done
    rm -f /tmp/cl/mt/def/$m.pb /tmp/cl/mt/mag/$m.pb
  fi
  echo "mtest $m done" >> /tmp/cl/mt.log
done < /tmp/cl/mt/models.txt
cd /tmp/cj && YSM_SPRING_FIX=417792 HEAVY_MEM=2500M python3 survey.py d417792 $(cat /tmp/cl/n65.list | tr '\n' ' ') >> /tmp/cl/q.log 2>&1
echo QUEUE4-DONE >> /tmp/cl/q.log
