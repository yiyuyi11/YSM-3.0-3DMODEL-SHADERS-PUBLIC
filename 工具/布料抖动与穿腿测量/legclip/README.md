# Leg clipping / jitter replays: how to run one model

Scripts here (copies of the /tmp/cl ones) plus `../` (jitter tools). They work in `/tmp/cl` and `/tmp/cj`.

## Once (and after every reboot)

```
bash ~/ysm/handoff/clothjitter/legclip/setup.sh
```

Needs: `rclone` remote `r2:` (models stream from the v20.1 package, one at a time, deleted after the dump),
`~/ysm/jdk/jdk-21.0.13.1+2`, the importer classes in `~/ysm/ysm-merge-hm/build/classes/java/main` (gradle
`compileJava`; classes compiled into `/tmp/cl/cls` win over them), the test binary
`~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test` and `libysm.so` beside it, python3 + numpy.
Every heavy step runs under `~/ysm/bin/heavy.sh` (one at a time, memory cap).

## One model, as shipped vs with "cloth_solver": "magica" + "hip_cloth_contacts": true

```
M=索米原皮                                    # package folder name (see models-reverted.txt)
cd /tmp/cl
python3 mdump.py /tmp/cl/mt/def - "$M"        # dump with the shipped humanoid.json -> /tmp/cl/mt/def/$M.pb
python3 mdump.py /tmp/cl/mt/mag /tmp/cl/mt/hum "$M"   # dump with magica-humanoid-variants/$M.json
for v in def mag; do
  YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cl/lrun.sh /tmp/cl/mt/$v/$M.pb /tmp/cl/s/m$v/$M
done
echo "$M" > /tmp/cl/mt/models.txt            # mlist.py reads its model list from here
python3 mlist.py                              # walk / run / seated: % frames > 1 cm deeper than rest, deepest, vertices
```

Jitter (5 runs: W60, W65, W144, SIT, IDLE) of the magica variant against the corrected baseline `/tmp/cj/s/b0`
(unpack `../logs-b0.tgz` there first if it is gone):

```
YSM_SPRING_FIX=417792 HEAVY_MEM=2500M ~/ysm/bin/heavy.sh /tmp/cj/runs.sh /tmp/cl/mt/mag/$M.pb /tmp/cj/s/mmag/$M
python3 /tmp/cj/cmp.py /tmp/cj/s/b0 /tmp/cj/s/mmag --models "$M"
rm -f /tmp/cl/mt/def/$M.pb /tmp/cl/mt/mag/$M.pb   # dumps are large
```

All 20 reverted models in one go: `bash /tmp/cl/mtest.sh` (or `queue4.sh`, which also re-runs the 417792 survey);
progress in `/tmp/cl/mt.log`, table `python3 /tmp/cl/mlist.py` (restore models-reverted.txt into
/tmp/cl/mt/models.txt first). Each model takes about 10-20 minutes.

Files: `lrun.sh` (replays -> `legsurf.py`, rendered-surface leg metric), `mdump.py` (fetch + GenGeoDump),
`mlist.py` (table + verdict), `mtest.sh` / `queue4.sh` (batch), `magica-humanoid-variants/` (the magica humanoid.json
of each reverted model), `tools/` (GenGeoDump class + its classpath; source reference `GenGeoDump.java.ref`).
