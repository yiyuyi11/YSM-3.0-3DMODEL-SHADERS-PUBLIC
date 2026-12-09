#!/usr/bin/env bash
# Builds build/libs/slowwalk-<version>-forge-1.20.1.jar without Gradle (Forge 1.20.1 / 47.x, Java 17):
#  1. javac against Mojang-named Minecraft/Forge classes (MCDEV: client-moj.jar, forge-client-moj.jar and libs/ with
#     Forge 1.20.1-47.4.3's libraries, renamed from the SRG jars with ForgeAutoRenamingTool --reverse).
#  2. Speed math unit check (src/test/java, plain JVM): prints the factor -> blocks/s table, fails on a mismatch.
#  3. jar with resources and the MixinConfigs manifest.
#  4. ForgeAutoRenamingTool: Mojang member names -> SRG, as Forge 1.20.1 runs in production. The map
#     (build/moj2srg-full.tsrg) is made once by tools/fullmap.py from client-moj.jar and the SRG client jar. The mixin
#     names its target by SRG name with remap = false, so no refmap is needed.
#  5. tools/checkrefs.py: every Minecraft member the jar uses exists under its SRG name in Forge's runtime jars.
set -euo pipefail
cd "$(dirname "$0")"
DEV=${MCDEV:-$HOME/ysm/npr/mcdev}
SRG_JAR=${SRG_JAR:-$HOME/mc/client/libraries/net/minecraft/client/1.20.1-20230612.114412/client-1.20.1-20230612.114412-srg.jar}
FORGE_LIB=${FORGE_LIB:-$(dirname "$SRG_JAR")/../../../minecraftforge/forge/1.20.1-47.4.3}
MAP=build/moj2srg-full.tsrg
VERSION=$(sed -n 's/^version *= *"\(.*\)"/\1/p' src/main/resources/META-INF/mods.toml | head -1)
OUT="build/libs/slowwalk-$VERSION-forge-1.20.1.jar"
CP="$DEV/forge-client-moj.jar:$DEV/client-moj.jar:$(ls "$DEV"/libs/*.jar | grep -v '/ysm-' | tr '\n' ':')"
mkdir -p build
[ -s "$MAP" ] || python3 tools/fullmap.py "$DEV/client-moj.jar" "$SRG_JAR" "$MAP"
rm -rf build/classes build/test-classes build/stage build/libs
mkdir -p build/classes build/test-classes build/stage build/libs
javac -J-Xmx512m --release 17 -proc:none -Xlint:-options -encoding UTF-8 -cp "$CP" -d build/classes \
  $(find src/main/java -name '*.java')
javac -J-Xmx256m --release 17 -proc:none -encoding UTF-8 -cp build/classes -d build/test-classes \
  $(find src/test/java -name '*.java')
java -Xmx64m -cp build/test-classes:build/classes com.slowwalk.SpeedMathCheck
cp -r build/classes/. build/stage/
cp -r src/main/resources/. build/stage/
(cd build/stage && jar --create --file ../slowwalk-moj.jar --manifest META-INF/MANIFEST.MF \
  $(ls -A | grep -v '^META-INF$') META-INF/mods.toml)
java -Xmx512m -jar "$DEV/ForgeAutoRenamingTool-0.1.22-all.jar" --input build/slowwalk-moj.jar --output "$OUT" \
  --map "$MAP" --lib "$DEV/client-moj.jar" --lib "$DEV/forge-client-moj.jar" --threads 1 --log build/fart.log > /dev/null
python3 tools/checkrefs.py "$OUT" "$FORGE_LIB/forge-1.20.1-47.4.3-client.jar" "$SRG_JAR" \
  "$FORGE_LIB/forge-1.20.1-47.4.3-universal.jar"
echo "built $(pwd)/$OUT"
