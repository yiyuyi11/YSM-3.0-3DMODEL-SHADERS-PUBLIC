# Magica Cloth 2 移植：对方方案、已知穿模问题与原因（2026-11-30）

来源：`r2:cloude/YSM/20261130-cloth-94-5f2c8493/`（`YSM-cloth-tools-and-replays.zip`，sha256 036304c1…；
`YSM-94-models-runtime.zip`，sha256 5f2c8493…）。解压在 `/tmp/mg/x`（重启会丢，R2 上有原件）。

## 1. 对方方案是什么

- **运行时**：`dev/ysm/cloth/GameCloth` 挂在 YSM 的 `extract` 上，只处理**本地玩家**。
  - 它通过 JNA 把 **Unity 播放器（UnityPlayer.dll + Mono）嵌进 Minecraft 的 JVM**，在里面跑真正的 Magica Cloth 2.18.5（C#），
    用共享内存 + 事件每个物理步交换一次骨骼姿势（`GameHost`、`YsmClothWorker.cs`）。
  - 因此只在 Windows、只对本地玩家、只对有 `config/ysm-magica/models/<模型>.json` 的模型生效；需要“带布料的 Java 运行时”（自带 Mono）。
  - 固定 60 Hz（`ysm.magica.hz`，可 120），`PoseClock` 按时间插值动画姿势，每帧只把“物理修正量”叠到当前动画上。
  - 改过的 `ysm.dll`（e068b7f4）只多了几个钩子：`excludeXpbd`（这些骨头不走我们的 XPBD）、`transfer`（读写骨骼矩阵）。
- **Magica 设置**（`YsmClothWorker.Teams.cs`）：每个“组”（skirt / hair / headwear / ornament / breast）一个 BoneCloth：
  - 整圈裙 `SequentialLoopMesh`，其余 `Line`；`rootRotation = 0`（腰部跟随动画）；
  - 每组三个参数：`bendStiffness`（三角弯曲）、`returnStiffness`（角度回正）、`damping`；
  - 碰撞 `Edge` 模式；碰撞体 = PMX 球/胶囊（**箱形刚体近似为沿最长轴的内接胶囊**）+ 每侧大腿锥形胶囊（上 0.105 m、膝 0.067 m）；
  - 动态碰撞体（挂在被模拟骨头上的）用**上一步**的解算位置（`PrepareTeams`）。
- **Magica 之后的修正（Java）**：
  - `LegSurface`：按源模型蒙皮权重每步重建大腿、小腿、脚的三角面（带 BVH），把衣料探针点推出腿面；
    `SweptLegContact` 做“移动点穿过形变三角面”的连续检测（三次方程求根）。推出通过**旋转/平移骨头**完成，每步有上限
    （旋转 ≤ 0.45·骨长、平移 ≤ 32 mm）。
  - `SkirtStride`：大步时按腿的位移把裙片拉回原侧。
  - `GarmentProxy` / `GarmentRenderFit` / `WireRenderFit`：低模裙片代理、渲染网格贴合。
- 另有一份 C++ 的局部移植（`Native/modules/gfx/src/renderer/magica/*.h`，1079 行）：tether、distance、angle、bending、
  点/边/面接触、粒子步进，对照 Unity 结果做了单元测试，但运行时没用它。

## 2. 对方记录的穿模问题（汇总）

| # | 问题 | 证据（包内路径） | 数值 |
|---|---|---|---|
| P1 | 大步幅穿模：走路时裙片穿进大腿 | `大步幅穿模对照.html`；`seraph-render-fit/shin-check/walk-controls.json` | seraph 走路 240 帧里**每一帧**都有裙边穿过大腿面（最多 191 条边），补过小腿后仍有：小腿 95→90 帧、脚 118 帧；小幅动作 232/240 帧穿大腿 |
| P2 | 渲染网格与模拟骨链不一致 | `seraph-render-fit/full-results.json`、`GarmentRenderFit.java` | 骨链在腿外，渲染裙面仍穿腿（上面的大腿 240/240 帧即此类） |
| P3 | 多模型回放越界 | `stride-clock/game-release/逐模型回放.csv` | 94 个里：40 个“回放未达标”、23 个“未生成裙面代理”、16 个“可测顶点不足”，只有 15 个启用代理；未达标里平均越界 15～66%，峰值 40～100%（洛瑟拉 66%/100%、刘莳 50%/93%、菲欧妮 48%/92%、绯雪 43%/87%……） |
| P4 | 刘莳后腰反卷 | `liushi-1739-replay/comparison.json`、`后腰反卷对照.gif` | 原版走路腰部边 0.4% 反转；用**烘焙动画（BakeKit 合并）**做参考姿势后 38.3% 反转，最大反向 42.5 mm |
| P5 | 箱形刚体覆盖不足 | `参数与导入说明.md` | 文档自述：箱形近似为内接胶囊，“会影响很薄的裙片边缘以及快速运动中的接触” |
| P6 | 范围限制 | `GameCloth.java` | 只有本地玩家、只有 Windows、只有有配置的模型 |

## 3. 原因（读代码和数据得出）

1. **碰撞体滞后一步 + 60 Hz 外部节拍**（P1、P3）：动态碰撞体用上一步位置；Unity 一步 1/60 s，跑步时腿一步就移 20～30 cm。
   Edge 模式只检测**骨链边**和碰撞胶囊，骨链之间的布面（横向三角）不参与，腿可以从两根骨链之间穿过去。
2. **接触几何和渲染网格不一致**（P1、P2）：大腿胶囊半径写死（0.105/0.067 m），不按模型；渲染裙面在骨链外一段距离，
   骨链没碰腿，裙面已经进腿。
3. **腿面修正在求解之外**（P1、P3）：`LegSurface` 在 Magica 之后推骨头，有上限；Magica 下一步仍从自己内部的粒子状态继续，
   修正不回灌，形成“推出—再穿入”，大步时上限还推不完。
4. **烘焙动画动了腰部根骨**（P4）：BakeKit 导出包含**裙链第一节（缝在腰上的根骨）**；Magica 的根是固定粒子（`rootRotation=0`），
   根骨的烘焙旋转直接作用在腰带顶点上，腰部边翻转。
5. **箱形→内接胶囊**（P5）：胶囊比箱子小，角和边漏掉。
6. **只本地玩家**（P6）：Unity 嵌入只能一个实例、一个模型。
7. **OTs14 奔跑时布料不跟腿**（`config/ysm-magica/models/OTs14皮肤_改.json`）：配置里 `roots`/`hips`/`knees`/`bodyCaps`
   全为空 → `YsmClothWorker.cs` 不生成大腿胶囊；`Teams.cs` 判整圈裙要求 `ids.Length == roots.Length*10`（每链恰好
   10 节），roots 为空 → 231 骨、`closed: true` 的裙按 `Line` 算：无横向约束、无三角弯曲；Edge 模式只碰骨链边，腿从
   骨链之间穿过；碰撞只剩 51 个 PMX 刚体（箱→内接胶囊）；`returnStiffness` 0.2。之后 `LegSurface` 每步限 14/32 mm 且不回灌。
8. **seraph 整片布料到腿后**：运行包里 seraph 没有 Magica 配置（安装说明还要删 `seraph.json`），只靠渲染后处理
   （`render-colliders.json`、`LegSurface`）把网格推出腿面，推出方向取**最近表面法线**：裙片过了大腿中线，最近出口
   就是腿后，整片被推到后面并稳定在那里（他们的 walk-controls：240/240 帧穿大腿，最多 191 条边）。`SkirtStride` 是补丁。
   [推断：推出方向那段读自 `LegSurface.java` 的 nearest/normal，未逐帧复现]

## 4. 我们的移植与规避

- 不嵌 Unity：原生库布料岛加 `cloth_damping` 2（`SpringClothDamping::kMagicaCloth`），`humanoid.json`
  `"cloth_solver": "magica"`（= xpbd 岛 + 下列），可选 `"cloth_bend"`（0..1，默认 0.55，与他们 skirt/cloth 配置一致）。
  Linux/Windows、所有玩家、所有模型。公式取自 `MagicaCloth2-2.18.5-full-source.zip`：
  - `MathUtility.CalcInverseMass`：质量 1 + 3·摩擦 + 5·(1−深度)²，**只用于横向连接和弯曲**；
  - `TriangleBendingConstraint.cs` DirectionDihedralAngle：横向连接 a-b 与两者父粒子拼四边形、切两个三角，共边成对；
    静止角取动画姿势（kBase），>120° 不登记；刚度 × 90/子步频率（`TimeManager.SimulationPower`）；按粒子平均修正；
  - 原 `cloth_damping: magica` 的速度衰减、接触摩擦、限速对裙片一并开启。
- 规避：
  - 原因 1/3：碰撞体按当前姿势每子步扫掠；接触在求解循环里，修正直接进下一子步和速度；横向连接边也参与碰撞。
  - 原因 2/5/7：大腿胶囊按模型腿部蒙皮拟合（`cloth_colliders`），不需要逐模型配置；整圈裙由 `skirt_rings` 判断。
  - 原因 4：烘焙导出 `ysm_bake_export.py` 默认**不烘每条链的顶节**（`BakeOptions.strand_tops=False`，`--strand-tops` 打开），
    源在 `~/ysm/tools/bake/`（17/17 自测通过）。
  - 原因 8：岛内接触按扫掠和接触前的位置判断穿入方向（`kIslandOwnSide` 等现有机制），不按最近表面推出。

## 5. 回放（ReplayClothMetrics，65 fps，大腿处比静止深 >1 cm 的帧%/最深；x = xpbd，m = magica）

| 模型 | 走 x | 走 m | 坐 x | 坐 m |
|---|---|---|---|---|
| 刘莳 | 11.5% / 3.24 | 16.3% / 1.89 | 0% / 0.98 | 87.5% / 1.01 |
| 菲欧妮 | 1.5% / 4.33 | 1.5% / 4.33 | 0.2% / 1.21 | 0.2% / 1.21 |
| 洛瑟拉二形态 | 1.6% / 1.28 | 0.3% / 1.27 | 91.3% / 9.44 | 3.5% / 3.25 |
| 绯雪 | 99.2% / 5.14 | 99.2% / 5.14 | 99.7% / 3.22 | 99.7% / 3.22 |

- 第一版把 Magica 质量用到所有约束：刘莳走 55.6%、坐 99.2%，根部重粒子被拉进大腿 → 改为只用于横向连接和弯曲。
- 刘莳坐姿 87.5% 来自 Magica 阻尼（单开 `cloth_damping` 1 也是 62.3%），最深只 1.01 cm，x 为 0.98 cm：贴着阈值的静止
  接触，不是穿透加深。
- 绯雪 99% 两种求解器相同：模型自身的问题（静止就在腿里），与求解器无关。
- 弯曲刚度 0 / 0.2 / 0.55 对刘莳穿腿几乎无影响。magica 整体（阻尼 + 质量 + 弯曲）降低了横向拉伸和翻转
  （刘莳走 max 233→161%，翻转 34→18；洛瑟拉翻转 62→26；绯雪 315→233%、63→19）。

## 6. 93 个模型全量回放（v19.61 的依据）

工具：`~/ysm/tools/pkg/cloth_batch.py`（每个模型两份 humanoid.json → GenGeoDump → ReplayClothMetrics 走 65 帧 + 坐下）、
`cloth_compare.py`。判定：走 + 坐“大腿处比静止深 >1 cm 的帧%”之和变化 >5 个百分点，或两项最深之和变化 >0.5 cm。

- v19.59 设置 → v19.60（全部 magica）：31 个变好、43 个持平、18 个变差，奇塔无数据（见下）。
- 大腿碰撞体（v19.61）：贴皮肤 + 1 cm（以前 + 2 cm），静止时只允许碰到裙子骨、不允许埋进去：
  对 v19.60 9 个变好、5 个变差、78 个持平。试过的其他做法：
  - 皮肤 + 4 mm：刘莳走路 15% → 30%（关节之间的蒙皮裙子和布厚只靠这层余量挡）；
  - 允许埋 1 cm / 2 cm、或完全不缩：洛瑟拉二形态坐下 0.2% → 91% / 91% / 91%：埋在腿里的关节被推出时走最近的出口，
    常是大腿另一侧（和 seraph 整片到腿后同一个原因）；
  - 每条裙链各自的碰撞体大小：绯雪走路最深 5.1 → 3.4 cm，但洛瑟拉坐下 0.2% → 25%（相邻裙片碰撞体大小差太多，
    横向连接互相拖）；相邻裙链取最小：2.3%。
- v19.61 退回 v19.59 设置的 20 个（新碰撞体下 magica 仍比 v19.59 差）：蕾米埃尔-白/黑、破坏者休息室、卡萝皮肤、
  RX_Vepley、azrila、seraph、芙铃 P2/P3、黛烟、柚叶泳装、索米原皮、罗蕾莱原皮、菲欧妮皮肤白/黑、米砂、千咲 1.03、
  心（一阶段）、莉莉护士服、达妮娅-蓝色。其余 73 个保留 magica。
- 奇塔：PMX 里有旋转为 NaN 的刚体 → NaN 碰撞体和头发关节 NaN 碰撞半径 → 原生拒绝整套弹簧（v19.59 起就如此）。
  导入器现在丢弃旋转非有限的刚体。
