# SeatCloth (2026-12-06): seated floor (stage 1) and environment collision (stage 2) for springs/cloth

## Stage 1: seated floor — DONE, committed
native-merge 319df8b, hm 7b2b94c4, port 1fd09e3; natives libysm.so dd818760404f05d3b4712717b390406d,
ysm.dll 23f40d5d51b4db39d8e93442ef3ebbc1 (in both trees). Not-riding pose hashes vs 384d6448: identical in all 36
replay sub-runs (aglina/pelica/刘莳 x W60/SIT/IDLE x 30/60/120/hitch). hm shadowJar + port portCoreJars compiled.

## Stage 2: environment in every pose (user: "顺便做通用姿态下的环境碰撞")
- Java (hm + port identical): `SpringEnvironment` (client.entity) reads, with the entity's own collision context,
  the ground under the feet (highest collision top in the footprint, <= feet + 0.05, down to 2 blocks) and up to 8
  block boxes rising above it within 1.5 blocks of the body axis (merged where they adjoin, nearest first). Reads only
  when the entity changes block or pose, plus every 40 ticks (edits); frames in between allocate nothing (pooled box
  arrays on reads). `AnimatableEntity.environment()`: floor point = seat when riding (stage 1 rule), else the ground;
  living entities only, previews none. `NativeModelState.environment(floor, blocks, count)` latched at the level draw,
  turned into model space in `nextPhysicsFrame` (centers + half axes), packed as 120 floats when the native reports it.
- ABI: `nPhysicsFloatCount()` now returns 120 (stage-1 natives 23, older none). Java sends 120 / 23 / 21 floats by
  that; JNI accepts 21, 23 or 120. No NATIVE ABI bump (UnsatisfiedLinkError guard as for nSetSpringTier).
- Native: `PhysicsFrame::Box`/`boxes`/`box_count`, `kEnvironmentFloatCount`, `SpringStats::kBox`. Blocks are SoA
  (`EnvironmentBlocks`: centers, unit axes, half lengths, widened extents, built once per extraction on the stack).
  Island: per step the blocks are tested against the chains' bounds (none near: the block pass is skipped), per
  particle a reach mask (`kBoxMask` word), and each substep the lanes (`spring_lanes.inc` Blocks, SSE4.1/AVX2/generic,
  particle batches parent-first) find the particles inside a block and the face to leave by; a scalar push moves them
  and registers a contact (velocity stop / friction as a collider's). Default springs: in `collide()` behind an extent
  test. Face rule: nearest face whose outside the head or the tail's place at the step start is on; both inside =
  leave (chain rooted in a block). Clearance = hit radius up to 2 cm. The floor's plane collider now only goes to
  particles whose step bounds reach the floor plus a particle radius of friction band (results equal to stage 1 on
  aglina/pelica boat runs; 刘莳's thrashing skirt differs in 3 of 4 runs).
- Commits: native-merge f548e07, hm bf086eec, port 86c6447 (pelica, not pushed). Natives in both trees (from
  f548e07): libysm.so dd81d98e11bca45507f14e3dbe55e735, ysm.dll e635ad5e2999cdf41aafd371a134bc2c. hm shadowJar and
  port portCoreJars (JDK 21) compiled; gradle outputs removed. No CONVERTED_CACHE bump (converter unchanged).

## Verified (Linux build 11:31 of f548e07)
- SpringPhysicsTest 35/35 (+ ABlockKeepsTheTailOutOnItsSide, ASeatedFloorHoldsTheTailAboveIt; recorded hash same).
- No environment data: 36 replay sub-runs bit-identical to 384d6448.
- Scenes (replay, 60 fps; deepest spring bone point into the environment from 1.5 s, before -> after):
  | model | boat (seat) | prone (ground) | sitting on a slab edge | standing, wall 0.25 behind |
  | aglina | 0.798 -> 0 | 0.138 -> 0 | floor 0.260 -> 0, slab 0.249 -> 0.081 | 0.498 -> 0 |
  | pelica | 0.164 -> 0 | 0.063 -> 0 | 0.128 -> 0 | 0.014 -> 0 |
  | 刘莳 | 0.409 -> 0.082 | 0.418 -> 0.009 | 0.250 -> 0.041 | 0 -> 0 |
- Rest (jit.py S2 8.35-9.35 s, worst joint m/s, after): aglina 0.012 / 0.000 / 0.007 / 0.002, pelica 0.003 / 0.000 /
  0.001 / 0.000 (all < 0.02). 刘莳: its skirt already thrashes when seated (boat 5.9 m/s, slab 0.69 without env) and
  does with env too (boat 6.7, slab 7.0); prone 5.1 -> 0.021; wall unchanged. Separate issue (Main: note only).
- Cost (replay extraction / island P50 per frame, env not passed -> passed, median of 5-6 runs):
  nothing near (wall 3 blocks away): aglina +0.0 / +0.0 %, pelica +0.7 / +0.8 %; walls near but not touching pelica
  (0.35 / 0.5): +0.7 / +1.3 %; prone: +1.9 / +1.3 % (aglina), +1.3 / +1.6 % (pelica); boat floor: +4.6 / +7.7 %
  (aglina), +3.2 / +3.3 % (pelica); wall 0.25 behind: pelica +1.3 / +1.7 %, aglina +13 / +20 % (its long tail and
  coat pressed into the wall: real contact work; walls at 0.35 / 0.5 that still catch the tail +8.5 / +6.6 %).

## Scripts (copied here from /tmp/sc, which is deleted)
dump.py (GenGeoDump of package models), boat.sh, env.sh + envsum.py (scenes B/P/S/L, 0 = env not passed, 1 = passed),
hashcmp.sh (old vs new pose hashes), timing.sh / timing2.sh (cost), pbinfo.py. Dumps must be made again
(`python3 dump.py <dir> aglina pelica _刘莳皮肤`) and the scripts' /tmp/sc paths pointed at them.
