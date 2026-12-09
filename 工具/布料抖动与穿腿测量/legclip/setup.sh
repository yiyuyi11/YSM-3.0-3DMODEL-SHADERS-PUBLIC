#!/bin/bash
# setup.sh: recreates the /tmp work dirs the leg-clipping and jitter scripts expect (/tmp/cl, /tmp/cj; gone after a
# reboot) from this folder and ../ (the jitter tools). Safe to run again; results already in /tmp/cl/s and /tmp/cj/s
# are kept.
set -eu
H=~/ysm/handoff/clothjitter
L=$H/legclip
mkdir -p /tmp/cl/mt/hum /tmp/cl/s /tmp/cl/cls /tmp/cj/s /tmp/cj/gd/com/elfmcys/ysm/format/parser
cp $L/lrun.sh $L/legsurf.py $L/mdump.py $L/mlist.py $L/mtest.sh $L/queue4.sh $L/ltable.py $L/lsurvey.sh \
   $L/ltest.sh $L/dumpfull.py /tmp/cl/
cp $H/runs.sh $H/jit.py $H/cmp.py $H/fetch.py $H/survey.py $H/one.sh /tmp/cj/
cp $L/tools/cp.txt /tmp/cj/cp.txt
cp $L/tools/GenGeoDump.class /tmp/cj/gd/com/elfmcys/ysm/format/parser/
cp $L/magica-humanoid-variants/*.json /tmp/cl/mt/hum/
cp $L/models-reverted.txt /tmp/cl/mt/models.txt
chmod +x /tmp/cl/*.sh /tmp/cj/*.sh
echo "ready: /tmp/cl, /tmp/cj"
