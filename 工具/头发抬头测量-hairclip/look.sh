#!/bin/bash
# look.sh <pb dir> <out dir> model...: head look-up replays (ReplayClothMetrics, main-rate run only) per model:
# I0 standing still, I30/I60/I90 standing looking up 30/60/90 deg, W60 walk script looking up 60, S60 seated looking
# up 60, N60 standing nodding +-60 deg at 1.2 Hz. YSM_TEST picks the binary; other environment passes through
# (YSM_SPRING_FIX). One heavy.sh lock per model. RUNS overrides the list.
set -u
pbdir="$1"; out="$2"; shift 2
T=${YSM_TEST:-~/ysm/native-merge/build/linux-x64-release/modules/test/ysm-test}
tmp=$(mktemp /tmp/hc/look1.XXXX.sh)
for m in "$@"; do
  pb="$pbdir/$m.pb"
  [ -s "$pb" ] || { echo "$m: no pb"; continue; }
  mkdir -p "$out/$m"
  cat > "$tmp" <<EOF
#!/bin/bash
run() { local tag=\$1; shift; env "\$@" YSM_SPRING_REPLAY_MAIN_ONLY=1 YSM_SPRING_REPLAY_MODEL="$pb" timeout 900 "$T" \
  --gtest_filter=SpringPhysicsTest.ReplayClothMetrics 2>&1 | grep -v -E '^\[[0-9:]+\]|^Note:|^\[(=|-| )' > "$out/$m/\$tag.log"; }
for r in ${RUNS:-I0 I30 I60 I90 W60 S60 N60}; do
  case \$r in
    I0) run I0 YSM_SPRING_REPLAY_SIT=0.0001 ;;
    I30) run I30 YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_LOOK=30 ;;
    I60) run I60 YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_LOOK=60 ;;
    I90) run I90 YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_LOOK=90 ;;
    W60) run W60 YSM_SPRING_REPLAY_LOOK=60 ;;
    S60) run S60 YSM_SPRING_REPLAY_SIT=1.4 YSM_SPRING_REPLAY_LOOK=60 ;;
    N60) run N60 YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_NOD=60 ;;
    D45) run D45 YSM_SPRING_REPLAY_SIT=0.0001 YSM_SPRING_REPLAY_LOOK=-45 ;;
  esac
done
EOF
  chmod +x "$tmp"
  HEAVY_MEM=2500M ~/ysm/bin/heavy.sh "$tmp"
  echo "$m done $(date +%T)"
done
rm -f "$tmp"
