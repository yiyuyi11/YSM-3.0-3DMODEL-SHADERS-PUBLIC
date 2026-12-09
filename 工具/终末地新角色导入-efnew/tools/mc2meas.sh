#!/bin/bash
# mc2meas.sh model...: EFCloth's all2/all3 survey for the new models with the CURRENT hm classes:
# before = cp.txt (no MC2 resource for them -> VRM springs path), after1/after2 = /tmp/efnew/mc2res (shipped 7 + new)
# prepended, fitLegs false/true. Dumps deleted after each model.
set -u
PKG=~/ysm/refs/v20/pkg/ysm/models
for m in "$@"; do
  ln -sfn ~/ysm/efdata/new-20261206/$m $PKG/$m
  [ -e /tmp/efc/s/before/jit/$m/done ] || { python3 /tmp/efc/dump.py /tmp/efc/pb/before - "$m"; /tmp/efc/measure.sh before /tmp/efc/pb/before "$m"; }
  for v in 1 2; do
    flag=$([ $v = 1 ] && echo false || echo true)
    [ -e /tmp/efc/s/after$v/jit/$m/done ] || { rm -f /tmp/efc/pb/after$v/$m.pb; EXTRA_JAVA=-Dysm.endfield.mc2.fitLegs=$flag python3 /tmp/efc/dump.py /tmp/efc/pb/after$v /tmp/efnew/mc2res "$m"; /tmp/efc/measure.sh after$v /tmp/efc/pb/after$v "$m"; }
  done
  grep -h -i 'endfield' /tmp/efc/pb/after1/$m.gen /tmp/efc/pb/before/$m.gen 2>/dev/null | cut -c1-200 | head -4
  rm -f /tmp/efc/pb/before/$m.pb /tmp/efc/pb/after1/$m.pb /tmp/efc/pb/after2/$m.pb
  rm -f $PKG/$m
  echo "ALL $m done $(date +%T)"
done
echo ALL-DONE
