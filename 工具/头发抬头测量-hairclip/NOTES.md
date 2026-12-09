# HairClip (2026-12-05): look-up back hair through the chest — DONE, committed (no cache bump, no push)

Re-scoped by Main/user: "抬头导致后发穿到胸前" (looking up swings back hair in front of the chest). H1-H5 not done.

## Repro (ReplayClothMetrics, native-merge working tree)
- New env: `YSM_SPRING_REPLAY_LOOK=<deg up>` (Head pitches from 0.5 s over 0.25 s, held; any script),
  `YSM_SPRING_REPLAY_NOD=<deg>` (+-deg at 1.2 Hz), `YSM_SPRING_REPLAY_MAIN_ONLY=1` (main-rate run only),
  `YSM_SPRING_REPLAY_LOOK_FOLLOW=<factor>` (+ `YSM_SPRING_REPLAY_LOOK_BY=pivot`) synthesizes look shares in the test.
- Back chains line now also prints the animated target in front ("back chains animated ..."), the farthest joint and
  the top 6 back joints in front with their colliders / latest contact. The test's `animated` harness now steps with
  springs off (`SpringsOff()`), so "animated" = the springs' target incl. the look turn back.
- Scripts: `look.sh <pb dir> <out> models...` (I0 I30 I60 I90 W60 S60 N60 [D45]), `looksum.py <dirs...>`,
  `hairinfo.py <pb>` (head-carried back chains: colliders, backstops, team), `dump.py` (stripped dumps).
  Dumps (current hm HEAD classes) were in /tmp/hc/pb (pelica laevat seraph 蕾米埃尔-白 菲欧妮 叶瞬光皮肤 千夏).
- Mechanism verified: the head-carried animated target of back hair is itself in front of the torso frontal plane
  when looking up (pelica 14 cm at 60 deg, laevat 29, 菲欧妮 80, 叶瞬光 41; 93 % of frames); MC2 teams (pelica,
  laevat; no BackKeep, game colliders only Neck/Spine2) follow it through; PMX with BackKeep planes (菲欧妮, 叶瞬光,
  千夏) stay behind but are pressed against the plane; 蕾米埃尔-白's 1-joint "+" chains without a plane are pushed to
  the front by backstops / colliders on the animated side.

## Fix (b) implemented: head look turn back of the springs' animated pose
- Native: SpringJoint.look_share (proto field 25), SpringBones.look_bone / look_neck (23/24); bake, validation,
  serializer, fingerprint; SpringPlan look_shares; `ModelState::CompensateLook` turns each joint's bone (subtree)
  back about its pivot by (its share - the share above) of the Head's turn against AllHead, before the animated poses
  are captured (also in the springs-off path). No look data / no head turn: bit for bit (SpringPhysicsTest 32/32
  with the change, recorded hash unchanged).
- Importer: `HairLook.java` (on by default, humanoid.json "hair_look": false), share = smoothstep((HeadPivotY -
  restTailY) / (0.5 x (HeadPivotY - LeftArmPivotY))), applied after GarmentSurface (profile keys unaffected);
  HumanoidImport / HumanoidSource / HumanoidMapping wiring; geo_model.proto fields. Verified through real importer
  dumps of the 7 models (/tmp/hc/pbn: the same numbers as the test's synthesized t0.5 shares).

## Results (back hair tails in front of the torso frontal plane: % frames, deepest cm; base -> t0.5 = shipped rule)
| model | I60 standing | I90 standing | W60 walk+run+jump | S60 seated | N60 nod |
|---|---|---|---|---|---|
| pelica (MC2) | 91 % 16.0 -> 0 | 92 % 23.2 -> 62 % 0.1 | 67 % 21.0 -> 0 | 91 % 16.0 -> 0 | 4 % 0.4 -> 0 |
| laevat (MC2) | 72 % 29.7 -> 0 | 84 % 39.2 -> 0 | 35 % 34.1 -> 0 | 72 % 29.7 -> 0 | 0 -> 0 |
| 蕾米埃尔-白 (PMX) | 99 % 10.2 -> 6 % 3.8 | 99 % 9.3 -> 97 % 16.9 | 52 % 22.5 -> 6 % 3.8 | 99 % 10.2 -> 6 % 3.8 | 61 % 11.8 -> 58 % 22.8 |
| 菲欧妮 (PMX) | 0 -> 0 (target 80 cm -> 0) | 0 -> 0 (131 -> 0) | 0 -> 0 | 0 -> 0 | 0 -> 0 |
(蕾米埃尔's 3.8 cm = a front lock Ctr_F_Hair_02+ already 3.8 cm in front at rest, I0.) Other variants: by pivot
(f1) only halves; tail ramp over the whole drop (t1) leaves laevat I90 67 % 17 cm. Full tables: results/, run
`python3 looksum.py results/base results/f1 results/t0.5 results/t1`.

## Fix (a) implemented: keep side for head-carried joints (kFixKeepSide, bit 21 = 2097152, default on)
- Joints in the look bone's subtree (models with look data only; SpringPlan::keep_side) go back out of a capsule
  collider, the bone push and the backstop (default springs `collide()`, island `collide_backstop`) on the side their
  tail was on at the step's start (default: tail.current; island: kStart) instead of the animated side. Island point
  contacts (kFixMagicaContacts) were already own-side. Off: YSM_SPRING_FIX=417792. No look data: bit for bit.
- 3.1蕾米埃尔-白 with (b) t0.5 -> + (a) (k0.5): I90 97 % 16.9 cm -> 7 % 5.0 cm (worst = the front lock that is
  3.8 cm in front at rest); N60 58 % 22.8 -> 58 % 12.1 cm (base 61 % 11.8: the nod's look-down half lets side
  locks fall forward over the shoulders, the plane metric counts that too); everything else unchanged. Kept.

## Look down: only the look up is taken back (final rule)
- With the head's whole turn taken back, 3.1蕾米埃尔-白 looking down 45 degrees got worse (3.8 -> 17.5 cm in front, the
  target 5.2 cm in front): its long "+" bones hang from pivots high on the back of the skull, which a look down moves
  forward; hung straight from there they cross into the neck. CompensateLook now takes back only the look up (the
  turn's rotation vector component about the neck's side axis, when it looks up); looking down, aside or tilting
  stays as animated. Real importer dumps (/tmp/hc/pbn, HairLook) + this rule ("new2"): 蕾米埃尔-白 D45 6 % 3.8 cm
  (= the front lock as at rest), N60 61 % 11.8 -> 25 % 3.8 cm; every other cell as before (table below).
- Unit test SpringPhysicsTest.LookingUpLeavesHairBelowTheHeadHangingFromTheNeck (60 up: hangs from the neck; 60 down:
  as animated).

## Jitter A/B (real importer dumps, final natives; /tmp/cj/runs.sh main-rate only, cmp.py)
jbase = old dumps (no look data) vs jnew = HairLook dumps, same binary, 7 models: restless / severe per condition
unchanged (W60 4/0, W65 4/0, W144 5/0, SIT 3/1, IDLE 2/0 both), summed worst rms identical, walk > 8 Hz median
17.8 -> 16.6 mm (蕾米埃尔-白 20 -> 14). Pose hashes differ where head-carried joints touch a collider or backstop
(keep side changes the push side; pelica, laevat, 千夏 identical). Rest shape: 3.1蕾米埃尔-白 only, 3 joints moved at
rest (Ctr_R_HairB_09 109 mm, its "+" 101 mm, Ctr_B_HairA_12+ 40 mm; sag from the animated tail 160 -> 84, 47 -> 79,
52 -> 17 mm): keep side settles them on their own side of their backstops instead of across.

## Commits (pelica identity)
- native-merge 384d6448 (springs: look turn back + kFixKeepSide, proto/bake/serializer, replay script, unit test;
  SpringPhysicsTest 33/33, recorded hash unchanged).
- ysm-merge-hm ba41ac9a (HairLook + wiring + geo_model.proto); natives copied to src/main/resources/META-INF/native
  (git-ignored there).
- port121 7a4ff981 (same parser files + proto, natives committed).
- Natives built 18:01 / 18:05 from 384d6448: libysm.so 512c7943b773fcd634a53c7934b0ab88, ysm.dll
  d1c9befb3933716c7346c80446a7c961.
- CONVERTED_CACHE must be bumped by Main (springs output gains look shares).

## Reproduce
Scripts here (copies of /tmp/hc): `dump.py <out> <classes or -> models` (stripped dumps; HairLook classes were in
/tmp/hc/cls: javac of protoc+quickbuf geo_model sources + the parser files), `look.sh <pb dir> <out> models`
(RUNS=I0 I30 I60 I90 D45 W60 S60 N60), `looksum.py <dirs>`, `hairinfo.py <pb>`, `jit.sh <tag> <pb dir> models` +
`/tmp/cj/cmp.py`. Results: results/ (base = before, new2 = shipped), jitter-ab.tgz (jbase / jnew).

## Left open
- The back-plane metric counts strands that fall forward over the shoulders as "in front" (3.1蕾米埃尔-白's front
  lock Ctr_F_Hair_02+ sits 3.8 cm in front at rest; nod 25 %); front hair swinging into the chest when looking down is
  not measured and stays as animated (only the look up is taken back).
- The original H1-H5 hair contact plan (fitted body capsules, face plane, part metric) was not started (re-scoped).
