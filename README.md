# YesSteveModel-3D v21.19

本模组均由LLM模型生成，本人并非计算机科班学生，无力对代码质量做任何保证，虽已经过LLM多轮审核和修改，仍可能存在低效与残留的神秘冒烟代码，望各位大佬海涵，不要做视频攻击本项目的代码风格，球球各位了

YSM 的编译产物是 `mods/YSM-3.0-3DMODEL-1.20.1-Forge.jar`（升级时删掉旧的 `YSM-3.0-3D-1.20.1-Forge-47.4.29.jar`）。NeoForge 1.21.1 移植版（`YSM-3.0-3DMODEL-1.21.1-NeoForge.jar`）在 `port/neoforge-1.21.1` 分支。

仓库里的 YSM jar（`mods/YSM-3.0-3DMODEL-1.20.1-Forge.jar`）存在 Git LFS 里：克隆后执行 `git lfs pull` 取得完整 jar。

公开仓库只含 YSM 本体和与它直接配套的模组、工具与文档，不含模型，以及部分开发文档和内部工具。

## 目录结构

- `mods/`：编译好的 jar（YSM、endfield_npr、slowwalk、ysmguard、ysm_fitbox）。
- `源码/`：YSM（Java 与 native）、渲染模组、ysmguard、fitbox、慢走模组、Blockbench 插件和离线工具的源码。
- `工具/`：模型快速导入工具包、Blockbench 动画插件、动作导出工具和各项测量脚本。
- `文档/`：设计说明和测试记录；`截图/`：历次对照图。
- `config/`、`server-config/`：渲染模组配置和服务端配置模板。
- `导入资源/`：打包进 YSM jar 的导入器数据，见其中的 `README.md`。
- `生成脚本/`：v20 的生成脚本。

## 目录

1. 本包是什么
   - 1.1 包里有什么
   - 1.2 版本与依赖
   - 1.3 新装：服务端和客户端
   - 1.4 升级
   - 1.5 加密模型包（ysmguard）
   - 1.6 服务端配置、命令和日志
   - 1.7 隐私与授权
2. 模型导入工具（模型快速导入工具包）
   - 2.1 环境要求
   - 2.2 命令
   - 2.3 示例：加一个新的 PMX 模型
   - 2.4 VRM 模型
   - 2.5 产物
   - 2.6 怎么检查（GenCheck、StartupProbe、检验图）
   - 2.7 常见问题
   - 2.8 删材质：pmxstrip
3. 修改 NPR 渲染（endfield_npr）
   - 3.1 每个模型的渲染包：`endfield_npr.json` 的键
   - 3.2 `npr/` 里的图
   - 3.3 make_npr 怎么生成
   - 3.4 改类别、丝袜、silkStockings、materials
   - 3.5 全局配置
   - 3.6 着色器源码在哪
   - 3.7 重新编译渲染模组（build.sh）
4. 模型目录与动作
   - 4.1 目录结构
   - 4.2 动作文件在哪
   - 4.3 改动作
   - 4.4 加载时会替换哪些生成片段（指纹规则）
   - 4.5 `humanoid.json`：物理与布料开关
   - 4.6 转换缓存（CONVERTED_CACHE）与模型 ID
   - 4.7 动作数据与重新编译 YSM jar
5. 附录
   - A. 从 v19.x 升级
   - B. 从 v18 升级
   - C. 已知限制

---

## 1. 本包是什么

本项目是官方 YesSteveModel（YSM）的一个分支，把 VRM、PMX 等三维模型做成 Minecraft 1.20.1 Forge 里可以穿的玩家模型，
配套一条自研的 NPR 渲染管线。原包带 93 个模型（24 个 VRM、69 个 PMX），公开仓库不含模型。具体包括：

- **动作**：导入时生成全套动作：站姿和走跑（含起步和停步）、持枪、趴地和匍匐、弓弩、工具挥动、表情、手指握持。
- **物理**：PMX 刚体转成弹簧物理，可选 XPBD 布料。裙摆碰腿、背后挡板、裙子防撕裂都按模型在 `humanoid.json` 里开关。
- **渲染**：渲染模组 endfield_npr（名字沿用早期版本）负责 NPR 着色：色带、GGX 高光、头发各向异性高光、脸部 SDF、边缘光、
  雨水与水体、远处渐隐、丝袜和半透明衣物。每个模型带自己的渲染包，内容有色带、皮肤 LUT、脸部 SDF、虹膜 matcap、逐材质贴图和丝袜参数。
- **分发**：ysmguard 负责加密传输和缓存，可以导出随整合包发的加密模型包，并按授权规则下发模型。

### 1.1 包里有什么

| 路径 | 内容 |
|---|---|
| `mods/` | `YSM-3.0-3DMODEL-1.20.1-Forge.jar`（YSM，服务端和客户端都装）、`endfield_npr-0.8.59.jar`（渲染模组，只装客户端）、`slowwalk-1.1.0-forge-1.20.1.jar`（慢走模组，只装客户端，可不装）、`ysmguard-1.2.4.jar`（服务端和客户端都装）、`ysm_fitbox-0.2.5.jar`（贴合碰撞箱） |
| `ysm/model/<文件夹>/` | 模型文件夹；公开仓库不含模型 |
| `config/endfield_npr/endfield_npr.properties` | 渲染模组配置，当前默认值（configVersion 15），见 3.5 |
| `server-config/` | `ysm-server.toml` 模板（`RestrictedModelList = ["path:*"]`，打开了玩家上传）和 `ysmguard-server.toml` 模板 |
| `工具/` | `模型快速导入工具包`（第 2 节）、`Blockbench动画插件`（4.3）、`动作导出工具`（ysmrig）、`npr_materials` |
| `文档/` | `布料Magica移植-穿模问题与原因.md`、`新模型XPBD测试记录-newxpbd.md`、`裙子撕裂排查-tear.md`、`模型加密与归属-管理员说明.md`、`模型包格式-BUNDLE-CONTRACT.md`，以及以前的各份说明 |
| `源码/` | `YSM分支源码`（humanmega）、`YSM原生分支源码`、`原生交叉编译配置`、`渲染模组`（endfield_npr 0.8.59：源码、着色器、`build.sh`、`config-default/`）、`模型加密与归属-ysmguard`、`贴合碰撞箱-fitbox`、`Blockbench插件`、`动作数据工具`、`HumanMega动作工具`、`v19.62走跑修正`、`动作导出`、`模型工具`、`离线工具` |
| `截图/` | 历次对照图；`HumanMega女性动作/` 是 v19.63 的新旧对照（pelica、小刻 xk、刘莳 ls；每张四行：旧侧面、新侧面、旧正面、新正面）和指标表 |
### 1.2 版本与依赖

| 组件 | 版本 |
|---|---|
| YSM jar | 官方 YesSteveModel `1de3ddf8` + YesSteveModel-Native `d8bddc2`，合并了你的 v18、本项目的全部改动和 v20 的 stage 运行时。分支 humanmega `ccbf427a`，jar md5 `eafc27f8`。原生库 native-merge `e79b6e1`：`libysm.so` `314f8518`、`ysm.dll` `9bef3d79`，两个都打包在 jar 的 `META-INF/native/` 里 |
| 转换缓存 | `0.1.6-unstable+pelica.m27`（导入器身份仍是 38，模型 ID 不变），几何缓存 `0.1.13-unstable` |
| 联机协议 | `0.5.0-unstable-pelica.3`，旧客户端会被明确拒绝 |
| endfield_npr | 0.8.59（源码 `a87bc6fa`），配置格式 configVersion 15 |
| ysmguard | 1.2.4：只把许可改为 MIT，代码同 1.2.3（1.2.3 跟上上游 `1de3ddf8`；1.2.1 加了“幽灵玩家”清理，1.2.2 让单人游戏的缓存跨启动保留） |
| ysm_fitbox | 0.2.5：只把许可改为 MIT，代码同 0.2.4 |
| 慢走模组 | slowwalk 1.1.0（源码 `35ff69c`），只装客户端 |

依赖：

- Forge 1.20.1（47.x）。
- 渲染模组必须有 Oculus（≥ 1.6，mods.toml 里是必需依赖），Oculus 又需要 Embeddium。
- GPU 蒙皮需要 OpenGL 4.3，没有时自动退回 CPU。

### 1.3 新装：服务端和客户端

**服务端**

1. `mods/`：放入 YSM jar、`ysmguard-1.2.4.jar`、`ysm_fitbox-0.2.5.jar`。渲染模组只装在客户端。
2. 把需要的模型文件夹复制进 `<服务端>/ysm/model/`（公开仓库不含模型）。
3. `world/serverconfig/ysm-server.toml` 用 `server-config/ysm-server.toml` 覆盖。也可以只在顶部（`[server_scheduler]` 之前）加一行
   `RestrictedModelList = ["path:*"]`。**不加的话列表是空的，所有模型谁都能用。** 注意模板打开了玩家上传。
   `ysmguard-server.toml` 用 `server-config/ysmguard-server.toml` 模板，同样放在 `world/serverconfig/`。`config/ysmguard/server-secret.bin` 由 ysmguard 生成，保留，不要删。
4. 开服，等第一次转换完成（日志 `Catalog scan … COMMITTED`）。专用服务器同时转 2 个模型，按最大堆内存的 40% 放行。
5. 授权：`/ysm auth <玩家> add <模型>`，或 `/ysm auth <玩家> all`。导入失败的原因用 `/ysm model errors` 看。
6. `/ysmguard pack export` 导出加密模型包（见 1.5），把 `models.ysmpack` 发给客户端。

**客户端（每个玩家）**

1. `mods/`：放入 YSM jar、`endfield_npr-0.8.59.jar`、`ysmguard-1.2.4.jar`、`ysm_fitbox-0.2.5.jar`，以及 Oculus（和 Embeddium）。慢走模组 `slowwalk-1.1.0-forge-1.20.1.jar` 可选。
2. 服务器导出的 `models.ysmpack` 放进 `<游戏目录>/ysmguard/pack/`（和 `mods` 同一层）。
3. 单人游戏用的模型放进 `<游戏目录>/ysm/model/`。
4. 内存：`-Xmx` 不要超过物理内存减 4～6 GB。第一次启动要等模型转换完再进世界。
   客户端同时转几个由 `config/ysm-client.toml` 的 `ConversionThreads` 决定（默认 2，范围 1～8），进世界期间暂停。

### 1.4 升级

- 已经装了 v19.x 的：按附录 A。主要是：
  - 换 YSM jar、ysmguard 1.2.4、ysm_fitbox 0.2.5、endfield_npr 0.8.59（可选：慢走模组）；
  - 用原包的模型文件夹覆盖（公开仓库不含模型）；
  - 开服后重新导出模型包。
- 还在用 v18 的：按附录 B。

**改过文件的模型会换模型 ID。** 本包改过一部分模型的 `humanoid.json`、PMX 和渲染包，`/ysm auth` 授权是按 ID 记的，
所以这些模型可能要重新授权（待核实）。原因见 4.6。

### 1.5 加密模型包（ysmguard）

1. 服务端和所有客户端都装 `ysmguard-1.2.4.jar` 和本包的 YSM jar。
2. 开服。等模型加载好以后，在服务器控制台或用管理员账号（权限 ≥ 2）执行 `/ysmguard pack export`。
   导出在后台进行，完成后报告模型数、大小和文件位置：`<服务器目录>/ysmguard/pack/models.ysmpack`。
3. 把这个文件放进客户端整合包的 `<游戏目录>/ysmguard/pack/`。
4. 玩家进服时先从这个包里读模型内容。每个模型的密钥由服务器按授权规则下发，只在内存里。包里没有的、或校验不过的，照旧下载。
5. **以下情况之后都要重新导出、重新发包：服务器上的模型有任何改动（增删、换贴图、改动作、改 `humanoid.json`、改渲染包），
   升级 YSM，删掉 `ysm/cache`。** 不重新导出也不会出错，只是那些模型又改走下载。

保护什么、不保护什么，见 `文档/模型加密与归属-管理员说明.md` 第五节。

### 1.6 服务端配置、命令和日志

| 开关 | 位置 | 默认 | 作用 |
|---|---|---|---|
| `RestrictedModelList` | `ysm-server.toml` 顶层 | 空（全部公开），模板是 `["path:*"]` | 哪些 `ysm/model` 里的模型要授权。每条写 `path:<地址>` 或 `id:<模型ID>`，`*` 匹配任意字符，例如 `["path:local:vip/*"]`。改了自动生效；写错一条时整个列表不生效，沿用上一次有效的 |
| `BandwidthLimit` | `ysm-server.toml` `[server_scheduler]` | 5（Mbps，所有玩家共用） | 模型下发限速，0 = 不限 |
| `[player_uploads]` | `ysm-server.toml` | 模板 `Enabled = true` | 玩家上传：存在 `ysm/model/uploads/<UUID>/`，只有上传者能选，别人能看到他穿着 |
| `RequireClientMod` | `ysmguard-server.toml` | true | 拒绝没装 ysmguard 的客户端 |
| `AdminsUseAllModels` | `ysmguard-server.toml` | true | 管理员不用授权就能选所有模型 |
| `ProtectBuiltinModels` | `ysmguard-server.toml` | false | true = YSM 内置模型（`default` 除外）也要授权，改了要重启 |
| `ContentPolicy` | `ysmguard-server.toml` | `WORN` | 受限模型的内容谁能下载：`WORN` = 管理员、有授权的人，以及有人正穿着它时的所有人；`OPEN` = YSM 原来的规则 |

| 命令 | 作用 |
|---|---|
| `/ysm model reload` | 重新扫描 `ysm/model/`。改过的模型会重新转换 |
| `/ysm model errors` | 上次扫描中导入失败的模型和原因 |
| `/ysm auth <玩家> add｜remove <模型>`，`/ysm auth <玩家> all｜clear` | 授权（按模型 ID 记录） |
| `/ysm cache prune-next [all]`（客户端用 `/ysmclient cache …`） | 下次启动时清理缓存；`all` 连全局缓存里其他版本的结果一起清 |
| `/ysmguard pack export` | 导出加密模型包 |

可以对照的日志：

- `Catalog scan`：转换和复用的个数、用时。
- `[YSM] server model session accepted (protocol …)`、`[YSM] server model list ready: N models, F failed`：联机会话是否建立。
- `[YSM] model preload …`：预加载。
- `Entity skinning: GPU`、每 10 秒一行的 `Entity skinning draws /s`：GPU 蒙皮。
- 客户端的 `Endfield NPR package of model <哈希>: …`：读到了渲染包。

### 1.7 隐私与授权

- **自制动作：** 持枪动作（`tacz_soldier.json`）、HumanMega 女性动作（`humanmega_*.json`）等动作数据由作者借助 AI 在 Blender 中 K 帧后导回 Unity（作者在研小游戏的自制动作），不是第三方素材。
- **代码许可：** YSM 本体（`源码/YSM分支源码`、`源码/YSM原生分支源码`、YSM 补丁类和 YSM jar，连同本项目对 YSM 的全部修改）是上游 YesSteveModel 的修改版，和上游一样按 **Apache-2.0** 授权：许可正文、上游声明和修改标注分别是源码目录里的 `LICENSE`、`NOTICE.md`（native 是 `THIRD_PARTY_LICENSES.md`）和 `MODIFICATIONS.md`。本项目自己写的附属模组和工具按根目录 `LICENSE` 的 **MIT**：渲染模组 endfield_npr、慢走模组 slowwalk、贴合碰撞箱 fitbox、测试机器人 testbots（NeoForge 分支）、ysmguard。其他第三方组件按各自的许可，详见 `NOTICE.md`。
- **PMX 模型：** v19.51 接入的那批，作者说明全都禁止二次分发，少前2 的还写了仅限 MMD 使用。
- 模型导入工具包本身不带任何模型素材。生成渲染包时，ramp、LUT、matcap 是从你手里的供体 VRM 里取的。
- ysmguard 的作用是加密传输和客户端缓存，并按授权下发密钥。拿到客户端内存和缓存的人仍可能提取模型，见管理员说明。
  ysmguard 会删掉全局缓存目录里的明文缓存，所以同一台电脑上没装 ysmguard 的其他整合包要重新下载模型。

---

## 2. 模型导入工具（模型快速导入工具包）

工具在 `工具/模型快速导入工具包/tools/onboard/`。它把 MMD/VRM 模型的压缩包或文件夹，
变成可以直接放进 `ysm/model/` 的文件夹：模型、`humanoid.json`、`endfield_npr.json` 和 `npr/*.png`。
每个模型都先用 YSM jar 自己的导入器转换一遍，再用 YSM 真实的模型系统加载两轮来验证。

> 本包 `工具/` 里的导入工具是当前版本（含丝袜、鸣潮皮肤色带、脸部翻正和 `pmxstrip.py`），和构建机的 `~/ysm/pelica-fix/tools/onboard/` 相同。

### 2.1 环境要求

工具是 bash 和 Python 脚本，在 Linux 上开发和使用。Windows 要用 WSL（待核实）。`setup.sh` 会检查下表的每一项：

| 需要 | 说明 |
|---|---|
| Java 17+（含 `javac`） | 编译和运行 Java 探针 |
| python3 + numpy + pillow | 脚本本身 |
| gcc | 离线渲染检验图 |
| 7-Zip 23 以上（`7zz`） | 解 RAR5，系统自带的 p7zip 16 解不开。缺的话 setup.sh 会自动下载 |
| rclone | 只有 `--r2`、`--upload`、`--verify-r2` 要用（R2 远端 `r2:cloude`） |
| YSM jar | 用本包 `mods/` 里的 |
| Minecraft 1.20.1 Forge 的 `libraries` 目录 | 只拼 classpath，**不会启动 Minecraft** |
| YSM 原生库（Linux 版） | 从 jar 里解出 `META-INF/native/libysm.so` |
| 供体 VRM | `make_npr.py` 默认读 `~/ysm/efdata/models-v15/pelica/pelica.vrm`。可以用原包的 `ysm/model/pelica/pelica.vrm` 代替（这个文件里就带 `ENDFIELD_npr` 扩展；公开仓库不含模型） |

路径都在 `env.sh` 里，可以用环境变量覆盖：

| 变量 | 作用 |
|---|---|
| `YSM_JAR` | 要验证的 YSM jar。换 jar 后要重跑 `setup.sh` |
| `MC_LIBS` | Minecraft `libraries` 目录 |
| `YSM_NATIVE_PATH` | `libysm.so` 的路径 |
| `SEVENZ` | `7zz` 的路径 |
| `HEAVY` | 构建机上的内存闸脚本，不存在时直接运行，可以不设 |
| `ONBOARD_BUILD` | 探针的编译输出目录，默认是工具目录下的 `build/` |

### 2.2 命令

```bash
cd 工具/模型快速导入工具包/tools/onboard
export YSM_JAR=/path/to/mods/YSM-3.0-3DMODEL-1.20.1-Forge.jar
export MC_LIBS=/path/to/.minecraft/libraries
unzip -p "$YSM_JAR" META-INF/native/libysm.so > ~/libysm.so && export YSM_NATIVE_PATH=~/libysm.so
# 供体：onboard.py 调 make_npr 时不带 --donor，所以把原包的 pelica.vrm 放到默认位置
mkdir -p ~/ysm/efdata/models-v15/pelica && cp /path/to/ysm/model/pelica/pelica.vrm ~/ysm/efdata/models-v15/pelica/
bash setup.sh            # 检查环境，对着 $YSM_JAR 编译 GenCheck、LocoDump、StartupProbe
python3 onboard.py --archive "某角色_by_某作者.zip" --zip --keep --out ~/onboard-out
```

| 选项 | 作用 |
|---|---|
| `--archive 文件…` / `--dir 文件夹…` | 本地压缩包（zip 按 GBK 解文件名，rar/7z 用 7zz），或已解压的文件夹 |
| `--r2 对象名…` / `--list list.txt` | R2 上的压缩包，或每行一个对象名的清单 |
| `--all-models` | 一个包里有几个模型文件时，每个各出一个文件夹。默认只取最大的那个 |
| `--name 名字` | 只有一个输入时指定文件夹名。默认取压缩包名去掉 `_by_…` |
| `--out 目录` | 产物目录 |
| `--zip` / `--keep` | 打 zip / 保留整理好的文件夹 |
| `--no-npr` | 不生成渲染包 |
| `--upload 前缀` | 全部检查通过才上传 `r2:cloude/<前缀><名字>.zip`，然后下载回来核对 md5 |
| `--verify-r2 前缀` | 换 jar 后，把 R2 上已经转好的 zip 用新 jar 的模型系统重新加载一遍 |

### 2.3 示例：加一个新的 PMX 模型

1. **准备**：压缩包保持原文件名，模型名就从文件名来。例如 `某角色_by_某作者.zip` 里有 `某角色.pmx`、`武器.pmx` 和 `tex/`。
2. **转换和检查**：`python3 onboard.py --archive "某角色_by_某作者.zip" --zip --keep --out ~/onboard-out`。
   工具会逐个做下面这些事：
   - 解压。
   - 选模型：按大小排序，取 PMX/PMD/VRM/XPS 里最大的一个，和 YSM 一样。
   - 检查 PMX（`pmxinfo.py`）：标准骨、标准表情、刚体、缺贴图、半透明材质、UV 超出 0～1。
   - 整理到 `~/onboard-out/某角色/`：模型放在根目录，同级文件原样保留，其他模型文件（`武器.pmx`）删掉。
     写 `humanoid.json`（`{"cloth_colliders": true}`），再用 `make_npr.py` 写渲染包。
   - 验证：GenCheck、LocoDump + 检验图、StartupProbe 两轮。
   - 打 zip。
3. **看报告**：先看 `summary.md`，再看 `某角色.report.json`。
   - 必须全部满足：`import_ok` 为 true、`molang_failures` 为 0、`system.loaded` 为 true、`npr_in_converted` 为 true。
   - `issues` 里列出的问题，按 2.7 处理。
4. **看图**：打开 `某角色.thumb.png`。
   - 骨架、蒙皮、走路姿势对不对；
   - 带贴图的正面和背面有没有缺图、贴错、颜色或透明度不对。
5. **修问题**（可选）：
   - 删武器材质（2.8）、写 `humanoid.json`（骨映射、丝袜、布料开关）、重新跑 `make_npr.py`（3.3）；
   - 改完用 `python3 onboard.py --dir <改好的文件夹> --out <另一个目录>` 重新验证。
     **`--dir` 不要指向 `--out` 里的同名文件夹：工具会先删掉目标文件夹再复制。**
6. **放进游戏**：
   - 把 `某角色/` 整个复制到服务端 `ysm/model/`，执行 `/ysm model reload`，用 `/ysm model errors` 看有没有失败；
   - `/ysm auth` 授权；有 ysmguard 再 `/ysmguard pack export`；
   - 客户端日志出现 `Endfield NPR package of model <哈希>: …`，说明读到了渲染包。
7. **调物理**（可选）：在 `humanoid.json` 里试 XPBD、裙摆连环、裙子连接（4.5），`/ysm model reload` 后看效果。

### 2.4 VRM 模型

- VRM 一样可以走 onboard.py：整理文件夹、GenCheck、StartupProbe。但 `make_npr.py` 只处理 PMX，所以 VRM 不会自动生成渲染包。
- VRM 自带 `ENDFIELD_npr` 扩展时（原包的 24 个 VRM 模型都带），用扩展里的渲染包。没有扩展时，可以在旁边手写一个 `endfield_npr.json`，格式见 3.1。
  完全没有渲染包的模型用通用外观。
- 原包 24 个 VRM 模型的 `materials`（材质参数和贴图）由 `工具/npr_materials` 从 Unity 材质导出写入，只适用于这些模型。

### 2.5 产物

都在 `--out` 指定的目录里：

| 文件 | 内容 |
|---|---|
| `<名字>/`（`--keep`）或 `<名字>.zip`（`--zip`） | 可以直接放进 `ysm/model/` 的文件夹，zip 的顶层目录就是模型名。里面是：模型（在根目录）、同级的贴图等文件、`humanoid.json`、`endfield_npr.json`、`npr/*.png` |
| `<名字>.report.json` | 检查结果：骨骼、表情、刚体、材质、问题列表、导入日志、渲染包内容、`system`（模型系统加载）、上传位置和 md5 |
| `<名字>.thumb.png` | 姿势检验图。不带贴图的站立和走路（正面、侧面），用来看骨架、蒙皮和动作重定向；带贴图的正面和背面（用转换后的图集渲染），用来看缺图、贴错、颜色和透明度。半透明在图里按 0.5 二值化 |
| `summary.md` | 每个模型一行：导入、面数、表情、弹簧、虹膜材质、问题、上传位置 |
| `<名字>.verify.json`、`verify.md` | 只有 `--verify-r2` 才有 |

### 2.6 怎么检查（GenCheck、StartupProbe、检验图）

- **GenCheck**：用 YSM jar 的导入器转换一遍，再用 YSM 自己的 Molang 编译器编译全部动作。日志里要有这几行：
  - `<模型>.pmx: 11820 Molang strings, 0 compile failures, 0 mixed vectors`，**失败数必须是 0**；
  - `springs 213 chains, 576 joints, 274 colliders`；
  - `NPR package … bytes, 14 images, keys [format, shading, ramps, skinLut, iris, materials, face, atlas, sheer]`。

  前面还有导入器自己的日志：`[YSM] MMD physics …`、`[YSM] cloth colliders …`、`[YSM] gacha springs …`、`[YSM] anti-clip …`、`[YSM] texture repeat …`。
  单独运行（路径要用绝对路径）：

  ```bash
  . ./env.sh; cd "$ONBOARD_BUILD" && java -Xmx2g -cp "$ONBOARD_BUILD:$YSM_JAR:$CP" \
      com.elfmcys.ysm.format.parser.GenCheck /绝对路径/某角色/某角色.pmx
  ```

- **StartupProbe**：用 YSM 真实的模型系统加载这个文件夹，和游戏里一样，包括目录扫描、源文件采集、转换和缓存。
  - 加载两轮，第二轮复用第一轮的转换结果。
  - 报告里的 `system.loaded` 必须是 true：第一轮的本地模型列表里有它，而且两轮都是 0 错误。
  - GenCheck 读文件比游戏宽松，源文件层的错误（例如贴图路径大小写）只有这一步查得出来。
- **检验图**：LocoDump 离线摆姿势，`thumb.py` 渲染。一批模型时把所有 `*.thumb.png` 拼成一张总览图，逐个看。
- **游戏里**：
  - `/ysm model errors`；
  - 渲染模组配置 `debugView=8` 按类别上色（3.4），可以检查皮肤、头发、布料、眼睛分得对不对；
  - 日志 `Endfield NPR package of model …`。

### 2.7 常见问题

| 问题 | 怎么发现 | 处理 |
|---|---|---|
| 单独的武器、道具模型（同一包里的 `武器.pmx` 等） | 一个包里有多个模型文件 | YSM 只取文件夹根目录最大的模型文件，onboard.py 整理时也会删掉其他模型文件，一般不用管 |
| 武器、道具做在主 PMX 里 | 材质名是 武器、Weapon、剑、枪、刀、Gun、Sword、Glock、Knife，或者单独用一张道具贴图 | 用 pmxstrip 删掉这些材质（2.8）。只删明确是武器、道具的，拿不准的保留（菲欧妮背后的翅膀、叶瞬光的长飘带）。YSM 没有“隐藏材质”的键：`material_alpha` 只改不透明度，物理链还在 |
| 多套衣装 | 包里有多个 PMX；或一个 PMX 含几套部件（如芙铃全部件） | 多个 PMX：加 `--all-models`，每套各出一个文件夹。一个 PMX 含几套：每套复制一份，用 pmxstrip 删掉其他套的材质。本套部件在 PMX 里不透明度是 0（靠材质变形切换）时，用 pmxstrip 的 `set_alpha` 设成 1（芙铃 P2/P3 就是这样） |
| 半透明眼影、阴影叠加片（`EyeShadow`、`目影`、`发影`） | 报告“半透明叠加片” | 在 YSM 里常显示成白片或暗带，或者挡住眼睛。看了检验图或进游戏确认后，用 pmxstrip 或 PMXEditor 删掉这个材质的面。v19.54 删了绝区零 11 个模型的 `目影`，v19.55 删了小刻的 `目影`、`发影` |
| 平铺 UV（坐标超出 0～1） | 报告“UV 超出 0～1” | v19.51 起导入器在图集里按重复次数铺开（区域最多是贴图的 4 倍像素），报告里这一项现在只是提示。总块数超过 64 的照旧夹紧，日志是 `[YSM] texture repeat: material … over 64: its uv clamps to 0..1`（例如千夏的“肌”）。只有这种情况需要在 Blender 里把 UV 折回 0～1，或者把平铺烘焙成普通贴图 |
| 丝袜认错 | 材质名命中 `sock｜stocking｜tights｜pantyhose｜丝袜｜黑丝｜裤袜｜袜｜ストッキング｜タイツ｜ニーソ｜靴下｜ソックス` 的都按丝袜着色 | 袜子上的金属件、logo，以及名字带“袜”的上衣会被误认。在 `humanoid.json` 写 `"stockings": ["真正的袜子材质"]`，写 `[]` 表示没有丝袜。改完重跑 `make_npr.py`，让丝袜下的肤色按新的列表重新量（3.4） |
| 脸部里外翻转（MMD 靠双面显示） | 脸上有反向光影、红色皮肤边缘色块；脸部 SDF 是噪点 | v19.55 起导入器先平滑法线、再按法线翻正三角形。新版 `make_face_sdf.py` 烘 SDF 前也会把整张脸翻向外，旧版没有这一步。脸部 UV 左右对称低于 95% 时不生成 SDF |
| 缺标准骨 | 导入失败或姿势错 | `humanoid.json` 写骨映射，例如 `{"hips": "骨名", "leftUpperArm": "骨名"}`（4.5） |
| 标准表情少 | 不眨眼、没口型 | 在 PMXEditor 里把形态键改成标准名（まばたき、あ…） |
| 没有刚体 | 头发、裙摆不动 | 只能在模型里补物理 |
| 缺贴图 | 那个材质显示纯色 | 找回贴图，放到 PMX 写的相对路径（查找不区分大小写） |
| 虹膜、脸部材质没认出 | 渲染包里没有 `iris` 或 `face` | `make_npr.py --iris 材质名`、`--face 材质名` |
| 格式不支持 | `no PMX/PMD/VRM/XPS model in the archive` | FBX + .uemodel、只有 .blend 的导入不了，跳过 |
| `PMX text length out of range`、`NoSuchFileException …/textures` | 游戏里整个模型加载失败 | v19.12 之前 YSM 的 bug，用本包的 jar 就没有 |

### 2.8 删材质：pmxstrip

`pmxstrip.py` 在 `工具/模型快速导入工具包/tools/onboard/pmxstrip.py`。v19.51、v19.54、v19.55 删武器和眼影片用的都是它。

```bash
python3 pmxstrip.py 原.pmx 新.pmx 材质名 [材质名 …]      # 输出 JSON 摘要
python3 pmxstrip.py 原.pmx 新.pmx '#12'                  # 重名材质：按序号（从 0 起）只删第 12 个
```

- 支持 PMX 2.0 / 2.1。
- 删掉的东西：
  - 这些材质的面和材质记录（材质变形里的序号重新编排）；
  - 只被它们用到的顶点，以及顶点变形、UV 变形里对应的项；
  - 只挂在这些顶点上的骨骼（及其无权重的子骨骼）的刚体，以及连着这些刚体的关节（冲量变形重新编排）。
- 骨骼一根不删，骨骼序号不变。
- 改不透明度只能从 Python 调：`pmxstrip.strip("原.pmx", "新.pmx", ["要删的材质"], {"本套材质": 1.0})`。
- **总是写到新文件**，确认后再替换。onboard.py 整理出的文件夹里，文件是解压目录的硬链接，要先删掉链接再放新文件，不要直接覆盖写。
- 删完重跑 `make_npr.py`（材质表变了），再验证一遍（2.6）。

---

## 3. 修改 NPR 渲染（endfield_npr）

渲染分三层：

1. **每个模型的渲染包**：随模型一起转换、下发和加密，按模型 ID 对应。
2. **客户端的全局配置**：`config/endfield_npr/endfield_npr.properties`。
3. **渲染模组本体**：Java 和着色器。

没有渲染包的模型用通用外观：程序生成的色带、通用参数，没有 LUT、SDF 和 matcap。

### 3.1 每个模型的渲染包：`endfield_npr.json` 的键

- **从哪里读**：
  - PMX/PMD/XPS 读模型文件旁边的 `endfield_npr.json`；
  - VRM 读 glTF 扩展 `ENDFIELD_npr`，VRM 没有扩展时才读旁边的 `endfield_npr.json`。
- **两种写法的区别**：两者内容相同，只是图片的写法不同。旁边文件写 `{"png": "npr/x.png"}`（相对模型文件夹），VRM 写 `{"image": <glTF 图片序号>}`。
- **材质标记**：`{"material": "<材质名>", "uv"?: [u, v, w, h]}` 是一个“材质标记”。导入时换成这个材质在图集里的矩形 `rect`；`uv` 可以缩小到材质贴图的一部分。
- **导入时加的键**：顶层加 `atlas`，有半透明衣物时加 `sheer`。
- **写错会怎样**：不是 JSON、图片不是 PNG 或找不到、材质不存在，都会让导入失败，`/ysm model errors` 显示原因。

| 键 | 内容 | make_npr 怎么写 |
|---|---|---|
| `format` | 1 | 写 1 |
| `shading` | `skin`、`face`、`hair`、`cloth`、`eye` 各 4 个数：[光滑度, 高光, 阴影亮度, 阴影饱和度]；`skinRimOffScale`、`faceSkinRimOffScale`、`faceRimOffScale`；`sdfRimColor`（3）；头发各向异性 `hairAniso`（4）、`hairSpecMask`（2）、`hairAniso2`（2）、`hairAnisoColor2`（3）；描边 `outlineWidth`、`outlineOffsetZ`（4 个数：皮肤、脸、头发、布料）、`outlineColorSkinCloth`、`outlineColorHairEye`（4） | 照抄供体（默认佩丽卡） |
| `ramps` | 漫反射色带 `skinRD`、`faceRD`、`eyeRD`、`hairRD`、`clothRD`，高光色带 `clothRS`、`hairRS` | 照抄供体。鸣潮模型的 `skinRD` 另外算（3.3） |
| `skinLut` | 皮肤、脸、眉毛的阴影色 LUT | 照抄供体 |
| `iris` | `material`（虹膜材质名）、`matcap`、`matcapColor`、`matcapNormalScale` | 按材质名猜虹膜，matcap 取自供体 |
| `face` | `material`（脸部皮肤材质名）、`sdf`、`sdfMask`。VRM 另外还有 `highlight`、`highlightVector` | `make_face_sdf.py` 从模型自己的脸烘出 |
| `sclera` | 眼白层列表 `[{"material", "uv"}]`，最多用 6 个 | `make_sclera.py` 找 |
| `materials` | `<材质名>: {"material", "maps": {种类: {"png"}}, "params": {Unity 参数}}`。种类有：按图集对齐的 `prop`、`emission`、`normal`、`splitNormal`、`outlineMask`、`browMask`、`baseAlpha`，平铺的 `line`、`parallax` | 只在材质贴图旁边有 `*_rmo`、`*_n` 时生成 `prop`、`normal` 和 `_BumpScale` |
| `stockings` | 被当成丝袜的材质名，只作记录：渲染模组不读，真正决定丝袜类的是导入器（`humanoid.json` 的 `stockings` 或名字规则） | 按同一规则写 |
| `stocking_skin` | 丝袜下的肤色（sRGB，3 个数） | 从皮肤材质的像素量出来 |
| `silkStockings` | `_SilkStockings*` 参数（3.4） | 手填，重新生成时保留 |
| `overlays` | 眼周叠加阴影卡片（原包 VRM 专用：眼白阴影、刘海阴影等） | 不生成 |

完整格式见 `文档/模型包格式-BUNDLE-CONTRACT.md`。

### 3.2 `npr/` 里的图

以 `_刘莳皮肤/npr/` 为例：

| 文件 | 内容 | 来源 |
|---|---|---|
| `ramp_skinRD.png`、`ramp_faceRD.png`、`ramp_eyeRD.png`、`ramp_hairRD.png`、`ramp_clothRD.png`、`ramp_clothRS.png`、`ramp_hairRS.png` | 色带。按渲染模组的格式：alpha 是受光遮罩，颜色只取色相，亮侧为白 | 供体；鸣潮的 `skinRD` 用模型自带的或生成的暖色色带 |
| `skin_lut.png` | 皮肤 LUT | 供体 |
| `iris_matcap.png` | 虹膜 matcap | 供体 |
| `face_sdf.png`、`face_sdf_mask.png` | 脸部阴影阈值图（值 = (R+G)/2）和遮罩（G 在耳朵、下巴底等侧向处过渡到普通光照） | 模型自己的脸，渲染模组对另一侧镜像读取 |
| `prop_<贴图名>.png` | `_MetallicGlossMap` 格式：r 金属度 =（rmo.g − 0.3）/ 0.4，截断到 0～1；g 高光 1；b 阴影权重和雨天湿润度（rmo.b）；a 光滑度 1 − rmo.r。缩到 1024，只在布料类上生效 | 材质贴图旁边的 `<名>_rmo.png`（文件名末尾的日期忽略） |
| `normal_<贴图名>.png` | 切线空间法线，`_BumpScale` 为 1 | `<名>_n.png` |

### 3.3 make_npr 怎么生成

```bash
python3 make_npr.py <模型文件夹> [--model X.pmx] [--donor 供体.vrm] [--iris 材质|none] [--face 材质|none] \
    [--no-sclera] [--no-maps] [--stockings 名1,名2|none] [--skin-ramp auto|donor|ww|文件] [--game auto|ww|other]
```

- **输出**：重写 `<模型文件夹>/endfield_npr.json` 和 `npr/*.png`。已有的 `silkStockings` 会保留。
- **默认模型**：文件夹里最大的 `.pmx`。
- **各项的来源**：
  - `shading`、`ramps`、`skinLut`、matcap：取自供体 VRM 的 `ENDFIELD_npr`；
  - 脸部 SDF：`make_face_sdf.py`；
  - 眼白：`make_sclera.py`；
  - 逐材质贴图：`material_maps`。
- **两个子工具可以单独跑**：`python3 make_face_sdf.py <模型文件夹>`、`python3 make_sclera.py <模型文件夹>`。
- **脸部 SDF 的做法**：
  - 光从正前方经角色右侧绕到正后方，取 17 个角度，在 UV 上烘出黑白阴影图；
  - 用距离场插值，按渲染模组的阈值曲线换算；
  - 脸部材质按名字猜（face、顔、脸…），猜不准用 `--face` 指定。
- **鸣潮皮肤色带**：
  - 什么算鸣潮模型：`--game ww`，或者文件夹名、模型名里有“鸣潮”“Wuthering”，或者文件夹里有库洛的 `T_*_Skin.png`；
  - 有模型自带的色带（`T_*_Skin.png`、MMD 转换的 `toon_skin.png`）就用自带的；没有就生成暖色色带；
  - `--skin-ramp` 可以强制指定。
- **改完生效**：服务端 `/ysm model reload`。模型会重新转换并换新 ID（4.6）。有 ysmguard 的话重新导出模型包。

### 3.4 改类别、丝袜、silkStockings、materials

**类别（皮肤、脸、头发、布料、眼睛、金属、丝袜）**

类别由 YSM 导入器决定，写进“类别图”（高光图的蓝通道：5 眼、10 布料、33 丝袜、115～135 头发、150 皮肤、160 脸）。
渲染模组按类别选着色方式。导入器逐个三角形判断，按顺序：

1. 材质名像眼睛（`瞳｜眼球｜白目｜ハイライト｜eye｜iris｜pupil`，不含 eyebrow、eyelash、eyelid、eyeline），或一半以上权重在眼骨（含 `両目`）下 → **眼**；
2. 材质名像头发（`髪｜发｜髮｜hair｜ヘア｜kami｜ponytail｜twintail｜bang｜fringe｜ahoge…`），或一半以上权重在头发骨下 → **头发**；
3. `humanoid.json` 的 `stockings` 里列出的材质（没写这个键时按丝袜名字规则） → **丝袜**；
4. 材质名像金属（`金属｜metal｜銀｜金｜steel｜iron｜silver｜gold｜chrome｜armor｜武器｜weapon｜gun｜sword｜blade…`） → **金属**；
5. `颜｜顔｜脸｜臉｜face｜kao` → **脸**；`肌｜皮肤｜皮膚｜skin｜hada` → **皮肤**；`服｜衣｜cloth｜shirt｜skirt｜dress｜coat｜jacket｜pants｜靴｜shoe｜boot｜sock｜glove｜ribbon｜uniform…` → **布料**；
6. 其余：七成以上权重在头上的算脸部（被表情带动的算五官），再剩下的按颜色分成皮肤或布料。

除了丝袜，**没有覆盖类别的键**。要改类别，就在 PMXEditor 里改材质名（例如把头饰改成含 `cloth` 的名字），再重新导入。
游戏里用渲染模组配置 `debugView=8` 检查：眼睛品红、脸黄、皮肤橙、头发绿、布料蓝、金属灰。
PMX 渲染包里的 `materials` 只带贴图，不决定类别。原包 VRM 另有 `classFromMaterials`（默认 true），按渲染包里每个材质的着色器分类。

**丝袜**

1. `humanoid.json` 写 `"stockings": ["材质名", …]`（`[]` 表示没有），决定哪些材质是丝袜类。
2. 重跑 `make_npr.py`：更新 `stockings` 记录，并按这些材质量出 `stocking_skin`。
3. 客户端的总开关是 `stockingShading`（默认 true），丝袜着色在 `npr_silk.glsl`。到 MINIMAL 档或描边里，丝袜按普通布料画。

**silkStockings（逐模型的丝袜参数）**

- 写在 `endfield_npr.json` 顶层，键是 Unity 材质参数名。一个数写成 `[v]`，颜色写成数组。
- 没写的项用佩丽卡 `cloth_04` 的值：
  - `_SilkStockingsColor` `[0, 0, 0, 1]`
  - `_SilkStockingsMinAffect` `[0.55]`、`_SilkStockingsMaxAffect` `[0.9]`
  - `_SilkStockingsSpecularInt` `[0.0528]`、`_SilkStockingsSpecularFalloff` `[0]`、`_SilkStockingsSpecularMinAtMinWetness` `[1]`
  - `_SilkStockingsAnisoDirection` `[-1]`
  - `_SilkStockingsDryColor`、`_SilkStockingsWetColor` `[1, 1, 1]`

```json
"silkStockings": {"_SilkStockingsColor": [0.05, 0.05, 0.06, 1], "_SilkStockingsMinAffect": [0.4], "_SilkStockingsMaxAffect": [0.85]}
```

**materials（逐材质贴图和参数）**

- 新增贴图：把 PNG 放进 `npr/`，在对应材质下加 `"maps": {"normal": {"png": "npr/xxx_n.png"}}`，并按需写 `"params"`（例如 `"_BumpScale": 1.0, "_UseBumpMap": 1.0`）。
- 按图集对齐的贴图用材质自己贴图的 0～1 UV，渲染模组把它缩放进这个材质的图集矩形。
- 共用一块图集区域的材质（同一张底图、同一颜色和透明方式）分不开，渲染模组按值合并，日志会写 `share one atlas region`。
- 全局倍率在客户端配置里：`materialMaps`、`normalMapStrength`、`propMetal`、`emissionScale`。

**透明度**：`humanoid.json` 的 `"material_alpha": {"材质名": 0～1}` 直接指定材质的不透明度。

### 3.5 全局配置

- **文件**：`config/endfield_npr/endfield_npr.properties`（客户端）。
  - 第一次启动时由渲染模组写出。
  - 文件一改就生效：每秒检查一次修改时间。只有 `mapResolution`、`mapBudgetMB` 对之后加载的渲染包才生效。
- **完整的键和英文注释**：`源码/渲染模组/endfield_npr/config-default/endfield_npr.properties`。
- **旧配置的迁移**：
  - configVersion 8～14：原地迁移，你改过的值保留，只有仍是旧默认值的键换成新默认值；
  - 4～7：备份成 `endfield_npr.properties.v<旧版本>.bak` 后迁移；
  - 其他版本：备份后整个换成当前默认。
- **包里那份**：`config/` 下的就是当前默认值（configVersion 15）。已经有配置的客户端不用复制，旧版本会自动迁移。

| 类 | 键（默认） | 作用 |
|---|---|---|
| 总开关 | `enabled`（true）、`outline`（true）、`outlineScale`（1.0） | NPR 着色、描边壳、描边宽度倍率 |
| 抗锯齿 | `antiAliasing`（msaa：msaa、ssaa 或 off）、`aaSamples`（4）、`aaHeroSize`（0.25）、`aaOthers`（msaa） | 近景角色的抗锯齿 |
| 分档（LOD） | `lodTiers`（true）、`lodMidDistance`（10 格）、`lodFarDistance`（20 格）、`lodMaxFull`（4）、`lodMaxNpr`（12）、`lodHysteresis`（0.15） | 10 格内且最近 4 个用 FULL 完整效果，之外用 REDUCED（简化），20 格外用 MINIMAL（最简）。用望远镜、倍镜时距离按放大倍数缩小。调小 `lodMaxFull` 最省 |
| 分档细节 | `lodMidMeshLevel`（1）、`lodFarMeshLevel`（2）、`lodMidOutline`（0）、`lodMidSheer`（false）、`lodMidHairAniso`（false）、`lodMidFaceSdf`（false）、`lodYsmDistance`（0 = 永不交还 YSM） | REDUCED、MINIMAL 档用的模型精度，以及中档保留哪些效果 |
| 动作分档 | `animLod`（true）、`animLodSizes`、`animLodMaxFullRate`（8）、`animLodOffscreenInterval`（8） | 远处、画面外的角色降低姿势更新频率 |
| 远处渐隐 | `fadeMode`（alpha：alpha 或 dither）、`fogFadeStart`（0.18）、`fogFadeEnd`（0.40）、`fogStrength`（1.0）、`fogTint`（0.2） | 在游戏雾距的 18%～40% 之间平滑透明消失，颜色偏向雾色。超过终点后任何路径都不画，包括 YSM 回退绘制和阴影 |
| 镜头在水下 | `underwaterFadeStartBlocks`（8）、`underwaterFadeEndBlocks`（20），为 0 时改用 `underwaterFadeStart`（0.2）、`underwaterFadeEnd`（0.5）按原版水下雾距的比例 | 水下看别的角色的渐隐距离 |
| 从水上看水下 | `submergedFadeStart`（0.3）、`submergedFadeEnd`（4.0）、`submergedMinOpacity`（0） | 视线穿过多少格水后，角色在水下的部分淡到多少 |
| 水体 | `underwaterStrength`（1.0，0 = 关掉所有水效果）、`waterRefraction`（1.0 = 1080p 下最多 10 像素）、`waterRippleScale`、`waterRippleSpeed`（1.0） | 水色、水下散射光、屏幕空间折射（只在 `fadeMode=alpha` 时有） |
| 衣物 | `sheerFabric`（true）、`stockingShading`（true）、`clothDepthBias`（0.01 格） | 半透明衣物、丝袜着色；布料在深度测试时前移 1 厘米，盖住浅穿模 |
| 逐材质贴图 | `materialMaps`、`normalMapStrength`、`propMetal`、`emissionScale`（都是 1.0 或 true） | 渲染包 `materials` 的开关和倍率 |
| 光影包 | `packShadowCast`（true）、`sceneShadow`（true）、`selfShadow`（true）、`depthPrepass`（true） | 投影进光影包阴影、接收场景阴影、自阴影、深度预写（地面 AO） |
| 光照 | `localLights`（true）、`fillLight`（0.6）、`netherLight`、`endLight`（1.0） | 附近发光方块、暗处补光、下界和末地主光 |
| 眼睛 | `eyeBrightness`、`irisBrightness`、`scleraBrightness`、`eyeShadow`、`eyeHighlightBoost` 等 | 眼睛、眼白、高光点 |
| 雨水 | `rainEffect`（true）、`rainStrength`、`wetStrength`、`rainDropSpeed`（3）、`waterDrip`（1.0）等 | 淋雨、湿身、出水后滴水 |
| 第一人称 | `fpArms`（true） | 第一人称手臂也用 NPR 着色 |
| 内存 | `packagePreload`（false）、`packageBudgetMB`（256）、`packageIdleSeconds`（180）、`mapBudgetMB`（48）、`mapCacheMB`（256） | 渲染包的显存预算和回收、逐材质贴图的磁盘缓存（`.ysm/endfield_npr/cache`） |
| 调试 | `debugTiming`（false）+ `debugTimingSeconds`（10）、`debugView`（0；8 = 按类别上色）、`debugClones`（0） | 每 10 秒一行耗时日志、着色调试视图、复制本人做多人压测 |

YSM 自己的客户端配置是 `config/ysm-client.toml`，和渲染、物理有关的键：

| 段 | 键（默认） | 作用 |
|---|---|---|
| `[general]` | `GpuSkinning`（true） | 主画面和光影阴影的模型用显卡蒙皮，出问题先关掉对比 |
| `[general]` | `ModelGpuBudgetMB`（768）、`ModelCpuCacheMB`（768）、`ModelRetentionCount`（高配 30、低配 10） | 模型贴图的显存预算、内存缓存、显存里保留几个模型 |
| `[general]` | `ModelPreload`（true）、`ConversionThreads`（2，范围 1～8） | 进服预加载界面、同时转换几个模型 |
| `[physics]` | `OwnClothIsland`（true）、`ClothIslandNearest`（2）/`ClothIslandDistance`（16 格） | 自己、以及最近几个 16 格内的玩家跑 XPBD 布料 |
| `[physics]` | `CrowdSpringRate`（30 Hz）、`SpringsOffDistance`（24 格）、`SpringsNearest`（0 = 不限）、`PlayerSetupBudgetMs`（2） | 其他玩家的弹簧频率、多远以外关闭物理、每 tick 装载玩家的时间预算 |
| `[physics]` | `ShadowCasterNearest`（4）、`ShadowCasterDistance`（16 格） | 开光影包时哪些玩家画阴影 |

### 3.6 着色器源码在哪

都在 `源码/渲染模组/endfield_npr/` 下：

| 位置 | 内容 |
|---|---|
| `src/main/resources/assets/endfield_npr/shaders/core/npr_character.vsh`、`.fsh` | 身体着色：色带、GGX 高光、头发 Kajiya 高光、脸部 SDF、边缘光、雨水、水体与渐隐（`nprMedia`）、丝袜、半透明 |
| `…/shaders/core/npr_outline.vsh` | 描边壳 |
| `…/shaders/core/npr_overlay.vsh`、`.fsh` | 叠加阴影层（眼白阴影、刘海阴影） |
| `…/shaders/core/*.json` | 各着色程序的定义（uniform、采样器） |
| `…/shaders/include/` | `npr_silk.glsl`（丝袜）、`npr_sheer.glsl`（半透明衣物）、`npr_rain.glsl`、`npr_rain_drops.glsl`、`npr_rain_asm.glsl`（雨水湿身）、`npr_lights.glsl`（局部光、补光）、`npr_maps.glsl`（逐材质贴图）、`npr_normal.glsl`（法线）、`npr_eyebrow.glsl`（眉毛透过刘海）、`npr_outline_mask.glsl` |
| `…/shaders/raw/npr_depth.vsh`、`.fsh` | 深度预写 |
| `src/main/java/com/ysmnpr/endfield/` | Java：`NprRenderer`（主流程）、`CharacterCapture`（接管 YSM 绘制）、`NprLod`（分档）、`ModelPackage*`（读渲染包）、`NprConfig`（全部配置键和默认值）。`NprWaterLayer`（水下折射合成）、`NprMsaa`、`NprDepth`、`FaceCrackFill` 里有内嵌 GLSL |

YSM 一侧的着色器在 `源码/YSM分支源码/src/main/resources/assets/ysm/shaders/`：GPU 蒙皮的 `compute/gpuskin_quads.comp`、`gpuskin_vertices.comp`，
以及 YSM 卡通着色 `core/ysm_toon.*`。

### 3.7 重新编译渲染模组（build.sh）

不用 Gradle。步骤：javac → jar → ForgeAutoRenamingTool 把 Mojang 名字转成 SRG。

1. **准备**：
   - JDK 17（`javac`、`jar`）和 python3；
   - Forge 1.20.1-47.4.3 客户端安装后的 `libraries` 目录。里面要有：
     - `net/minecraft/client/1.20.1-20230612.114412/` 下的 srg jar 和 mappings；
     - `mcp_config` 的 mappings；
     - ForgeAutoRenamingTool。
2. **一次性生成编译依赖**：在 `源码/渲染模组/endfield_npr/` 下运行 `tools/remap-mc.sh <libraries 目录>`。
   - 它在 `$MCDEV`（默认 `~/ysm/npr/mcdev`）生成 `client-moj.jar`、`forge-client-moj.jar` 和 `libs/`。
   - 它第一步跑 `tools/genmap.py`，重新生成 `tools/moj2srg.tsrg`。这一步固定读 `~/mc/client/libraries` 下的映射文件（公开仓库不带现成的 `moj2srg.tsrg`）。
3. **放入 YSM jar**：把 YSM jar 复制进 `$MCDEV/libs/`，或者编译时用 `YSM_JAR=/path/to/ysm.jar ./build.sh` 指定。
4. **编译**：运行 `./build.sh`，得到 `build/endfield_npr-<版本>.jar`。版本号取自 `src/main/resources/META-INF/mods.toml` 的 `version`。
5. **替换**：着色器打包在 jar 里，改了着色器或 Java 都要重新编译，替换客户端 `mods/` 里的渲染模组。

---

## 4. 模型目录与动作

### 4.1 目录结构

```
ysm/model/
├── pelica/                      VRM 模型（带 ysm.json）
│   ├── ysm.json                 model、arm、texture = pelica.vrm；animation.main = main.animation.json；animation.fp_arm = pelica.vrm（生成）
│   ├── pelica.vrm               网格、贴图、VRM 弹簧、ENDFIELD_npr 渲染包
│   ├── main.animation.json      第三人称动作集（以前的导入器生成后随包发，约 1.5～1.6 MB）
│   ├── humanoid.json            导入开关（4.5）
│   └── animations/              （可选）你自己的动作叠加：main.animation.json、fp_arm.animation.json
├── _刘莳皮肤/                    PMX 模型（没有 ysm.json）
│   ├── GirlsFrontline LiushihSSR0101.pmx   根目录里最大的模型文件就是主模型
│   ├── Textures/ normalmap/ spa/ …          PMX 引用的贴图（相对路径，查找不区分大小写）
│   ├── humanoid.json
│   ├── endfield_npr.json        渲染包（3.1）
│   ├── npr/*.png                渲染包的图（3.2）
│   └── animations/              （可选）同上
└── uploads/<UUID>/              玩家上传的模型（服务端）
```

- **人形模型文件夹**：没有 `ysm.json` 和 `main.json`，根目录有 `.vrm`、`.pmx`、`.pmd`、`.xps`、`.mesh` 或 `.mesh.ascii` 文件。
  - 取最大的那个，一样大时取名字排序靠前的；
  - 骨架、动作、物理、表情都在导入时生成。
- **有 `ysm.json` 的文件夹**按 `ysm.json`，原包的 24 个 VRM 模型就是这样。
- **文件夹名**：会出现在 `/ysm auth` 等命令的模型地址里（例如 `local:pelica`）。

### 4.2 动作文件在哪

| 动作 | 位置 | 怎么改 |
|---|---|---|
| 24 个 VRM 模型的第三人称动作 | `ysm/model/<名>/main.animation.json`（静态动作集，由 `ysm.json` 指定） | 直接改，或者写叠加文件（4.3） |
| VRM 模型的第一人称手臂（`fp_arm`） | 导入时从 VRM 生成（手指握持在 `parallel2`） | 叠加 `animations/fp_arm.animation.json` |
| 69 个 PMX 的全部动作 | 导入时生成，只存在转换缓存里，没有文件 | 叠加文件 |
| 叠加文件 | `<模型文件夹>/animations/main.animation.json`、`animations/fp_arm.animation.json`，或者 `humanoid.json` 的 `"animations": {"main": "…", "fp_arm": "…"}`（相对模型文件所在目录） | 同名片段替换生成的或自带的片段，其他片段追加 |
| 生成动作用的数据 | YSM jar 里的 `com/elfmcys/ysm/format/parser/endfield_locomotion.json`（女性角色的走、慢跑、疾跑循环，起步、停步，走路循环）、`tacz_soldier.json`（持枪和步枪射击）和 `humanmega_female.json`（HumanMega 女性动作：手臂、拔枪、持枪、挥击、匍匐的腿；这两份动作数据由作者借助 AI 在 Blender 中 K 帧后导回 Unity，是作者在研小游戏的自制动作） | 4.7 |
| 其余动作组（tac 等，以及兼容模组的动作） | 按名字借用 YSM 内置默认模型（jar 内 `assets/ysm/builtin/default/animations/`） | — |

生成的第三人称动作集（例如 229 段）包括这些片段：

| 类别 | 片段 |
|---|---|
| 站姿和移动 | `idle`、`walk`、`walk_back`、`walk_slow`、`run`、`sneak`、`sneak_back`、`sneaking`、`sit` |
| 起步和停步 | `loco:*`（例如 `loco:run_start`、`loco:run_stop_03_l`、`loco:run_settle_r`） |
| 持枪 | `tac:*`（例如 `tac:aim:rifle`、`tac:reload:pistol`、`tac:walk_slow`；按枪覆盖写成 `tac:reload$tacz:m4a1`） |
| 趴地 | `climb`、`climbing`、`bfm:prone_enter`、`bfm:prone_exit` |
| 挥动 | `swing:axe`、`swing:pickaxe`、`swing:shovel`、`swing:sword`、`swing_hand`、`swing_offhand` |
| 弓弩 | `use_mainhand:bow`、`use_mainhand:crossbow`、`hold_mainhand:crossbow`、`hold_mainhand:charged_crossbow`（副手同理） |
| 并行层 | `parallel2`（手指）、`parallel3`（表情）、`parallel4`、`parallel6` |

骨骼用 YSM 默认模型的名字，动作直接驱动它们：`AllBody`（hips）、`DownBody`、`UpBody`、`AllHead`、`Head`、
`LeftArm`、`LeftForeArm`、`LeftHand`、`LeftLeg`、`LeftLowerLeg`、`LeftFoot`、`LeftEye`，右侧同理。

### 4.3 改动作

1. **改 VRM 模型自带的片段**：直接编辑 `main.animation.json` 里对应的片段（Bedrock 动画 JSON）。
   改过的片段在加载时不会被换掉（4.4）。文件变了，模型会重新转换，ID 也会变（4.6）。
2. **写叠加文件**（PMX 和 VRM 都可以，推荐）：
   - 用 `工具/Blockbench动画插件/ysm3d_animator.js`（YSM 3D Animator，说明见同目录 `说明文档.md`）导入模型；
   - 把生成动作“复制到我的动作”再改，或者新建动作；
   - “导出我的动作 (YSM)”会写到 `<模型文件夹>/animations/`。本包的 YSM jar 已包含插件需要的骨架导出器（RigExport）和动画叠加。
   - 也可以手写同格式的 Bedrock 动画文件。
3. **生效**：服务端 `/ysm model reload`，或者重启。
   - 叠加文件会严格编译：Molang 写错时导入失败，报错写明文件、片段和表达式，不会悄悄变成 0。
   - 片段名要用 YSM 认识的名字：第三人称 `idle`、`walk`、`run`、`sneak`、`swing_hand`、`parallel0`～`parallel7` 等；
     第一人称（`fp_arm`）的 `parallel0`～`parallel7` 一直同时播放。
4. **关掉某类生成动作**：`humanoid.json` 写 `"loco_transitions": false`（起停）、`"slow_walk_below": 0`（慢走）、
   `"tac_reference": false`（持枪用拟合片段）、`"prone_gun_style": false`（空手趴地用旧的程序化片段）、
   `"idle_breeze": false`（站着时头发和布料不随微风摆动，不加 `parallel5`）。

### 4.4 加载时会替换哪些生成片段（指纹规则）

只对**静态动作集**生效，也就是模型自带 `main.animation.json` 的情况（原包 24 个 VRM 模型）。PMX 的动作集每次都是当前导入器新生成的，不涉及替换。

- 替换只在内存里做，文件本身从不修改。
- 每条规则每个模型写一行日志，按下表顺序执行，叠加文件最后才叠上去。
- 判断方式：把片段和“当前生成的”做 JSON 比较，或者和“以前的版本生成的”做 SHA-256 指纹比较（指纹表写在导入器里）。
  **只要你改过一个数，就对不上，这个片段原样保留。**

| 规则 | 片段 | 什么时候换或追加 | 日志 |
|---|---|---|---|
| 持物摆臂 | `run`、`walk`、`walk_back`、`walk_slow`、`sneak`、`sneak_back` 的手臂 | 手臂值是旧导入器的“持物选择”写法时，只保留空手分支 | `[YSM] held items, …` |
| 起步和停步 | 追加 `loco:*`，枪腿 `tac:loco:*` 另外要求 `tac:idle`、`tac:walk`、`tac:run` 一致 | 自带的 `idle`、`walk`、`run` 与当前生成的一致（腿、躯干、头完全相同，手臂看空手分支），而且没有自己的 `loco:` 片段。`run` 是旧版生成的疾跑（24 个指纹）时，连 `run` 一起换成当前的（v19.50） | `[YSM] loco transitions, …` |
| 慢走 | 追加 `walk_slow`、`tac:walk_slow` | 没有同名片段，而且 `walk` 与生成的一致 | `[YSM] slow walk, …` |
| 持枪动捕 | 拟合的 `tac:*` 换成动捕片段 | 要换的每一段都与当前拟合结果完全相同。趴姿换弹要求趴姿持枪也是生成的；改过的 `tac:climb:pistol` 单独保留 | `[YSM] tac reference, …` |
| 空手趴地 | `climb`、`climbing`、`bfm:prone_enter`、`bfm:prone_exit` | 四段都是当前生成的或旧版生成的（指纹表）才换。有一段改过，四段都不换 | `[YSM] prone gun style, …` |
| 以前生成的形式 | `parallel2`（手指层，v19.58）、6 段弩（`use_*:crossbow`、`hold_*:crossbow`、`hold_*:charged_crossbow`） | 等于“当前片段的旧形式”时换，否则记为 `kept its own` | `[YSM] earlier generated clips, …` |

看日志里有没有 `skipped (… is neither the generated clip nor one an earlier revision generated)` 或 `kept its own …`，
就知道哪些片段因为你改过而保留了。

### 4.5 `humanoid.json`：物理与布料开关

- **格式**：文件是一个 JSON 对象，放在模型文件旁边。
- **写错会导入失败**：
  - 不认识的键会被当成骨骼名，报 `unknown humanoid bone`；
  - 值超出范围或类型不对也会失败；
  - 原因用 `/ysm model errors` 看。
- **生效**：改完后服务端执行 `/ysm model reload`。有 ysmguard 的话重新导出模型包。

| 键 | 值（默认） | 作用 |
|---|---|---|
| 骨映射 `hips`、`spine`、`chest`、`neck`、`head`、`leftShoulder`、`leftUpperArm`、`leftLowerArm`、`leftHand`、`leftUpperLeg`、`leftLowerLeg`、`leftFoot`、`leftEye`、`lowerBody`（右侧同理） | 骨骼名 | 自动猜错时手动指定。必需的骨：hips、spine、head，以及两侧的上臂、前臂、手、大腿、小腿、脚 |
| `height` / `item_scale` | 0.25～16 格（2）/ 0.25～4（0.7） | 显示身高 / 手持物品大小 |
| `outline` | false | 用模型自己的卡通描边（PMX 边缘、MToon） |
| `cloth_colliders` | PMX/PMD 开，其他关 | 给裙摆类骨链加贴合网格的腿部碰撞体 |
| `cloth_follow` | false | 裙子上部跟着大腿走 |
| `cloth_solver` | `"verlet"`（逐关节弹簧） | `"xpbd"`：腰臀附近的布料、头纱、发尾一起用 XPBD 解，**要同时写 `"hip_cloth_contacts": true`**；`"magica"`：同一个 XPBD 岛按 Magica Cloth 2 BoneCloth 解（裙片的速度衰减、接触摩擦、限速，越靠根越重的质量，三角弯曲），同样要写 `hip_cloth_contacts`；`"xpbd_body"`：除胸部和手臂外全身一起解（VRM 退回 `"xpbd"`） |
| `hip_cloth_contacts` | false | 头纱、发尾和腰臀附近的布料互相碰撞 |
| `skirt_rings` | false | 裙子正中前后骨链加入布料，左右布片闭合成环，中缝不再撕裂（配合 xpbd） |
| `cloth_softness` | 0～1（0） | 只对 xpbd 生效：横向连接放软，裙摆更松、更会甩（旗袍类） |
| `cloth_damping` | 不写 | `"magica"`：只对 xpbd 生效，裙片用 Magica Cloth 2 的速度衰减和接触摩擦，抖动少，但部分模型更容易穿腿 |
| `cloth_bend` | 0～1（0.55） | 只对 `"magica"` 生效：裙片三角弯曲的硬度（Magica 的 bendStiffness），越大裙片越保持动画里的形状 |
| `cloth_collider_skin` / `cloth_collider_rest_depth` | 模型单位（大腿比皮肤厚 0.025 / 0 = 只碰不埋） | 腿部碰撞体比皮肤厚多少 / 静止时允许裙子骨埋进多深 |
| `cloth_collider_scale` | `{"thigh", "calf", "knee", "between"}` 各 0.25～4 倍（1） | 大腿、小腿、膝盖、两腿之间碰撞体的半径倍数 |
| `cloth_collider_bands` | `{"thigh": 4, "calf": 2}` | 大腿、小腿各分几段胶囊 |
| `cloth_collider_chains` | 骨骼名列表（不写 = 自动找裙子） | 只给这些弹簧骨链加腿部碰撞体 |
| `cloth_colliders_manual` | 碰撞体列表（不写 = 自动拟合） | 手写的碰撞体，跳过自动拟合。JVM 参数 `-Dysm.cloth.debug` 会在日志里打印自动拟合结果，格式就是这个键的值，可以复制过来再改 |
| `motion_set` | `"humanmega"`（默认）、`"classic"` | 生成动作的手臂（以及持枪匍匐的腿）用 Human Mega 女性动作；`"classic"` 退回 v19.62 的动作，导出逐字节相同 |
| `skirt_links` | 不写（关） | 只对普通弹簧生效：`true` 让相邻、共用网格的 PMX 裙子骨链按同一高度拉住，防撕裂；`"cone"` 再把很紧的摆幅限制换成 100° 锥形 |
| `skirt_link_stretch` | 0～1（0.12） | 上面那种连接最多能拉长多少。越小越不裂，坐下越容易弹 |
| `skirt_float` | 0～1（0） | 裙摆空气感：胯部以下的布料越往下越软、越慢 |
| `skirt_weight` | `"auto"`（贴腿长裙算重布）、`"light"`、`"heavy"` | 二游式物理里裙摆的轻重 |
| `gacha_springs` | PMX/PMD 开，其他关 | 二游式物理：头发、裙摆、飘带分别调空气感和阻尼，加美学限位（头发不翻过头顶、前片不进两腿之间） |
| `back_keep` | PMX/PMD 开；`true`、`false` 或间隙 0～0.2（`true` 是 0.02） | 背后挡板：头纱、后发、披风不甩到身前。细调：`back_keep_cone`（0～180°）、`back_keep_stiffness`、`back_keep_hair_gap`（0～0.2）、`back_keep_bones`、`back_keep_exclude`（骨骼名列表） |
| `mmd_mutual_colliders` | false | true：两个物理部件互相推（默认是外侧那个让开） |
| `spring_damping_hair` / `spring_damping_cloth` / `spring_damping_upper_torso` | 0～1（0.3 / 0 / 0） | 额外阻尼 |
| `spring_stiffness_hair` / `spring_stiffness_cloth` | 倍数，最大 10（1） | 硬度倍率 |
| `spring_body_velocity_seconds` | 0～1 秒（0.03，0 = 原生的 0.1 秒） | 阻力跟随身体速度的时间常数 |
| `anti_clip` 及各层：`anti_clip_colliders`、`_backstop`、`_push`、`_hem_colliders`、`_hem_links`、`_hem_link_collision`、`_hem_sync`、`_push_smooth`、`_inertia` | 都默认 true | 防穿模各层的开关，`"anti_clip": false` 全关。另有 `anti_clip_inertia_turn_limit`（360°/秒）、`anti_clip_inertia_move_limit`（10 单位/秒）、`anti_clip_world_inertia`（1）、`anti_clip_hem_chains`（骨骼名列表） |
| `stockings` | 材质名列表，`[]` = 没有 | 丝袜类材质（3.4） |
| `material_alpha` | `{"材质名": 0～1}` | 指定材质的不透明度 |
| `slow_walk_below` | 0～10 格/秒（4.0，0 = 关） | 低于这个速度渐变成 `endfield_locomotion.json` 的走路循环；在模型自己的走路速度（步幅 ÷ 这个走路循环的 1.0667 秒，佩丽卡约 1.22 格/秒，最多是它的 0.7 倍）及以下只播走路（v21.10 之前是它的 0.7 倍，4.0 时 2.8） |
| `loco_transitions` / `tac_reference` / `prone_gun_style` | 都默认 true | 起停、持枪动捕、空手趴地沿用持枪卧姿 |
| `idle_breeze` | 默认 true | 站着时头发和布料随模拟的微风轻轻摆动（`parallel5`，1.5 格/秒淡出；自带 `main.animation.json` 的模型没有 `parallel5` 时在内存里补上） |
| `animations` | `{"main": "路径", "fp_arm": "路径"}` | 动作叠加文件的位置（4.3） |

原包模型当前的设置（以各文件夹的 `humanoid.json` 为准）：

| 设置 | 模型 |
|---|---|
| Magica 布料（`"cloth_solver": "magica"` + `"hip_cloth_contacts": true`），71 个 | 除下面 22 个以外的全部模型 |
| XPBD（`"cloth_solver": "xpbd"`），7 个 | 破坏者休息室、卡萝皮肤、RX_Vepley、索米原皮、千咲 1.03、心（一阶段）、莉莉护士服 |
| 全身 XPBD（`"cloth_solver": "xpbd_body"`），3 个 | 穗穗袖子修正版 2.0、达妮娅-蓝色形态、达妮娅白裙绷带 |
| 普通弹簧（不写 `cloth_solver`），12 个 | 蕾米埃尔-白/黑、azrila、seraph、芙铃 P2/P3、黛烟、柚叶泳装、罗蕾莱原皮、菲欧妮皮肤白/黑、米砂 |
| 手写碰撞体 `cloth_colliders_manual`，87 个 | v19.62 按模型调过；另有 8 个写了 `cloth_collider_chains` |
| `skirt_rings`，12 个 | 秋桦、破坏者休息室、OTs14、刘莳、千咲泳装、千夏、索米原皮、西格莉卡、心（两个形态）、爱弥斯校服、锁暝 |
| `cloth_softness` | 卡萝原皮 1.0、菲欧妮 1.0、千夏 0.5 |
| `skirt_links` | 洛瑟拉一形态 `true`；洛瑟拉二形态 `true` + `skirt_link_stretch` 0.3；叶瞬光、叶瞬光-白 `"cone"` + 0.5 |
| `stockings` | 3.1蕾米埃尔-黑 `["袜-alpha"]`、Kuro_卡萝原皮 `["Cth1-Socks"]`、芙铃 P1/P2/P3 各自本套的丝袜、伊芙琳 `[]` |
| 其他 | 93 个都写了 `cloth_colliders: true`；VRM 模型中 23 个写了 `cloth_follow`（chen 为 false，其余 true）；ardelia、chen、jsspsi、endminf、typhoea 关了个别防穿模层；没有模型写 `motion_set`（都用 Human Mega 动作） |

- 没有任何模型写 `skirt_float`、`gacha_springs`、`back_keep`、`skirt_weight`、`material_alpha`，所以 PMX 用的是二游式物理和背后挡板的默认值。
- 各模型为什么这样设，见 `文档/新模型XPBD测试记录-newxpbd.md`、`文档/裙子撕裂排查-tear.md`。
- 原包 VRM 模型的骨链之间没有 PMX 关节，连不成布片，所以 XPBD / Magica 对它们只用到预测接触和挡板，没有三角弯曲。
- 想把某个模型退回 v19.59 的设置：v19.59 用 XPBD 的把 `cloth_solver` 改回 `"xpbd"`，其余删掉 `cloth_solver` 和 `hip_cloth_contacts`。逐个模型的回放数据见 `文档/布料Magica移植-穿模问题与原因.md` 第 6 节。

### 4.6 转换缓存（CONVERTED_CACHE）与模型 ID

- **自动重转**：服务器和客户端扫描 `ysm/model/` 时，按“模型文件夹的内容 + 转换缓存版本”复用转换结果。
  - 改了任何文件，只有这个模型会重新转换；
  - 换了转换缓存版本不同的 jar，全部模型重新转换；
  - 都是自动的，不用删 `ysm/cache`。
- **转换缓存版本**：在源码 `src/declaration/java/com/elfmcys/ysm/compatibility/AbiVersion.java` 的 `CONVERTED_CACHE`（现在是 `0.1.6-unstable+pelica.m27`）。
  - 导入器的输出一变（生成的骨架、动作、物理、表情），就升这个版本，所有模型在原来的 ID 下重新转换一次；
  - 授权、保存的模型选择、渲染包都不受影响；
  - 旧版本的结果用 `/ysm cache prune-next` 清理。
- **模型 ID**：没有声明自定义 ID 的模型，ID 是它读到的所有文件的内容哈希（`hash:<64 位十六进制>`）。
  - 这些文件包括：模型文件、贴图、`humanoid.json`、`endfield_npr.json` 及其 PNG、动作文件、叠加文件；
  - 导入器身份固定为 38，所以升级转换缓存不会改 ID；
  - **但改了模型文件夹里的文件，ID 就变了**。`/ysm auth` 授权按 ID 记录，可能要对这个模型重新授权，玩家保存的选择也可能回到默认（待核实，按代码推断，没在游戏里试过）；
  - 容器 ID 也变了，要重新 `/ysmguard pack export`。
- **第一次转换的开销**：
  - 每个 PMX/VRM 转换要解码贴图、打包并编码 4096×4096 图集，峰值几百 MB；
  - 同时转几个：客户端看 `ConversionThreads`，专用服务器固定 2 个；所有转换合计不超过最大堆的 40%；
  - 日志 `Catalog scan` 写转换和复用的个数。

### 4.7 动作数据与重新编译 YSM jar

- **这些数据打包在 YSM jar 里**。解析用的 JSON 在源码 `源码/YSM分支源码/src/main/resources/com/elfmcys/ysm/format/parser/` 里，`ysm/` 下的数据在 `导入资源/ysm/` 里（说明见 `导入资源/README.md`）：
  - `com/elfmcys/ysm/format/parser/endfield_locomotion.json`：女性角色的待机、慢跑、疾跑循环，起步和停步，走路循环。
    由 `源码/动作数据工具/` 的 `make_resource.py` 等脚本生成。
  - `com/elfmcys/ysm/format/parser/tacz_soldier.json`：持枪动作和步枪射击。
  - `com/elfmcys/ysm/format/parser/humanmega_female.json`：HumanMega 女性动作，由
    `源码/HumanMega动作工具/humanmegadata.py` 从 FBX 生成。这两份动作数据由作者借助 AI 在 Blender 中 K 帧后导回 Unity（作者在研小游戏的自制动作）。
  - `ysm/garment_surface/`（在 `导入资源/ysm/`，和 `endfield_face/`、`endfield_idle/`、`endfield_mc2/` 一起）：v19.62 的走跑弹簧修正（`index.tsv` + `<弹簧sha>_<网格sha>.pb`），见 `源码/v19.62走跑修正/`。
- **怎么改**：
  1. 直接改源码 `src/main/resources/com/elfmcys/ysm/format/parser/` 下的 JSON（`ysm/` 下的数据改 `导入资源/ysm/` 里的）；
  2. **升 `CONVERTED_CACHE`**。不升的话，已有的转换结果会被复用，改动看不到；
  3. 按下面的步骤编译 jar，替换服务端和所有客户端的 jar，等重新转换，再重新导出模型包。

编译 YSM jar（`源码/YSM分支源码`，官方 Gradle 构建）：

1. 原生库：按 `源码/原生交叉编译配置/README.md` 编出 `ysm.dll`、`libysm.so`，放进 `src/main/resources/META-INF/native/`。
   也可以直接从包里的 jar 取出这两个文件。
2. 把 `导入资源/ysm/*` 复制到 `src/main/resources/ysm/`（解析用的 JSON 已经在源码里）。
3. 需要 JDK 21（生成 Minecraft 构件用）和 JDK 17：

```bash
YSM_NATIVE_PATH=<libysm.so 的路径> ./gradlew shadowJar -x verifyBuiltinModelIndex \
    "-Porg.gradle.java.installations.paths=<JDK 21 目录>,<JDK 17 目录>"
# 输出 build/libs/YSM-3.0-3DMODEL-1.20.1-Forge.jar
```

- `verifyBuiltinModelIndex` 在编译机上会因签名 jar 的摘要报错（与代码无关），所以跳过。
- `libs/` 里的 Semaweave 引擎和定制 Janino 两个 jar 与上游 `1de3ddf8` 相同（以前的补丁所改的类上游已经换掉，补丁已删），说明见 `docs/build.md`。

---

## 5. 附录

### A. 从 v19.x 升级

已经装了 v19.21 或之后任何 v19.x 全量包、增量包的：

1. **jar**（服务端和所有客户端）：
   - YSM jar 用本包的同名文件覆盖；
   - ysmguard 换成 `ysmguard-1.2.4.jar`，删掉旧版本，配置文件不用改；
   - ysm_fitbox 换成 `ysm_fitbox-0.2.5.jar`，删掉旧的 `ysm_fitbox-*.jar`（旧版和这版 YSM 不兼容）；
   - 客户端的渲染模组换成 `endfield_npr-0.8.59.jar`，删掉旧的 `endfield_npr-*.jar`。渲染模组的配置不用动：旧版本会原地迁移，你改过的值保留（3.5）。
2. **模型**：服务端（和单人游戏）的 `ysm/model/` 用原包的模型文件夹整个覆盖（公开仓库不含模型）。
   - 新增 33 个：v19.51 的 32 个，以及 v19.55 的“蓝色星原：旅谣_涂山小玉”；
   - v19.45～v19.55 还改过不少模型的 `humanoid.json`、PMX 和渲染包；v19.60 改了全部 93 个模型的 `humanoid.json`（开 Magica 布料），v19.61、v19.62 又改了一部分，所以这些模型的 ID 会变。v19.63 没有改模型文件。
3. **开服**：第一次启动会把所有模型在原来的 ID 下重新转换一次（pelica.m27）。
   - 文件没变的模型，授权和保存的模型选择不受影响；
   - 文件变过的模型换了 ID，可能要重新 `/ysm auth`（待核实，见 4.6）。
4. **模型包**：服务端重新执行 `/ysmguard pack export`，把新的 `models.ysmpack` 发给客户端。

更早的 v19.x（v19.20 及以前）也按上面做。ysmguard 从 1.1.0 或 1.2.0 升到 1.2.4，只换 jar。

### B. 从 v18 升级

#### 服务端（先关服，备份存档）

1. `mods/`：删掉 `ysmguard-1.0.0.jar`、`ysm_fitbox-0.2.2.jar`，放入包里的 `ysmguard-1.2.4.jar`、`ysm_fitbox-0.2.5.jar`；
   YSM jar 用包里的同名文件覆盖。渲染模组只装在客户端。
2. 模型搬家（新版 YSM 不读旧目录，也不自动搬）：
   - `ysm/custom/` 和 `ysm/auth/` 里的模型文件夹，移到 `ysm/model/`；
   - `ysm/auth/uploads/` 整个移到 `ysm/model/uploads/`（玩家上传的模型）。

   搬完后 `ysm/custom`、`ysm/auth` 应该都空了，有同名冲突的要手动处理。还有东西没搬时，服务器启动日志里有
   `ysmguard: YSM no longer reads …` 的警告。
3. `world/serverconfig/ysm-server.toml`：在顶部（`[server_scheduler]` 之前）加一行 `RestrictedModelList = ["path:*"]`，或者
   直接用 `server-config/ysm-server.toml` 覆盖（注意模板打开了玩家上传）。**不加的话列表是空的，所有模型谁都能用。**
   `DefaultModelPath` 如果写了旧地址（例如 `local:auth/pelica`），改成新地址（`local:pelica`）；写 `default` 的不用改。
4. `ysmguard-server.toml` 不用改：旧的 `ProtectCustomAndBuiltinModels` 会被自动删掉，补上 `ProtectBuiltinModels = false`。
   `config/ysmguard/server-secret.bin` 保留，不要删。
5. 下发限速：`ysm-server.toml` 的 `BandwidthLimit` 默认 5 Mbps，所有玩家共用。用了加密模型包后，第一次进服基本不用下载；
   没进包的模型仍要下载，建议按服务器带宽调大（0 = 不限）。
6. 开服。授权和玩家当前的模型会自动迁移过来。然后按 1.5 导出模型包，放进客户端整合包。
   声明了自定义模型 ID 的模型，旧授权和当前选择不会迁移（原包的 24 个 VRM 模型都没有声明）；旧版存下的漫游变量不迁移。

#### 客户端（每个玩家）

1. `mods/`：删掉 `ysmguard-1.0.0.jar`、`ysm_fitbox-0.2.2.jar`、`endfield_npr-*.jar`，放入包里的 `ysmguard-1.2.4.jar`、
   `ysm_fitbox-0.2.5.jar`、`endfield_npr-0.8.59.jar`；YSM jar 用同名文件覆盖。
2. 单人游戏自己的模型也要从 `.minecraft/ysm/custom/` 搬到 `.minecraft/ysm/model/`。
3. 把服务器导出的 `models.ysmpack` 放进 `ysmguard/pack/`。缓存格式变了，第一次进服会重新烘焙（有模型包就不用重新下载），
   旧缓存由 ysmguard 自动删掉。

v19 相对 v18 的变化：

- 以官方 11 月 22 日的代码为基础重新编译，v18 的功能全部保留；
- 模型统一放在 `ysm/model/`；
- 哪些模型要授权改由 `RestrictedModelList` 决定；
- 旧授权和当前选择自动迁移。

### C. 已知限制

**验证**

- 本机不能开游戏，改动大多只做了离线检查：
  - 模型转换和动作脚本编译（0 失败）；
  - 布料回放；
  - 单元测试；
  - 新模型另外在 YSM 真实的模型系统里加载了两轮。
- 持枪修正已在 1.21.1 实测。v19.58 弩的朝向是按原版弩模型推算的，未实测。

**Human Mega 动作（v19.63）**

- 跑、走时手臂比原素材更往前上方摆（我们的躯干比原素材直）。
- 小刻、刘莳端火箭筒时前臂插进胸口 9～12 cm，小刻端步枪约 5 cm（v19.62 本来就有）；小刻步枪瞄准时左前臂有两帧翻转。
- 火箭筒趴姿换弹筒尾短暂插地 6～7 cm；手枪趴姿换弹开头左手指尖插地 8～12 cm；趴姿拔枪时枪从腰侧抽出的几帧插地 3～13 cm；
  趴着拿物品时手指最多插地约 9.5 cm（素材本身手撑地）。
- 持枪匍匐时左手离开枪去扒地，枪在身前摆动（素材本身如此）。
- 拔枪：手握到枪之前枪按缩到很小处理，未确认游戏里会隐藏；不隐藏的话枪从一开始就在手里。换枪时 TACZ 把旧枪收枪时间算进冷却，拔枪动作会提前结束。
- 正手挥剑打中帧离 v19.62 的落点约 12 cm，镐、斧的工具头 13～18 cm；pelica 反手挥剑前臂插进身体约 8 cm。
- 手指、拉弓和弩、坐、跳、受击、死亡还是 v19.62 的动作。男性动作没有做。

**物理**

- 千咲 1.03、爱弥斯校服在 60～70 帧走路时下摆会反卷。这跟 XPBD 每步的时长有关，原因还在查。
- 璐璐卡的披肩会被扯开：按 A 字臂建模，袖子部分被拉离背部。还没修。
- 米砂拖地飘带的关节有折痕。还没修。
- 洛瑟拉二形态开 `skirt_link_stretch` 0.3 后坐下不弹了，代价是跑动抖动增大。
- 只在离线回放里测过，没进游戏验证：`skirt_links` 的连接参数，以及 XPBD 的选型。
- 蹲下没有单独的开火、换弹动作，播的是站姿那段（YSM 没有蹲姿通道）。

**模型本身**

- 秋桦臀部两片黑色布料在白旗袍下闪烁：这两片布在模型里就和白布叠在一起，请在 PMX 编辑器里删掉这两片面。
- 星临者（女）的脸部光影图只覆盖下半张脸。
- 缺贴图，那个材质显示纯色：
  - 奇塔、托洛洛、卡萝、黛烟·玉玲珑各有一个材质的贴图路径只写到文件夹；
  - 维克托的武器贴图指向原作者电脑上的文件。
- 托洛洛、涂山小玉1.02 少一个标准表情（`怒り`）。
- 已补齐心二阶段 `Fur_Ear` 使用的 `Tail_EX.png`，以及薇薇安皮肤、柚叶泳装、涂山小玉1.02、锁暝的虹膜材质与 matcap。
- 莉莉头巾的条纹还没查（你说先不做）。

**渲染**

- 渐隐中的角色没有抗锯齿、没有半透明第二遍和叠加阴影层。
- 折射是屏幕空间的：只扭她自己和她旁边的像素。
- 光影包自己的水和雾不会再叠到角色上。
- 发光描边不随渐隐变淡。
- `fadeMode=dither` 没有折射。
- 渲染模组 0.8.26 起：站在半透明布料后面、同一帧里后画的其他 NPR 角色，在布料后面的部分会被布料挡住。

**其他**

- ysmguard 会清掉全局缓存目录里的明文缓存：同一台电脑上没装 ysmguard 的其他整合包要重新下载模型。
- 包里的 ysmguard 管理员说明（`文档/模型加密与归属-管理员说明.md`）没有写 1.2.1／1.2.2 的改动，以第 1.5 节为准。
- v18 及更早的已知限制仍然有效。
