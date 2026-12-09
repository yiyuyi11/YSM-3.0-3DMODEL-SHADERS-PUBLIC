#!/bin/bash
# all3.sh model...: as all2.sh, the after variants reading the setups from /tmp/efc/res (all 24 converted models)
for m in "$@"; do
  [ -e /tmp/efc/s/before/jit/$m/done ] || { python3 /tmp/efc/dump.py /tmp/efc/pb/before - "$m"; /tmp/efc/measure.sh before /tmp/efc/pb/before "$m"; }
  for v in 1 2; do
    flag=$([ $v = 1 ] && echo false || echo true)
    [ -e /tmp/efc/s/after$v/jit/$m/done ] || { rm -f /tmp/efc/pb/after$v/$m.pb; EXTRA_JAVA=-Dysm.endfield.mc2.fitLegs=$flag python3 /tmp/efc/dump.py /tmp/efc/pb/after$v /tmp/efc/cls:/tmp/efc/res "$m"; /tmp/efc/measure.sh after$v /tmp/efc/pb/after$v "$m"; }
  done
  rm -f /tmp/efc/pb/before/$m.pb /tmp/efc/pb/after1/$m.pb /tmp/efc/pb/after2/$m.pb
  echo "ALL $m done $(date +%T)"
done
echo ALL-DONE
