#!/usr/bin/env bash
# Offline test of the model package eviction policy (PackageBudget is plain Java; no Minecraft classes needed).
# usage: tools/budget-check.sh
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
javac -J-Xmx256m --release 17 -nowarn -encoding UTF-8 -d "$OUT" src/main/java/com/ysmnpr/endfield/PackageBudget.java \
  src/test/java/com/ysmnpr/endfield/PackageBudgetTest.java
java -Xmx128m -cp "$OUT" com.ysmnpr.endfield.PackageBudgetTest
