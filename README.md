# YSM 与附属模组 v21.19 · Minecraft 1.21.1 NeoForge

本模组均由LLM模型生成，本人并非计算机科班学生，无力对代码质量做任何保证，虽已经过LLM多轮审核和修改，仍可能存在低效与残留的神秘冒烟代码，望各位大佬海涵，不要做视频攻击本项目的代码风格，球球各位了

联测环境使用 NeoForge 21.1.268 和 Java 21，客户端光影使用 Iris 与 Sodium。

公开仓库只含 YSM 本体和与它直接配套的模组，不含模型。1.20.1 Forge 版在 `main` 分支。

## 目录结构

| 目录 | 内容 |
| --- | --- |
| [mods](mods) | 6 个模组（YSM、endfield_npr、slowwalk、ysm_fitbox、ysm_testbots、ysmguard）和 SHA-256 清单 |
| [源码/NeoForge](源码/NeoForge) | YSM 本体、附属模组和共用 Gradle 工程 |
| [文档/联测](文档/联测/2026-12-04/README.md) | 观察端实测结果、帧时间、显存及模型核对记录 |
| [截图](截图/2026-12-04) | 游戏内联测截图 |

## 安装与构建

客户端将项目 jar 放入实例的 mods 目录。专用服务器按组件选装，endfield_npr 与 slowwalk 仅装客户端。模型可单独安装到实例的 ysm/model 目录（旧版的 ysm/models 会在 YSM 启动时自动迁移到 ysm/model）。

在 源码/NeoForge 目录运行 Gradle Wrapper。外部编译依赖的相对路径及哈希见 [依赖清单](源码/NeoForge/external-libraries.sha256)。

## 许可

- YSM 本体（[源码/NeoForge/ysm](源码/NeoForge/ysm) 和 `mods/YSM-3.0-3DMODEL-1.21.1-NeoForge.jar`）是上游 YesSteveModel 的修改版，连同本项目对它的修改，和上游一样按 Apache-2.0 授权：许可正文 [LICENSE](源码/NeoForge/ysm/LICENSE)、上游声明 [NOTICE.md](源码/NeoForge/ysm/NOTICE.md)、修改标注 [MODIFICATIONS.md](源码/NeoForge/ysm/MODIFICATIONS.md)。
- 本项目自己写的附属模组按根目录 [LICENSE](LICENSE)（MIT）：渲染模组 endfield_npr、慢走模组 slowwalk、贴合碰撞箱 ysm_fitbox、测试机器人 ysm_testbots、ysmguard。
- 随源码附带的第三方库和工具（`源码/NeoForge/libs/`、`源码/NeoForge/tools/`）按各自的许可。其余说明见 [NOTICE.md](NOTICE.md)。
