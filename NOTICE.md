# 版权与第三方声明

本文件说明本仓库中各类内容的权利归属与使用限制。**它优先于 LICENSE 的适用范围判断。**

1.20.1 分支（`main`）和 NeoForge 1.21.1 分支（`port/neoforge-1.21.1`）用同一份本文件：路径按 `main` 写，NeoForge 分支另有的位置在括号里注明。

## 1. 模型与动作数据

公开仓库不含任何角色模型（`ysm/model/`）及其贴图。

> 持枪动作、HumanMega 女性动作等动作数据由作者借助 AI 在 Blender 中 K 帧后导回 Unity（作者在研小游戏的自制动作）。

## 2. 第三方模组

| 组件 | 上游 | 许可 | 本仓库的处理 |
|---|---|---|---|
| YesSteveModel（YSM） | [YesSteveModel](https://github.com/YesSteveModel/YesSteveModel)、[YesSteveModel-Native](https://github.com/YesSteveModel/YesSteveModel-Native) | Java 层与 native 层 Apache-2.0；内置模型资产各自另定（以各模型 `ysm.json` 的 `metadata.license` 为准，如 CC0 / CC BY-NC-SA 4.0） | 本项目的 YSM 是上游的**修改版**，连同本项目对它的全部修改，**按上游的 Apache-2.0 授权**，不按根目录的 MIT，见表后说明 |
| Oculus / Embeddium / Bliss | — | 各自许可 | 仅运行时依赖，未随包分发；NPR 场景阴影常数取自 Bliss 源码 |
| TACZ、PlayerAnimator | — | 各自许可 | 仅编译期/运行时依赖，未随包分发 |

**YSM 本体按上游的 Apache-2.0 授权。** 范围：

- `源码/YSM分支源码`（Java，基于上游 YesSteveModel `dev/1.20` 的 `1de3ddf8`）、`源码/YSM原生分支源码`（native，基于上游 YesSteveModel-Native `dev` 的 `d8bddc2`）、YSM 补丁类（如 `源码/v19.62走跑修正/*.java`）和 `mods/YSM-3.0-3DMODEL-1.20.1-Forge.jar`；
- NeoForge 分支的 `源码/NeoForge/ysm` 和 `mods/YSM-3.0-3DMODEL-1.21.1-NeoForge.jar`；
- 其他地方照抄或改写的 YSM 源码。

本项目对 YSM 的修改（导入器、动作、物理、渲染、native 等）同样按 Apache-2.0 授权。Apache-2.0 第 4 条要求的几项：

- **许可正文**：上述源码目录里的 `LICENSE`（上游原文）；两个 YSM jar 里也带着 `LICENSE`。
- **上游声明**：上游的版权、第三方许可和来源声明原样保留：`源码/YSM分支源码/NOTICE.md`（NeoForge 分支：`源码/NeoForge/ysm/NOTICE.md`）、`源码/YSM原生分支源码/THIRD_PARTY_LICENSES.md`，以及 jar 里的 `NOTICE.md` 和 `licenses/`。
- **修改标注**：上述源码目录里的 `MODIFICATIONS.md` 写明这是修改版，并列出相对上游改过的文件和新增的文件。

内置模型资产不属于 Apache-2.0（见上游 `NOTICE.md`）。YSM jar 里还打包了导入器数据 `endfield_locomotion.json` 和 `导入资源/` 下的数据（用途和格式见 `导入资源/README.md`），它们不属于 Apache-2.0 授权范围（见 README 1.7）。

## 3. 映射表

- `源码/渲染模组/endfield_npr/tools/moj2srg.tsrg`、`源码/模型加密与归属-ysmguard/tools/moj2srg.tsrg`、`tools/fullmap.py` 的产物 —— 由 Mojang 官方混淆映射派生。Mojang 的映射表仅授权用于 Minecraft 相关开发，**再分发受限**，所以公开仓库不含这两个文件，构建时需自行生成。

## 4. 本仓库原创代码（MIT）

本项目自行编写的以下代码按根目录 [LICENSE](LICENSE)（MIT）授权，这些模组 jar 的 `mods.toml` 里 license 也是 MIT：

- 渲染模组 `endfield_npr`、慢走模组 `slowwalk`、贴合碰撞箱 `fitbox`、测试机器人 `testbots`（NeoForge 分支）、模型加密与归属 `ysmguard`；
- 动作与物理工具和其他离线工具。

不在此列：YSM 本体，连同本项目对它的修改，按 Apache-2.0（见第 2 节）。

## 5. 公开仓库

本公开仓库（`main` 和 `port/neoforge-1.21.1` 两个分支）是开发仓库 v21.19 的导出，只含 YSM 本体和与它直接配套的模组、工具与文档：不含模型（`ysm/model/`）、两个 `moj2srg.tsrg`、UI 模组 `endfield_ui`、与 YSM 没有直接关系的其他附属模组及其配置，以及部分开发文档和内部工具。
