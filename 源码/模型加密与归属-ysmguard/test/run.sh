#!/usr/bin/env bash
# Offline checks after ./build.sh; nothing is launched. On the shared build machine run it as ~/ysm/bin/heavy.sh test/run.sh
#  1. CryptoTest: handshake + record protection, encrypted cache channel (YSM's staging cycle), cache path policy and the
#     start-up purge (pure Java).
#  2. PackTest: model pack key/IV derivation (fixed vectors), file format round trip and damage handling, pack key
#     messages and client key cache, and the fetcher wrapper against a fake network fetcher (YSM value types, no natives).
#  3. RefCheck: every Minecraft member the built jar references exists in the production (SRG) client classes.
#  4. MixinCheck: every mixin of the built jar against the production YSM jar and the production (SRG) Minecraft/Forge
#     classes: target classes, selectors, INVOKE targets, handler descriptors, @Shadow and @Accessor members.
#  5. PackRoundTrip: YSM's model system (real classes and Linux natives from the YSM jar, no Minecraft) converts
#     $PACK_MODELS (default pelica), the exporter packs its chunks, and every chunk read back through the fetcher wrapper
#     passes ChunkDecoding.validateStored.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
DEV=${MCDEV:-$HOME/ysm/npr/mcdev}
LIB=${MCLIB:-$HOME/mc/client/libraries}
YSM=${YSM_JAR:-$HOME/ysm/ysm-merge-up/build/libs/ysm-3.0-dev-forge+mc1.20.1.jar}
MODELS=${MODELS:-$HOME/ysm/efdata/models-v15}
PACK_MODELS=${PACK_MODELS:-pelica}
SLF=$(ls "$DEV"/libs/slf4j-api-*.jar | head -1)
ASM="$DEV/libs/asm-9.7.1.jar:$DEV/libs/asm-tree-9.7.1.jar:$DEV/libs/gson-2.10.1.jar"
FORGE="$LIB/net/minecraftforge/forge/1.20.1-47.4.3/forge-1.20.1-47.4.3-client.jar"
UNIVERSAL="$LIB/net/minecraftforge/forge/1.20.1-47.4.3/forge-1.20.1-47.4.3-universal.jar"
SRG=$(find "$LIB" -name 'client-1.20.1-*-srg.jar')
LIBS=$(find "$LIB" -name '*.jar' ! -name '*-sources.jar' | grep -v -E 'client-1.20.1|forge-1.20.1-47.4.3-(client|universal)' \
  | tr '\n' ':')
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
javac -J-Xmx384m -proc:none -nowarn -d "$OUT" -cp "build/classes:$SLF:$ASM:$YSM:$LIBS" test/CryptoTest.java \
  test/PackTest.java test/RefCheck.java test/MixinCheck.java test/PackRoundTrip.java
java -Xmx256m -cp "$OUT:build/classes:$SLF" CryptoTest 2>&1 | grep -v SLF4J
# From the temp dir: the libraries' log4j configuration writes logs/ into the current directory.
(cd "$OUT" && java -Xmx512m -cp "$OUT:$ROOT/build/classes:$SLF:$YSM:$LIBS" PackTest) 2>&1 | grep -v SLF4J
JAR="$PWD/build/ysmguard-$(sed -n 's/^version="\(.*\)"/\1/p' src/main/resources/META-INF/mods.toml).jar"
mkdir "$OUT/jar" && (cd "$OUT/jar" && unzip -q "$JAR")
(cd "$OUT/jar" && for c in $(find com -name '*.class'); do javap -J-Xmx128m -c -p "$c" | grep -oE "(Method|Field|InterfaceMethod) net/minecraft[^ ]*" || true; done) | sort -u > "$OUT/refs.txt"
RT="$FORGE:$SRG:$(find "$LIB" -name '*.jar' | grep -v -E 'client-1.20.1|forge-1.20.1-47.4.3-client' | tr '\n' ':')"
java -Xmx512m -cp "$OUT" RefCheck "$OUT/refs.txt" "$RT"
java -Xmx256m -cp "$OUT:$ASM" MixinCheck "$JAR" "$YSM:$FORGE:$SRG"
unzip -p "$YSM" META-INF/native/libysm.so > "$OUT/libysm.so"
mkdir "$OUT/e2e"
# From the work dir: YSM's log4j setup writes logs/ into the current directory (and colours the console).
(cd "$OUT/e2e" && java -Xmx1536m -Djava.awt.headless=true -cp "$OUT:$ROOT/build/classes:$YSM:$FORGE:$SRG:$UNIVERSAL:$LIBS" \
  PackRoundTrip "$OUT/libysm.so" "$YSM" "$OUT/e2e" "$MODELS" $PACK_MODELS) 2>&1 | sed 's/\x1b\[[0-9;]*m//g' \
  | grep -v -E '^SLF4J|^\s*$'
