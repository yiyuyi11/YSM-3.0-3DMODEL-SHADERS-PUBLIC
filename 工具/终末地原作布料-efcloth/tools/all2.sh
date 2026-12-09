#!/bin/bash
# all2.sh model...: before (committed importer classes), after1 (EFCloth classes, game colliders only) and after2
# (EFCloth classes + mesh-fitted leg colliders) dumps + leg/jitter replays; dumps deleted after each model.
for m in "$@"; do
  [ -e /tmp/efc/s/before/jit/$m/done ] || { python3 /tmp/efc/dump.py /tmp/efc/pb/before - "$m"; /tmp/efc/measure.sh before /tmp/efc/pb/before "$m"; }
  for v in 1 2; do
    flag=$([ $v = 1 ] && echo false || echo true)
    [ -e /tmp/efc/s/after$v/jit/$m/done ] || { rm -f /tmp/efc/pb/after$v/$m.pb; EXTRA_JAVA=-Dysm.endfield.mc2.fitLegs=$flag python3 /tmp/efc/dump.py /tmp/efc/pb/after$v /tmp/efc/cls "$m"; /tmp/efc/measure.sh after$v /tmp/efc/pb/after$v "$m"; }
  done
  rm -f /tmp/efc/pb/before/$m.pb /tmp/efc/pb/after1/$m.pb /tmp/efc/pb/after2/$m.pb
  echo "ALL $m done $(date +%T)"
done
echo ALL-DONE
