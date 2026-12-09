# Skirt tearing: 米砂, 洛瑟拉一/二形态, 叶瞬光皮肤 / -白, 璐璐卡 (agent Tear, 2026-11-28)

## Question
These models score huge worst hem stretch (`st`) in /tmp/nx with the default springs. Does the mesh really tear between
the skirt strands?

## Method
- Same replay as /tmp/nx: native ReplayClothMetrics, 65 fps walk and run, 60 fps with a hitch, and seated.
  - Importer: ysm-merge-up af03f662 classes, then this fix.
  - Tools and pbs: /tmp/tear (`dump.py`, `replay.py`, `pbpatch.py` for what-if edits of the springs).
- `st` is hem.py's metric: the worst single edge of the hem triangles over the run, as % over rest length.
  - "Hem" is the lowest 15% of each strand's region, which includes anything hung below that strand.
  - Rest edges are at least 2 mm long, so one 2-4 mm sliver can score thousands of %.
- Added real-mesh measures:
  - torn: rest area of lower-body triangles with an edge past 2x its rest length, mean over the run (cm2).
  - el: worst edge growth in cm.
  - Split per part (skirt / ribbon / cape) and per strand pair.
- Renders: software rasterizer of the skinned mesh, stretched triangles in red.
  - /tmp/tear/img/*_views.png, *_zoom.png, 13.d_stand*.png, 19_stand_both.png.
  - The images are scratch: copy any you want to keep.

## Verdict per model (default springs, w65 run)

| model | what `st` measures | real? | skirt itself | cause |
|---|---|---|---|---|
| 米砂 (5335%) | 2 mm edge in the floor-length ribbons 左/右qd1/qd2 (带), hung from the skirt tips | real but local, not a skirt tear | torn 3 cm2, el 2.9 cm | Ribbon mesh lies ~11 cm off its bone line; single joints bend up to 67 deg, so rigid weight rows open into creases near the floor (ribbons torn 1089 cm2, el 13 cm). |
| 洛瑟拉一形态 (2954%) | skirt (裙子/裙子内) | REAL tear between strands | torn 3500 of 15500 cm2, el 29 cm | See below. |
| 洛瑟拉二形态 (2954%) | skirt | REAL | torn 5187 cm2, el 29 cm | Same as 一形态. |
| 叶瞬光皮肤 / -白 (2781 / 2202%) | skirt q_* (ruffled) | REAL, moderate | torn 1094 / 975 cm2, el 10.7 / 9.5 cm | See below. |
| 璐璐卡 (1059%) | the cape (披肩/披风, sleeve chains 左/右袖子), not the skirt | real, visible, cape only | skirt torn 66 cm2, el 9.5 cm | The cape is modelled spread over A-pose arms; the sim lets it drop, so the sleeve parts pull away from the back (cape torn 4500 cm2, el 20 cm, red even standing). Left for later. |

Causes of the two real skirt tears:
- 洛瑟拉 (long tight tube skirt, 16 columns, side slit):
  - The thigh shoves front column スカート_0_1 forward by up to 65 cm while the centre column 0_0 stays.
  - The front and back columns carry tight deep swing limits (SwingLimits), so a pushed column swings as a rod.
  - Without leg colliders `st` drops 2954 → 872; without deep limits it drops to 769, but between-legs rises 2.0 → 6.0.
- 叶瞬光: the deep-limited front panels (q_*_14 / 0 / 1) stay while the free side panels trail ~25 cm in the run.
  - The skirt shears at the front/side boundary.
  - A ruffle fold also stretches ~2 cm even standing.

Root cause for both: neighbouring PMX skirt strands are never linked in the default springs.
- AntiClip's hem links (anti_clip_hem_links) need one spring chain per strand, and so does the native level stepping.
- MmdPhysics groups joints by collider list, so a PMX strand spans several chain indices and the links never fire.

## Fix (YSM ysm-merge-up pelica-up, CONVERTED_CACHE pelica.74)
`SkirtLinks`, a new opt-in humanoid.json knob, off by default; output without it is byte-identical to before.
- `"skirt_links": true`:
  - Finds the skirt strands: torso-hung, reaching below the hips, sharing ≥10 vertices, ≥3 per piece.
  - Orders them round the legs and links each to the next one that shares vertices (stepping over ≤2 strays such as 叶瞬光's bow).
  - Gives each linked strand one chain (the union of its colliders).
  - Adds level links: stretch `"skirt_link_stretch"` (default 0.12), compression 0.6, no link points.
  - Linked joints with no limit get AntiClip's 100 deg cone.
- `"skirt_links": "cone"`: also replaces the swing limits of the joints below each strand's top with that cone.
- Tested by patching the pbs first, then real dumps with the new importer.

Before → after (w65; sit = seated reversals/s; bt = between-legs joints per frame; hf = walk/run >8 Hz swing, deg):

| model | humanoid.json | st | torn cm2 | el cm | hf walk/run | bt | sit rev |
|---|---|---|---|---|---|---|---|
| 洛瑟拉一形态 | `"skirt_links": true` | 2954 → 546 | 3500 → 263 | 29 → 5.9 | 5.37/6.04 → 5.01/5.91 | 1.99 → 1.29 | 0.02 → 0.01 |
| 洛瑟拉二形态 | `true`, `"skirt_link_stretch": 0.3` | 2954 → 594 | 5187 → 967 | 29 → 5.8 | 5.38/5.99 → 6.46/7.82 | 0.70 → 0.02 | 0.01 → 1.03 |
| 叶瞬光皮肤 | `"cone"`, `0.5` | 2781 → 1020 | 1094 → 437 | 10.7 → 9.3 | 5.67/6.11 → 4.50/4.97 | 0.11 → 0.33 | 0.00 → 0.09 |
| 叶瞬光皮肤-白 | `"cone"`, `0.5` | 2202 → 1072 | 975 → 450 | 9.5 → 9.5 | 5.74/6.20 → 4.43/4.87 | 0.11 → 0.41 | 0.09 → 0.00 |

Notes on the settings:
- 洛瑟拉二形态 at the default 0.12 does better on stretch (541 / 362 cm2) but bounces seated (14.6 rev/s, 0.78 deg/frame). Hence 0.3; its run jitter rises.
- "cone" on 洛瑟拉 flips the front up (60% of the run), so 洛瑟拉 stays on true.
- 叶瞬光 at stretch 0.12 has seated jitter of 3-6 rev/s in both modes.
- Flips are unchanged everywhere (叶瞬光's are the tail w_0_1, as before).
- 60 fps with hitch: between-legs 3.2 / 4.4 / 5.4 → 0.6 / 0.1 / 1.4.
- Seated thigh contact rises: 洛瑟拉 inside-thigh while seated 10 → 17 (一) and 1.2 → 11 (二) joint-frames.

## Patch entries (humanoid.json; keep the existing "cloth_colliders": true)
- 鸣潮_洛瑟拉-一形态: `{"cloth_colliders": true, "skirt_links": true}`
- 鸣潮_洛瑟拉-二形态: `{"cloth_colliders": true, "skirt_links": true, "skirt_link_stretch": 0.3}`
- 叶瞬光皮肤: `{"cloth_colliders": true, "skirt_links": "cone", "skirt_link_stretch": 0.5}`
- 叶瞬光皮肤-白: `{"cloth_colliders": true, "skirt_links": "cone", "skirt_link_stretch": 0.5}`

## Open
- 璐璐卡's cape: needs its sleeve chains to follow the arms, or links across the cape (capes are outside SkirtLinks' rule). Not done.
- 米砂's ribbons: need a per-joint bend cap on long ribbon chains. Not done.
- 洛瑟拉二形态: the trade-off between seated bounce and run jitter at 0.3.
- Nothing is verified in game. Link compression 0.6 and the stretch values were tuned on these four models only.
