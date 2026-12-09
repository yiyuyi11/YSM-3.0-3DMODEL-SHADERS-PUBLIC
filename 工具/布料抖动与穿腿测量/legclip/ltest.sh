#!/bin/bash
# ltest.sh: island_hem_links off (N) / on (L) for seraph (magica variant), pelica, laevat; new importer (cls2),
# springs 417792: legs (lrun) and jitter (runs.sh); full dumps deleted after.
cd /tmp/cl
for m in seraph pelica laevat; do
  for v in N L; do
    out=/tmp/cl/lt/$v
    sed "s#/tmp/cl/cls:#/tmp/cl/cls2:#" mdump.py > /tmp/cl/lt/mdump2.py
    python3 /tmp/cl/lt/mdump2.py $out /tmp/cl/lt/hum$v "$m" >> /tmp/cl/lt.log 2>&1
    grep -o "cloth island (XPBD).\{0,80\}" $out/$m.gen >> /tmp/cl/lt.log
    [ -s "$out/$m.pb" ] || continue
    [ -e "/tmp/cl/s/l$v/$m/done" ] || YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh "$out/$m.pb" "/tmp/cl/s/l$v/$m" >> /tmp/cl/lt.log 2>&1
    [ -e "/tmp/cj/s/l$v/$m/done" ] || YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cj/runs.sh "$out/$m.pb" "/tmp/cj/s/l$v/$m" >> /tmp/cl/lt.log 2>&1
    rm -f "$out/$m.pb"
  done
done
echo LTEST-DONE >> /tmp/cl/lt.log
