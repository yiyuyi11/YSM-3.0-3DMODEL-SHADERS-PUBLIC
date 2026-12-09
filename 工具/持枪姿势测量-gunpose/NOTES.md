# GunPose (2026-12-06): "终末地模型的持枪姿势是不是有问题" — findings and fixes

Agent GunPose. Scratch /tmp/gp (models, dumps d11 / d14 / dfix, shots, shots-fix). Tools here in `tools/`.

## Harness
- `tools/probe.sh <m11|m14|fix> <model folder> <out>`: the real import (MotionProbe: clips.tsv, bones.tsv, generated
  main.json, model.json, mesh.bin, import log) + RuleProbe (rules.json, classic.json). m14 = hm e3e13163 build classes
  (snapshot /tmp/gp/cls14 + build/resources/main + the r23 jar's ysm_motion_defaults/), m11 = a47aaf7b's FaceLayer,
  ImportMotionDefaults, MotionRulesStageJump, RawModelAssembler compiled over them, fix = the working tree's changed files.
- `tools/finalset.py <probe dir> <model folder> <final.json>`: the set YSM plays rebuilt as JSON (static or generated
  base, rule clips merged, the model's overlay merged), every clip checked bone proto by bone proto against the real
  import (MotionProbe json compile): pelica / chen / 刘莳 0 unmatched bones.
- `tools/gunsim.py`: the runtime offline (v20sim) with a TACZ gun: main (tac:<state>), ysm_air_legs / ysm_air_arms
  (StagePlayback ported; variant m11 = no mirror, m14 = mirror every other takeoff, fix = this round's runtime),
  hold_mainhand (TacCompatInner's choice), parallel layers. Fixed v20sim's transition start (Java copies the bone's last
  committed pose, not this frame's earlier controllers: the "apex pop" seen first was a harness artifact).
- `tools/gunsheet.py <shots> <model> <class> label=dump ...`: stand, aim, walk, run, crouch, 2 jumps (up, fall, landed
  +0.1 / +0.6 s), prone, crawl; rows side / front per label; json with clips, muzzle yaw / pitch, left palm to handguard.
  `tools/jumptrace.py` (muzzle per frame through jumps), `tools/closeup.py` (upper-body close-ups),
  `tools/proneik.py` (prototype of the prone left-hand IK, not run yet).
- Models: pelica, chen from the shipped repo (v20.11 = m14 package: VRM, static main.animation.json, overlay), 刘莳 (PMX)
  from refs/v20/pkg with the shipped humanoid.json.

## Findings
- m11 vs m14: every gun clip identical (pelica, chen, 刘莳); only the 8 stage:*_r images and parallel3 differ.
- Endfield vs PMX: no data difference; the same defects on all three (the gun clips' structure is the same: HumanMega
  generated base + rule / overlay channels).
1. Jump (since v20, all models): with a gun, ysm_air_arms plays stage:held_air_up / held_air_fall, which key UpBody /
   AllHead / Head and REPLACE the gun hold's chest twist (UpBody yaw 32.7) and head: the gun swings up to 47.6 deg to the
   model's left and 17.5 down in the air; m12's mirror makes every other jump reach 50.0 deg and stay 49.8 deg off at
   landing (the mirrored fall clip). Same with aiming.
2. Sprint carry tac:run:rifle / rpg (all models): MotionRules pose_patch (the user's classic_arms) restores the classic
   arms and hands but leaves HumanMega's RightHandLocator, which turns the gun for HumanMega's hands: left palm 12-14 cm
   off the handguard, muzzle swinging 63-108 deg yaw per stride. With the classic locator: 1.4-1.6 cm, = classic clip.
3. Prone lying still (tac:climbing:<class>, user's gun_ref "0.32 of the lying idle less the aim" on each arm joint):
   left hand 30 cm off the gun, gun 24 deg right / 14 deg up; aiming (ADS) on every model but pelica (coherent's girdle
   clamp, skipped for pelica by name) the left hand stays 16 cm off. Crawl: the left hand planting is the HumanMega
   crawl's own (source mocap), not a defect.
4. pelica's stock vs 刘莳: the stock butt is 0.8 / 2.3 cm (hold / aim) from the body surface on pelica, 0.9 / 2.1 cm on
   刘莳, 0.6 / 2.4 cm on chen: no retarget offset; nothing to fix.

## Fixes (hm + port, same diff)
1. StagePlayback.armFactory: with a TACZ gun the held-air torso clip plays as LAYER_RELATIVE over the hold
   (gunLayers: GUN_SHARE 0.15 of its turn since its first key, cap 3 deg per bone) and never as its mirror image; the
   legs still alternate. Runtime only (no cache change).
2. MotionRules.classicArms: the hand locators come with the classic hands where the classic clip keys them (only
   tac:run:rifle / rpg differ on the three models). Rule output changes: CONVERTED_CACHE bump needed.
3. Prone (second round): new MotionRulesGunGrip, run by ImportMotionDefaults.rules after MotionRules.clips, on
   tac:climbing:<class> (both ends of every key's aim mix) and tac:climb:<class> (aim end only; the crawl's own left
   hand stays planted as the reference crawl does): relaxed end, the right hand turns about the wrist so the barrel
   (RightHandLocator -y) lies on the aim end's line 10 deg lower; then a two-bone IK of LeftArm / LeftForeArm (elbow kept
   on its side, twist bones keep their local turns) and the LeftHand turn put the left palm where the generated clip
   (HumanMega prone aim, solved onto the TACZ anchor) holds it in the gun's frame at the same phase. Keys written back
   as gun_ref's aim mix (4 decimals). Rules.repaired: clip name -> canonical hash of the clip before; RawModelAssembler
   passes it to overlayAnimation -> ImportMotionDefaults.withoutSuperseded(text, repaired), which drops the shipped
   overlay's copy when it is that form (the overlays merge exactly those arm channels).
   coherent's girdle clamp on the gun clips is no longer applied (MotionRules.GIRDLE_KEPT removed; MotionRules.girdle
   kept only so MotionRulesGunGrip can rebuild the clamped form the shipped overlays carry, + RuleKeyJumps.fix as the
   scripts ran it): on every model but pelica (by-name exception) it turned the girdle -98.5 -> -24 and dropped its
   slide, putting the gun's grip 10.9-11.3 px from the left shoulder with 10.2 px of arm (unreachable: the aim missed by
   13-15 cm before, 4-6 cm with the IK alone); every model now keeps the generated girdle as pelica did. The repair map
   covers every tac:climbing:* / tac:climb:* clip the clamp changed (fire, reload, draw, per-gun draws: 81-83 overlay
   copies dropped per model), so those show the HumanMega girdle too.

## State (2026-12-06)
- Commits (pelica, not pushed): round 1 hm dab6ed92 / port 6b3a371 (StagePlayback + MotionRules sprint locators);
  round 2 hm 807acdc1 / port e69c659 (MotionRulesGunGrip, MotionRules, ImportMotionDefaults, RawModelAssembler). Port
  compiled once: `bash ./gradlew portCoreJars --offline --no-daemon` under heavy.sh, BUILD SUCCESSFUL 47 s, build/ and
  .gradle/ deleted.
- Verification (offline only, nothing in game): real import (pelica, chen, 刘莳, 小刻) with the fix classes, final sets
  rebuilt with 0 unmatched bones; pelica changes 8 clips vs m14 (tac:run:rifle / rpg, the 6 class prone clips),
  others 82-83 (+ the unclamped fire / reload / draw prone clips). Sim (gunsim "fix"): jump muzzle <= 50.0 / 17.7 ->
  <= 3.0 / 2.7; rifle sprint left palm 11.9-13.5 -> 1.4-1.6 cm; prone (tools/pronecheck.py, left palm to the
  generated grip place / rifle handguard anchor): lying relaxed 27.8-31.2 -> 2.5-3.8 cm (pistol 14-17 -> 0), muzzle
  (-24.5, 14.3) -> (1.4, -9.9); lying aim 13.3-15.0 (all but pelica) -> 0 (anchor 1.4-1.6); crawl aim 12.8-14.5 -> 0;
  crawling unchanged (planted left hand). Residual 2.5-3.8 cm relaxed = the relaxed shoulder ~0.3 px out of reach.
- Sheets: shots/before/<model>_<class>.png (m11 vs m14), shots/after/<model>_<class>.png (round 1: m11 / m14 / fix),
  shots/after2/<model>_<class>.png (round 2: m14 / fix rows with prone aim and crawl aim tiles; pelica, chen, 刘莳 —
  小刻's sheets were not rendered, its numbers are from pronecheck) + json. /tmp/gp scratch deleted (disk).
- CONVERTED_CACHE: bump needed (rule output); not bumped here (Main's call).
- Harness: probe.sh fix runs GunRuleProbe (tools/java, compiled to /tmp/gp/gprobe); finalset.py drops the overlay
  clips the import log names as superseded.

## Round 3 (2026-12-06): "still wrong" on 1.21.1, screenshot = avywen (rabbit ears, lance on the back)
- Port runtime on the gun path = hm apart from NeoForge API calls; port jar (c28695ac) resources = hm's; TACZ 1.20.1/1.21.1
  GunItemTransforms byte-equivalent; Endfield and PMX hand locators same rest; no VRM/PMX branch in the runtime gun path.
- m15 import of avywen (VRM) and 刘莳 (PMX) give identical gun behaviour: level view -> muzzle level/forward. The hold follows the
  view pitch ~1:1 (Arm group -0.75*hp + UpperBody -0.2*hp + MHead), unclamped upward: +75 view -> rifle +86, +85..90 -> past
  vertical, tipped back over the head; downward clamped ~-46 (Arm min(...,20)) with up to 37 deg sideways drift.
- Screenshot reproduced two ways: (a) view far up with a level camera; (b) F5 front camera low (looking down 35-55) with the gun NOT
  following the view. (b) would be a runtime bug not found offline; Main asked the user (camera, crosshair, does it change with pitch).
- Fix (a), hm 83f812a3 / port c19ccb8: MotionRulesGunPitch, tac:hold:<class> + tac:melee:<class> Arm channel reads the view pitch
  through a soft stop (as given to 25, easing to 45 at 65+). Overlay copies (canonically identical to the old rule clips) dropped via
  Rules.repaired. Verified (avywen, 刘莳; d2/ probes): rifle +57/-49, pistol +55/-56, rpg +42/-41 at +-90; level 0; aim unchanged
  (+79 at 90). Port portCoreJars compiled OK. Needs CONVERTED_CACHE bump (Main).
- Tools: /tmp/gp/persp.py (perspective F5 renders), /tmp/gp/pitchlim.py (prototype) - scratch only.
- Binding check (Main's ask): avywen/pelica/chen VRMs have no weapon sockets under the hands (Bip001_R_Hand children: fingers +
  corrective_Wrist_R_tz_minus/plus only; hand nodes identity). RightHandLocator = child of RightHand with zero rest on both avywen
  and 刘莳 (刘莳's RightHand hangs under 右手捩). Same hold pose: locator world rotation avywen vs 刘莳 differs 0.01 deg; locator vs
  hand 4.23 deg on both. No socket binding anywhere (HumanoidMapping skips socket/weapon/attach names). Binding is not the cause.
- /tmp/gp (symlink) and /tmp/gp2/{probe,res,persp.py,pitchlim.py} were removed by a cleanup; d2/ (avywen, 刘莳 m15+limit dumps),
  cls/, cls2/, models/ remain in /tmp/gp2.
- User: "arm forward, barrel points left" + "looks down by default". Causes (both template, VRM and PMX alike):
  1. tac:hold:rifle / tac:aim:rifle UpperBody yaw ((ysm.head_yaw>0)?(-ysm.head_yaw+35.1606):(35.1606)) = one-way: head right of the
     body (ysm.head_yaw<0, vanilla lag up to 50) -> gun stayed along the body, left of the view. Now (-ysm.head_yaw+35.1606) both ways.
  2. Standing holds: chest lean + Head keys left the head 4.9 deg below a level view; Head X lifted 4.9 outside the prone branch.
  hm 9b4e59b6 / port a184d14 (MotionRulesGunPitch.limit(rules, generated)). Verified avywen + 刘莳: rifle hold/aim view yaw +-60 ->
  gun +59/-58 (was +59/0); head at level +0.4 (hold rifle/pistol/rpg), aim -4.5 cheek weld; gun level 0.5/-0.2; pitch +75 -> 55.
  Overlay copies of tac:hold:{rifle,pistol,rpg}, tac:melee:*, tac:aim:rifle superseded. Port portCoreJars OK. Needs CONVERTED_CACHE bump.
