# EfLocoBugs (2026-12-06): Endfield gun mis-orientation + boat/seat float

## Findings
- EndfieldLocomotion is import-time only (format/parser) and runs for every humanoid (PMX too); runtime loco
  (LocoDriver/LocoFollow/PlayerMainPredicate) and the whole importer are identical hm vs port (format/ differs only in
  TextureAtlas/ModelFileWriter; runtime diffs are NeoForge API only).
- Gun: real m17 import (MotionProbe over hm build classes) of avywen from the port-branch blobs (vrm 98024eac, static
  605332b9 = stock index, overlay ad732b55, humanoid 90fd073c): every static-set step applies (tac reference replaced
  190, humanmega/loco/prone/earlier ok, overlay tac:hold/aim/melee copies superseded). Final set with the static base vs
  the same model forced to a generated base (= sweetpie/PMX path): bone protos identical except 6 crossbow hold/use
  locators + bfm:dive Root (+ swim/swim_stand missing in the static set -> builtin fallback). Same with the v15 VRM and
  the v20.1 package humanoid.json. => no static Nov-18 clip survives into the gun holds on m17; cause NOT found offline.
  Open lead: YSM sends the SERVER's converted container to clients (ServerAssetTransfers model chunks): a server still on
  an old jar keeps old conversions of server-side models (asked Main/user). Decisive evidence: the user's latest.log
  "[YSM] tac reference, avywen", "motion defaults", "overlay clips superseded" lines.
- Seats (real, all humanoids, worse on Endfield): no import had boat/ride/ride_pig -> builtin default clips (AllBody
  -3 px for 12-px legs); sit -> StagePlayback stage:seat_* whose AllBody height the stage rules strip -> body at standing
  height. Seat point (lowest pelvis/upper-thigh vertex) vs the vanilla 0.6-block vehicle attachment, before:
  boat avywen +0.21 pelica +0.29 sweetpie +0.21 liu +0.20; seat_low +0.36/+0.46/+0.37/+0.35 (minecart, Create seat,
  mod chairs: all "low" since rider y - vehicle y < 0.42); ride +0.05/+0.14/+0.07/+0.05.

## Fix (hm 9e03871d, port b569a5a): MotionRulesSeat via ImportMotionDefaults.rules
- stage:seat_<size>_{in,loop,out}: AllBody position drop so the seat point rests at 0.6 block (in/out by thigh bend),
  repaired hashes -> shipped overlay copies (canonically = old rule clips) give way.
- boat / ride / ride_pig added as replace rule clips: builtin poses, drop set per body (static sets get them too).
- After (tools/verify.py, independent FK): avywen boat +0.01 ride 0.00 pig 0.00 seats 0.00; pelica +0.03 / 0.00 /
  0.00 / +0.01..0.02; sweetpie +0.03 / 0.00 / 0.00 / +0.01..0.03; liu 0.00 everywhere.
- Rule output changes: CONVERTED_CACHE bump needed (not bumped). Port not compiled (pure parser, identical files).
