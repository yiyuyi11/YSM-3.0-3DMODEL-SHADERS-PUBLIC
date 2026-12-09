#!/bin/bash
# dbgrun.sh <pb> <out poses> [env...]: one ReplayClothMetrics run (60 fps W60 or with env SIT) saving the main run's poses.
pb="$1"; out="$2"; shift 2
env "$@" YSM_SPRING_REPLAY_MODEL="$pb" YSM_SPRING_REPLAY_POSES="$out" ${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test} --gtest_filter=SpringPhysicsTest.ReplayClothMetrics > "$out.log" 2>&1
