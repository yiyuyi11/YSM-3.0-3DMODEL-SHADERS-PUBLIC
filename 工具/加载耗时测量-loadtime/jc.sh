#!/bin/bash
# jc.sh: compile the worktree's changed Java files (git diff vs HEAD + untracked) into /tmp/lt/cls over build/classes.
set -euo pipefail
cd ~/ysm/ysm-merge-hm
files=$( (git diff --name-only ${BASE:-e64d6a09}; git ls-files --others --exclude-standard) | grep '^src/main/java/.*\.java$' | sort -u)
rm -rf /tmp/lt/cls && mkdir -p /tmp/lt/cls
[ -z "$files" ] && { echo "no changed files"; exit 0; }
echo "$files"
HEAVY_MEM=1500M ~/ysm/bin/heavy.sh ~/ysm/jdk/jdk-21.0.13.1+2/bin/javac -J-Xmx1g --release 17 -proc:none -nowarn -encoding UTF-8 \
  -cp "$(cat /tmp/lt/cp.txt)" -d /tmp/lt/cls $files
find /tmp/lt/cls -name '*.class' | wc -l
