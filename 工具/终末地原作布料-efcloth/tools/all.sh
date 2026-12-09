#!/bin/bash
# all.sh model...: before (committed importer classes) and after2 (EFCloth classes) dumps + leg/jitter replays,
# dumps deleted after each model.
for m in "$@"; do
  [ -e /tmp/efc/s/before/jit/$m/done ] || { python3 /tmp/efc/dump.py /tmp/efc/pb/before - "$m"; /tmp/efc/measure.sh before /tmp/efc/pb/before "$m"; }
  [ -e /tmp/efc/s/after2/jit/$m/done ] || { python3 /tmp/efc/dump.py /tmp/efc/pb/after2 /tmp/efc/cls "$m"; /tmp/efc/measure.sh after2 /tmp/efc/pb/after2 "$m"; }
  rm -f /tmp/efc/pb/before/$m.pb /tmp/efc/pb/after2/$m.pb
  echo "ALL $m done $(date +%T)"
done
echo ALL-DONE
