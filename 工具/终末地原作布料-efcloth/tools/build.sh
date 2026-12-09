#!/bin/bash
# build.sh <linux|win> [targets...]: ninja -j2 build of native-merge (hermetic toolchain on PATH)
set -o pipefail
TC=~/ysm/nativebuild/hermetic/hermetic-toolchain-linux-x64
export PATH=$TC/tool/ninja/bin:$TC/tool/cmake/bin:$TC/tool/clang/bin:$PATH
cd ~/ysm/native-merge
case "$1" in
  linux) shift; ninja -C build/linux-x64-release -j2 "$@" ;;
  win) shift; ninja -C build/win-x64-release -j2 "$@" ;;
esac
echo "build $? $(date +%T)"
