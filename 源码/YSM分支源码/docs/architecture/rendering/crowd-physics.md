# 人群物理分级（Crowd physics tiers）

多个 YSM 玩家同时出现在近处时，卡顿的主要来源是**持续的**次级物理（每帧每人一次弹簧/布料步进），而不是一次性的准备工作。离线测量（native `SpawnCostTest.Crowd`，单线程 CPU 毫秒/帧，60 fps，`千咲1.03` 带 `cloth_solver xpbd`）：每人每帧约 3.2 ms（XPBD 布料岛），10 人 33 ms、20 人 67 ms；首帧的每人准备约 1.4–3 ms。pelica 每人 0.12 ms。

## 分级（`client.lod.SpringTierRuntime`）

| 等级 | 谁 | 物理 |
| --- | --- | --- |
| ISLAND | 本地玩家（`OwnClothIsland`）与最近的 `ClothIslandNearest` 个其他玩家（`ClothIslandDistance` 格内） | 模型自身的 XPBD 布料岛：每次提取把这一帧的时长平分成 round(dt × 120) 步（至少 1 步，不留余量），绘制最新一步；其余弹簧仍按 120 步/秒累积余量并插值绘制 |
| MID | 其余玩家 | 模型的默认弹簧（等同于没有 `"cloth_solver": "xpbd"` 时），`CrowdSpringRate` 步/秒，在角色自身坐标系里于最近两步之间插值绘制（行走时不落后于身体） |
| OFF | `SpringsOffDistance` 格外，或最近 `SpringsNearest` 个之外（0 = 不限），以及 0.25 s 未被绘制的角色 | 不积分：每条链保持当时的形状，随骨骼移动（同 HOLD）；重新开启时从保持处静止继续，绝不从动画姿势重新开始 |

- 同一模型同时带两种形式：导入器保留布料岛替换掉的连接（`SpringLink.solver = 2`），岛的横向连接标为 `1`，并设置 `SpringBones.default_form`。没有该标记的模型（旧转换、`xpbd_body`）始终运行布料岛。
- 切换不跳变：native 保留尾端位置和速度，绘制位置在 0.5 s 内从旧形式过渡到新形式（过渡起点随骨骼移动，行走中切换不再被甩到身后）；OFF 与 HOLD 不移动任何尾端，全部保持时不再积分。
- 网格 LOD 的弹簧阶段（`MeshLodRuntime` S1-S3，按链类别 HOLD）：native 只整块保持——一条链只有在它所挂的链、挂在它下面的链以及与它相连的链都要求保持时才保持（否则被模拟的父链甩动、被保持的子链按住，两者互相推挤：Feys S1 站立 0.007 → 38 m/s）。
- 滞后：新等级须持续 0.5 s 才生效（回到视野时立即生效）；岛成员排名按距离的 85% 计；距离阈值对已在内侧者放宽 5%。
- 本地玩家、GUI 与纸娃娃状态从不降级。

## 共享与准备（native `ModelState::SpringPlan`）

读取骨骼、布料岛粒子/接触对/连接、链接层级、移动碰撞体等只依赖模型的数据，每个模型每种形式构建一次，由所有实体共享（`BakedModel::Derived`），并在烘焙线程上预先构建（`PrepareSprings`，`DeliverModel`）。每个实体只复制粒子模板。

## 准备预算（`client.entity.EntitySetupBudget`）

模型已就绪的其他玩家，每个 demand tick 安装时间合计不超过 `PlayerSetupBudgetMs`（每 tick 至少一个）；等待中的玩家隐藏（不显示默认模型或原版模型）。

## 配置（`ysm-client.toml` 的 `[physics]`）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `OwnClothIsland` | true | 本地玩家运行布料岛 |
| `ClothIslandNearest` | 2 | 运行布料岛的最近其他玩家数 |
| `ClothIslandDistance` | 16.0 | 布料岛的最大距离（格） |
| `CrowdSpringRate` | 30 | MID 等级的弹簧步频（10–120） |
| `SpringsOffDistance` | 24.0 | 超过此距离关闭弹簧（0 = 不关闭） |
| `SpringsNearest` | 0 | 只有最近的这么多其他玩家有弹簧（0 = 不限） |
| `PlayerSetupBudgetMs` | 2.0 | 每 tick 安装其他玩家模型的时间预算 |
