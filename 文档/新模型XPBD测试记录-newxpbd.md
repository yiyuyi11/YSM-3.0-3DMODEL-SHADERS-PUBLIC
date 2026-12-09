# XPBD cloth island for the 32 new models (v19.51): measurements and humanoid.json patch (NewXpbd, 2026-11-28)

Package `r2:cloude/终末地角色-YSM完整交付v19.51-全量含92个模型-20261127.zip`. The jar does not change. The patch
only adds keys; every existing key stays (`cloth_colliders`, `stockings`).

## Result

`/tmp/sf/full31/patch52.json` (folder -> keys to set) turns the island on for **5 of the 32** models:

| folder | keys |
|---|---|
| Kuro_卡萝原皮 | `"cloth_solver": "xpbd", "hip_cloth_contacts": true, "cloth_softness": 1.0` |
| 明日方舟：终末地_小刻 | `"cloth_solver": "xpbd", "hip_cloth_contacts": true` |
| 千夏_午后茶歇 | `"cloth_solver": "xpbd", "hip_cloth_contacts": true, "skirt_rings": true, "cloth_softness": 0.5` |
| 希希芙 | `"cloth_solver": "xpbd", "hip_cloth_contacts": true` |
| 菲欧妮 | `"cloth_solver": "xpbd", "hip_cloth_contacts": true, "cloth_softness": 1.0` |

No `skirt_float` anywhere. The other 27 models keep the default springs:
- 3 have no lower-body cloth (skipped).
- 24 were measured, and XPBD was not better on them.

Judgement calls, inside the patch:
- 千夏: at 60 fps its run is worse than the default springs (> 8 Hz 3.9 -> 6.1 deg). Seated, its front centre is slightly restless (2.9 reversals/s, at most 3.5 deg/frame; the default springs are still).
- 卡萝原皮: the worst hem edge at 60 fps rises (146 -> 232 %). The share of hem edges stretched > 50 % is unchanged in the run and rises 0.7-1.1 -> 1.5 % in the walk.

Close runners-up, left out of the patch (add them if the trade-off is acceptable):
- 阿比 `xpbd`: a clean win walking. Seated, one left side strand flails (12-28 deg/frame).
- 达妮娅-蓝色 `xpbd + cloth_softness 0.5`: walking clearly better. Seated, inside-thigh rises 10.4 -> 15.0 joints/frame and a back ribbon moves 7 deg/frame. At 60 fps the run's mean hem stretch is x2.1.
- Feys `xpbd`: penetration falls 19 -> 4 joints/frame. But its waist ornaments flip, and some hem strands flip in the 65 fps run.

## Method

- Natives: native-merge 97eb267, `build/linux-x64-release/modules/test/ysm-test`, md5 `342dda90`. A pinned copy is at
  `/tmp/nx/ysm-test`.
- Replay: SpringPhysicsTest.ReplayClothMetrics.
  - Walk/run: `YSM_SPRING_REPLAY_RATE` 65 and 60 for every config.
  - Robustness checks of the picks: 70, and 65 +- 5 (`YSM_SPRING_REPLAY_RATE_SPREAD`).
  - Seated: `YSM_SPRING_REPLAY_SIT=1.4`.
- Dumps:
  - Tool: GenGeoDump with the importer at ysm-merge-up af03f662 (= package jar 2cea5943, pelica.73) and the package
    jar on the classpath. Inputs are each model's PMX and `humanoid.json`, range-read from the v19.51 zip.
  - Configs: d = package `humanoid.json`; x = + `cloth_solver xpbd` + `hip_cloth_contacts`; xr = x + `skirt_rings`;
    xs = x + `cloth_softness 0.5`; xrs = xr + softness 0.5; xs1 / xrs1 = softness 1.0.
  - All four main configs (d, x, xr, xs) for 29 models. The softness 1.0 / rings + softness variants for the 15
    models that were candidates or borderline.
- Metric set, per Main: only the model's **lower-body skirt/coat strands** count for flips, > 8 Hz, hem stretch and
  the seated metrics. The set is built in `/tmp/nx/lower.py` and written to `sets/<n>.lower.json`:
  - start from the island's cloth joints (from the x/xr dumps);
  - keep chains that hang below the hips and are not hung from the head, arms or legs;
  - the chain starts at the waist (root <= 15 cm above the hips), or reaches >= 15 cm below the hips (coats, capes);
  - drop any joint with a wing / hair / tail / sleeve / chest / spine-ornament / butt / bag / bottle bone in its
    ancestry.
  - This removed 蕾米埃尔's wings, the tails of 希希芙 / 小刻 / 姬瑟贝露 / 璐璐卡 / 阿比, sleeves, butt bones, leg
    ties, 叶瞬光's bag, and 小刻's chest ribbon.
- Metrics (the table uses the same names):
  - in: the log's inside-a-thigh deeper than at rest by > 1 cm, in joints per frame (all bones below the hips).
  - lg: set tails deeper in a leg capsule than their animated place by > 1 cm, joints per frame.
  - cr: crossing frames deeper than 1 cm, %.
  - st: worst hem edge stretch in the run, %. The robust variants, p90 edge and share of edges > 50 %, are in
    `results.jsonl`.
  - hf: walk/run amplitude above 8 Hz, deg.
  - fx: walk/run flips *in excess of the default springs'*. Per strand: frames with the tip above the root or a
    joint more than 90 deg off its animated direction. Shown as mean over the strands of max(0, share - default
    share), % of strand-frames; static offsets drop out.
  - seated: reversals/s, mean settled turn (deg/frame), the largest joint's turn, and inside-thigh joints per frame.
- Gates (`/tmp/nx/decide.py`), which must hold at both 65 and 60 fps:
  - penetration lower: lg <= 0.7x default, and in <= 1.1x + 0.1;
  - no new deep crossings (+1 point at most);
  - worst hem stretch <= max(1.25x, +30);
  - hf <= max(1.25x, +1 deg);
  - flips in excess <= 2 %;
  - seated: turn <= max(1 deg/frame, 2x default), reversals <= max(10/s, default + 3), and no joint above
    5 deg/frame.
- Among passing configs: lowest penetration, then stretch.

## Table

Each cell reads in / lg / cr / st / hf walk·run / fx walk·run. The seated cell reads reversals/s / mean turn / max
joint turn / in. Each model has a default row and the chosen config's row; for rejected models, the closest XPBD
variant.

| # | model | lower-body set | decision | config | 65 fps | 60 fps | seated |
|---|---|---|---|---|---|---|---|
| 00 | 3.1蕾米埃尔-泳装 | 270 | **default** | default | 16.0 / 3.32 / 0 / 168 / 8.6·9.2 / - | 21.7 / 8.57 / 0 / 177 / 2.3·3.2 / - | 0.0 / 0.00 / 0.0 / 11.1 |
|  |  |  |  | xpbd | 11.3 / 1.04 / 12 / 1060 / 8.7·15.9 / 43.2·59.9 | 11.0 / 1.12 / 13 / 1109 / 7.7·13.4 / 43.8·55.4 | 28.0 / 9.12 / 49.8 / 11.5 |
| 01 | 3.1蕾米埃尔-白 | 80 | **default** | default | 7.8 / 3.24 / 0 / 44 / 2.4·3.3 / - | 10.1 / 4.22 / 0 / 31 / 1.6·2.4 / - | 0.0 / 0.00 / 0.0 / 5.3 |
|  |  |  |  | xpbd+rings | 5.4 / 0.13 / 0 / 445 / 15.9·15.7 / 20.9·23.0 | 5.7 / 0.09 / 0 / 381 / 13.5·16.1 / 22.1·21.5 | 24.9 / 22.47 / 81.0 / 4.8 |
| 02 | 3.1蕾米埃尔-黑 | 52 | **default** | default | 50.5 / 2.56 / 0 / 47 / 10.0·10.6 / - | 48.0 / 3.56 / 0 / 27 / 1.0·2.4 / - | 0.1 / 0.00 / 0.0 / 51.0 |
|  |  |  |  | xpbd+rings | 53.1 / 3.36 / 0 / 154 / 26.6·28.9 / 3.1·10.3 | 49.5 / 2.97 / 0 / 93 / 26.2·27.4 / 0.8·0.0 | 42.7 / 44.06 / 79.6 / 55.0 |
| 03 | Feys | 292 | **default** | default | 19.3 / 3.88 / 0 / 575 / 12.1·13.1 / - | 20.5 / 3.94 / 0 / 519 / 2.7·3.1 / - | 2.5 / 0.34 / 7.3 / 18.0 |
|  |  |  |  | xpbd | 4.3 / 0.08 / 0 / 633 / 12.4·10.2 / 4.8·5.1 | 4.6 / 0.16 / 0 / 647 / 3.9·3.5 / 7.4·6.9 | 4.1 / 0.04 / 0.9 / 2.0 |
| 04 | Kuro_卡萝原皮 | 265 | **xpbd+soft1** | default | 5.3 / 2.68 / 0 / 220 / 6.2·7.2 / - | 11.2 / 4.36 / 0 / 146 / 1.9·2.3 / - | 0.0 / 0.00 / 0.0 / 15.6 |
|  |  |  |  | xpbd+soft1 | 1.6 / 0.10 / 0 / 248 / 2.2·2.6 / 0.0·0.0 | 4.4 / 0.70 / 0 / 232 / 1.7·2.1 / 0.0·0.0 | 0.4 / 0.00 / 0.0 / 12.0 |
| 05 | 少女前线2：追放_芙铃_忻跃阳炎-P1 | 0 | **default** (shirt hem only) | default | 4.9 / 0.58 / 0 / 148 / 6.5·7.7 / - | 4.3 / 0.73 / 0 / 286 / 4.6·4.9 / - | 0.0 / 0.00 / 0.0 / 4.1 |
|  |  |  |  | xpbd+rings | 2.6 / 0.00 / 0 / 817 / 12.9·23.5 / 6.9·22.4 | 2.6 / 0.00 / 0 / 474 / 7.0·7.3 / 1.7·3.1 | 44.5 / 4.37 / 29.1 / 2.5 |
| 06 | 少女前线2：追放_芙铃_忻跃阳炎-P2 | 0 | skip: no lower-body cloth | - | - | - | - |
| 07 | 少女前线2：追放_芙铃_忻跃阳炎-P3 | 0 | skip: no lower-body cloth | - | - | - | - |
| 08 | 明日方舟：终末地_小刻 | 134 | **xpbd** | default | 32.3 / 3.37 / 0 / 327 / 9.1·10.2 / - | 28.9 / 2.46 / 0 / 347 / 3.0·3.0 / - | 0.0 / 0.00 / 0.0 / 39.8 |
|  |  |  |  | xpbd | 21.2 / 0.13 / 0 / 323 / 7.3·8.2 / 0.0·0.0 | 21.5 / 0.05 / 0 / 348 / 1.8·2.2 / 0.0·0.0 | 0.6 / 0.01 / 0.1 / 29.5 |
| 09 | 伊芙琳 | 27 | **default** | default | 0.5 / 0.00 / 0 / 208 / 3.2·2.7 / - | 0.5 / 0.00 / 0 / 145 / 1.3·1.7 / - | 0.0 / 0.00 / 0.0 / 1.0 |
|  |  |  |  | xpbd+rings | 0.5 / 0.00 / 0 / 198 / 7.6·6.9 / 0.5·0.0 | 0.5 / 0.00 / 0 / 164 / 4.2·4.8 / 0.0·0.0 | 0.0 / 0.00 / 0.0 / 1.0 |
| 10 | 克莱妲原皮 | 56 | **default** | default | 0.1 / 0.00 / 0 / 64 / 6.6·7.3 / - | 0.1 / 0.00 / 0 / 60 / 1.7·1.7 / - | 0.0 / 0.00 / 0.0 / 0.0 |
|  |  |  |  | xpbd+soft0.5 | 1.0 / 0.00 / 0 / 70 / 5.8·7.5 / 0.0·0.0 | 1.0 / 0.00 / 0 / 102 / 2.6·2.9 / 13.3·15.3 | 4.4 / 0.01 / 0.2 / 0.0 |
| 11 | 克莱妲衣装濯浪焦点 | 0 | skip: no lower-body cloth | - | - | - | - |
| 12 | 千夏_午后茶歇 | 133 | **xpbd+rings+soft0.5** | default | 52.5 / 27.32 / 0 / 393 / 8.7·9.8 / - | 54.3 / 30.21 / 0 / 299 / 3.4·3.9 / - | 0.0 / 0.00 / 0.0 / 53.8 |
|  |  |  |  | xpbd+rings+soft0.5 | 38.7 / 16.90 / 0 / 205 / 2.5·5.4 / 0.0·1.5 | 38.7 / 17.29 / 0 / 249 / 2.4·6.1 / 0.0·0.5 | 2.9 / 0.22 / 3.5 / 40.8 |
| 13 | 叶瞬光皮肤 | 280 | **default** | default | 3.7 / 0.77 / 0 / 2781 / 5.7·6.1 / - | 6.3 / 2.58 / 0 / 1924 / 2.7·2.4 / - | 0.0 / 0.00 / 0.0 / 2.8 |
|  |  |  |  | xpbd+soft0.5 | 0.5 / 0.25 / 0 / 1470 / 11.1·13.5 / 49.4·50.6 | 0.7 / 0.32 / 0 / 1448 / 9.2·8.3 / 51.2·45.3 | 15.8 / 0.32 / 4.1 / 0.0 |
| 14 | 叶瞬光皮肤-白 | 280 | **default** | default | 3.9 / 1.02 / 0 / 2202 / 5.7·6.2 / - | 5.4 / 2.14 / 0 / 2000 / 2.5·2.3 / - | 0.1 / 0.00 / 0.0 / 0.9 |
|  |  |  |  | xpbd+rings | 1.2 / 0.29 / 0 / 1544 / 4.4·15.6 / 2.8·30.4 | 1.6 / 0.25 / 0 / 1641 / 4.7·19.8 / 8.3·38.8 | 11.2 / 1.51 / 59.9 / 1.0 |
| 15 | 希希芙 | 108 | **xpbd** | default | 3.9 / 0.08 / 0 / 107 / 8.7·9.7 / - | 5.3 / 0.29 / 0 / 146 / 1.9·2.4 / - | 0.0 / 0.00 / 0.0 / 2.0 |
|  |  |  |  | xpbd | 1.3 / 0.00 / 0 / 39 / 4.2·4.8 / 0.0·0.0 | 1.4 / 0.00 / 0 / 49 / 0.8·1.4 / 0.0·0.0 | 0.0 / 0.00 / 0.0 / 2.0 |
| 16 | 琳奈_泳装 | 30 | **default** | default | 0.1 / 0.00 / 0 / 119 / 7.8·12.8 / - | 0.1 / 0.00 / 0 / 109 / 2.3·1.9 / - | 0.0 / 0.00 / 0.0 / 0.0 |
|  |  |  |  | xpbd+soft0.5 | 0.1 / 0.00 / 0 / 190 / 12.7·17.0 / 0.0·0.0 | 0.1 / 0.00 / 0 / 58 / 4.3·3.2 / 0.0·0.0 | 0.0 / 0.00 / 0.0 / 0.0 |
| 17 | 菲欧妮 | 218 | **xpbd+soft1** | default | 12.4 / 0.89 / 56 / 161 / 8.4·9.7 / - | 13.5 / 1.54 / 55 / 132 / 1.9·2.3 / - | 0.0 / 0.00 / 0.0 / 10.0 |
|  |  |  |  | xpbd+soft1 | 1.4 / 0.01 / 46 / 131 / 2.9·3.0 / 0.0·0.0 | 1.5 / 0.01 / 50 / 142 / 1.9·2.4 / 0.0·0.0 | 0.0 / 0.00 / 0.0 / 0.9 |
| 18 | 蓝色星原：旅谣_姬瑟贝露 | 322 | **default** | default | 8.4 / 1.83 / 0 / 302 / 13.5·14.4 / - | 12.6 / 5.00 / 0 / 227 / 3.5·3.8 / - | 0.0 / 0.00 / 0.0 / 1.1 |
|  |  |  |  | xpbd | 2.3 / 0.04 / 0 / 491 / 12.6·14.0 / 2.6·4.1 | 2.5 / 0.07 / 0 / 437 / 3.7·3.9 / 0.0·0.0 | 4.6 / 1.00 / 34.3 / 3.0 |
| 19 | 蓝色星原：旅谣_璐璐卡 | 239 | **default** | default | 8.2 / 2.51 / 0 / 1059 / 13.4·13.2 / - | 10.5 / 4.16 / 0 / 891 / 4.5·5.1 / - | 0.0 / 0.00 / 0.0 / 2.8 |
|  |  |  |  | xpbd+rings | 2.2 / 0.08 / 0 / 816 / 14.8·16.2 / 27.6·28.5 | 2.0 / 0.08 / 0 / 836 / 5.0·9.0 / 8.1·18.0 | 24.5 / 10.06 / 47.8 / 1.8 |
| 20 | 蓝色星原：旅谣_米砂 | 292 | **default** | default | 0.6 / 0.01 / 0 / 5335 / 13.3·16.2 / - | 0.5 / 0.08 / 0 / 2534 / 4.6·3.3 / - | 0.0 / 0.00 / 0.0 / 0.0 |
|  |  |  |  | xpbd+soft0.5 | 1.7 / 0.78 / 0 / 6153 / 28.0·30.0 / 69.6·68.7 | 2.3 / 1.02 / 0 / 2674 / 24.5·25.5 / 62.3·67.1 | 24.5 / 32.85 / 86.5 / 1.0 |
| 21 | 蓝色星原：旅谣_西芙莉雅 | 173 | **default** | default | 28.3 / 4.12 / 0 / 358 / 8.5·9.2 / - | 28.1 / 4.83 / 0 / 299 / 3.1·4.5 / - | 0.0 / 0.00 / 0.0 / 31.9 |
|  |  |  |  | xpbd+soft1 | 17.1 / 1.40 / 0 / 492 / 4.3·5.1 / 0.4·6.3 | 17.2 / 1.45 / 0 / 480 / 2.6·3.1 / 0.0·2.0 | 0.7 / 0.00 / 0.1 / 21.0 |
| 22 | 蓝色星原：旅谣_阿比 | 197 | **default** (runner-up) | default | 2.8 / 0.01 / 0 / 767 / 6.4·7.3 / - | 3.3 / 0.28 / 0 / 656 / 3.1·3.6 / - | 0.1 / 0.00 / 0.0 / 0.0 |
|  |  |  |  | xpbd | 0.1 / 0.00 / 0 / 308 / 2.8·3.8 / 0.0·0.0 | 0.1 / 0.00 / 0 / 153 / 1.7·2.8 / 0.0·0.0 | 9.4 / 0.66 / 28.0 / 0.0 |
| 23 | 蓝色星原：旅谣_星临者_女 | 326 | **default** | default | 14.8 / 4.29 / 0 / 310 / 11.3·12.7 / - | 17.1 / 6.44 / 0 / 229 / 4.1·5.0 / - | 0.0 / 0.00 / 0.0 / 2.8 |
|  |  |  |  | xpbd | 5.1 / 0.07 / 0 / 401 / 2.2·5.7 / 0.0·8.6 | 6.6 / 0.07 / 0 / 375 / 2.0·3.4 / 0.0·8.9 | 3.9 / 0.37 / 13.0 / 3.1 |
| 24 | 鸣潮_洛瑟拉-一形态 | 225 | **default** | default | 8.2 / 0.62 / 0 / 2954 / 5.4·6.0 / - | 10.9 / 1.68 / 0 / 3159 / 2.9·4.3 / - | 0.0 / 0.00 / 0.0 / 10.0 |
|  |  |  |  | xpbd+soft0.5 | 4.3 / 0.01 / 0 / 4317 / 2.7·3.5 / 5.9·5.7 | 4.4 / 0.03 / 0 / 4117 / 2.1·2.6 / 2.8·0.8 | 4.3 / 0.03 / 0.6 / 9.8 |
| 25 | 鸣潮_洛瑟拉-二形态 | 225 | **default** | default | 4.1 / 0.63 / 0 / 2954 / 5.4·6.0 / - | 6.8 / 1.66 / 0 / 3208 / 2.9·4.3 / - | 0.0 / 0.00 / 0.0 / 1.2 |
|  |  |  |  | xpbd+soft0.5 | 0.2 / 0.01 / 0 / 4330 / 2.5·3.2 / 5.9·5.7 | 0.2 / 0.03 / 0 / 4119 / 2.0·2.6 / 1.2·0.8 | 4.4 / 0.03 / 0.6 / 1.0 |
| 26 | 鸣潮_穗穗_袖子修正版2.0 | 145 | **default** | default | 4.0 / 1.27 / 0 / 1355 / 4.6·5.7 / - | 3.8 / 1.19 / 0 / 759 / 2.8·4.2 / - | 0.0 / 0.00 / 0.0 / 4.0 |
|  |  |  |  | xpbd+rings | 3.4 / 1.40 / 0 / 327 / 2.5·3.7 / 22.6·23.2 | 3.5 / 1.42 / 0 / 311 / 2.3·3.4 / 23.0·17.3 | 8.8 / 0.20 / 2.2 / 4.0 |
| 27 | 鸣潮_达妮娅-红色毛茸袖形态 | 314 | **default** | default | 14.5 / 4.70 / 0 / 2245 / 11.2·11.4 / - | 16.6 / 5.30 / 0 / 2142 / 4.1·5.5 / - | 0.1 / 0.00 / 0.0 / 16.5 |
|  |  |  |  | xpbd | 10.1 / 1.26 / 0 / 1950 / 8.1·8.8 / 0.0·0.0 | 8.4 / 1.24 / 0 / 2287 / 5.6·10.3 / 0.0·0.1 | 18.6 / 5.60 / 66.1 / 22.3 |
| 28 | 鸣潮_达妮娅-蓝色形态 | 220 | **default** (runner-up) | default | 10.3 / 4.81 / 0 / 2161 / 11.0·12.1 / - | 11.8 / 5.35 / 0 / 1408 / 3.7·6.6 / - | 0.4 / 0.00 / 0.4 / 10.4 |
|  |  |  |  | xpbd+soft0.5 | 6.9 / 0.65 / 0 / 673 / 5.7·5.8 / 0.0·0.0 | 6.5 / 0.63 / 0 / 1268 / 4.6·6.2 / 0.0·0.0 | 2.6 / 0.45 / 7.4 / 15.0 |
| 29 | 鸣潮_达妮娅_白裙绷带 | 210 | **default** | default | 11.4 / 3.90 / 0 / 3047 / 11.7·9.9 / - | 12.9 / 5.53 / 0 / 2581 / 3.5·4.4 / - | 0.1 / 0.00 / 0.0 / 7.8 |
|  |  |  |  | xpbd | 5.3 / 0.30 / 0 / 1586 / 2.9·4.6 / 8.4·5.1 | 4.4 / 0.32 / 0 / 1624 / 1.9·2.6 / 10.0·3.0 | 7.6 / 0.08 / 4.9 / 4.9 |
| 30 | 菲欧妮皮肤-白 | 16 | **default** | default | 2.2 / 0.00 / 0 / 6 / 1.9·2.6 / - | 2.2 / 0.01 / 0 / 3 / 1.2·1.3 / - | 0.0 / 0.00 / 0.0 / 2.0 |
|  |  |  |  | xpbd | 2.0 / 0.01 / 0 / 115 / 6.0·8.1 / 49.2·40.2 | 2.0 / 0.01 / 0 / 107 / 6.1·6.4 / 50.0·50.0 | 16.6 / 7.98 / 12.5 / 2.0 |
| 31 | 菲欧妮皮肤-黑 | 16 | **default** | default | 2.2 / 0.00 / 0 / 6 / 1.9·2.6 / - | 2.2 / 0.01 / 0 / 3 / 1.2·1.3 / - | 0.0 / 0.00 / 0.0 / 2.0 |
|  |  |  |  | xpbd | 2.0 / 0.01 / 0 / 115 / 6.0·8.1 / 49.2·40.2 | 2.0 / 0.01 / 0 / 107 / 6.1·6.4 / 50.0·50.0 | 16.6 / 7.98 / 12.5 / 2.0 |

## Per model

Picked:
- **卡萝原皮** — `xpbd + cloth_softness 1.0`.
  - Inside-thigh 5.3 -> 1.6 (65 fps) and 11.2 -> 4.4 (60 fps). lg 2.7 -> 0.1 and 4.4 -> 0.7.
  - > 8 Hz 6.2 -> 2.2 deg at 65 fps. No flips. Seated calm: 0.4 reversals/s; softness 0 gives 5/s.
  - Rings walk best (worst stretch 79-101, inside 1.1), but seated is restless: 16-26 reversals/s, 9-10 deg/frame. The
    skirt and jacket are open pieces.
  - The worst hem edge rises (220 -> 248, 146 -> 232). Share of hem edges stretched > 50 %: the run is unchanged
    (1.4-1.7 -> 1.6-1.7 %); the walk rises 0.7-1.1 -> 1.5 %.
- **小刻** — `xpbd`.
  - Jacket: inside-thigh 32 -> 21, lg 3.4 -> 0.1. > 8 Hz lower at 60 and 65 fps. No flips. Seated 0.6/s.
  - Rings change nothing (the jacket stays open). Softness makes it more restless seated (4-6/s).
  - At 70 fps its > 8 Hz is 7.7 vs the default's 6.0.
- **千夏** — `xpbd + skirt_rings + cloth_softness 0.5`.
  - The default springs leave the skirt inside the thighs: lg 27-30 joints/frame, inside-thigh 52-54.
  - The pick cuts lg to 17 and inside-thigh to 39. Hem stretch is lower: worst 393 -> 205, share > 50 % 1.0 -> 0.3 %.
    > 8 Hz is lower at 65 fps and at 65 +- 5.
  - Costs: 60 fps run > 8 Hz 3.9 -> 6.1 deg. Mild seated restlessness at the front centre.
  - Without rings, the island flips the back centre strands Q_0_9 / Q_0_10 in 60-80 % of run frames, and the share of
    hem edges > 50 % rises x6.
  - xrs1 (softness 1) is equivalent.
- **希希芙** — `xpbd`.
  - Inside-thigh 3.9 -> 1.3. Worst stretch 107 -> 39 and 146 -> 49; share > 50 % 1.4-2.4 -> 0 %. > 8 Hz halved.
    Seated still.
  - The skirt is already one ring without `skirt_rings`. Rings lower the 65 fps > 8 Hz (1.1 deg) but raise the worst
    stretch at 65 fps to 120.
- **菲欧妮** — `xpbd + cloth_softness 1.0`.
  - Inside-thigh 12.4 -> 1.4. lg 0.9 -> 0.01. Deep crossings 56 -> 46 %. > 8 Hz 8.4 -> 2.9 at 65 fps. Seated inside 10 -> 0.9.
  - Softness 0.5 misses the 60 fps stretch gate by 1 point. Rings raise crossings to 61 %.

Robustness of the picks (all 5 against the default springs):
- 70 fps: penetration lower and no flips in excess. > 8 Hz lower except 小刻.
- 65 +- 5 fps (uneven): penetration and > 8 Hz lower; flips in excess <= 1.8 % (千夏's run).

Kept default:
- No lower-body cloth (skipped):
  - **芙铃 P2 / P3, 克莱妲·濯浪焦点**: the island finds only the 2 butt bones.
  - **芙铃 P1**: the only cloth hanging below the hips is the shirt hem, 7-9 cm below. Measured anyway (on the
    shirt): XPBD doubles > 8 Hz, adds 7-31 % flips, triples the stretch and is restless seated.
- No thigh contact under the default springs, so XPBD has nothing to fix and only adds jitter:
  - **伊芙琳** (coat, 27 joints).
  - **克莱妲原皮** (cape): inside-thigh 0.1 -> 1.0, flips +12-15 % at 60 fps.
  - **琳奈** (coat).
  - **菲欧妮皮肤 白/黑**: 4 small Ste strands, no lateral links. They flip 40-50 %.
- XPBD flips or jitters on every variant:
  - **蕾米埃尔 泳装/白/黑**: skirt panels stand up, flips +11-100 %, stretch x6-12, seated 25-43/s.
  - **叶瞬光 / -白**: +45-58 %.
  - **米砂**: +60-90 %; hf x2-7.
  - **璐璐卡**: +6-28 %; seated restless.
  - **穗穗**: qipao panels +19-26 %; no penetration gain.
  - **达妮娅-白裙**: +8-10 %.
  - **达妮娅-红**: 60 fps hf x1.4-1.9; seated 18.6/s, one joint 66 deg/frame.
- Large penetration gains, but new flips:
  - **Feys**: the 飾L4/飾R8 waist ornaments turn in 98 % of frames; hem strands flip in 9-33 % of 65 fps run frames.
    Softness and rings do not fix it.
  - **姬瑟贝露**: front strands スカート_0_19 / 0_1 in ~30 % of 65 fps frames. Stretch +60-90 %. One strand moves
    34 deg/frame seated.
  - **西芙莉雅**: Dress_0_10 in 46 % of 65 fps run frames; stretch +40-60 %.
  - **星临者**: back strands in 87 % of run frames.
  - **洛瑟拉 一/二**: スカート_0_15 turned in 95 % of 65 fps frames; stretch +40 %.
- Runners-up (see Result):
  - **阿比** `xpbd`: seated, the left strand スカート_8..10_4 moves 12-28 deg/frame; 14 joints above 2 deg/frame.
  - **达妮娅-蓝** `xpbd + soft 0.5`: seated inside-thigh +44 %, back ribbon 7 deg/frame; 60 fps run hem stretch mean
    386 -> 814.

## Files

- `/tmp/nx` — scripts:
  - `common.py`: configs and classpath.
  - `extract.py`: range-reads the 32 models.
  - `dumpall.py`: GenGeoDump per tag `NN.cfg`.
  - `batch.py` + `worker.py`: modes w65/w60/w70/u65/sit; three replays at a time inside one heavy.sh call.
  - `met.py` / `sitx.py` / `hemx.py`: the metrics, limited to the set.
  - `sets.py`, `lower.py`: the island set and the lower-body set.
  - `table.py`, `decide.py` (gates), `flipdiff.py` (flips per strand), `summary.py` (this table + the patch).
- `/tmp/nx` — data:
  - `results.jsonl`: every run.
  - `logs/`: replay logs, dump logs, seated per-joint JSON.
  - `sets/`: the per-model sets.
- The dumps (`pb/`, 1.2 GB) and the extracted models were deleted. To redo one, run `python3 extract.py` (30 s, range
  reads the models again), then `python3 batch.py w65,w60,sit NN.cfg`, which re-dumps each tag in about 6 s.
