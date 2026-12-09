# ysmguard：YSM 模型加密与归属（服务器管理员说明）

适用：Forge 1.20.1-47.4.3，加上合并了上游 YesSteveModel `1de3ddf8` 的新版 YSM（hm `826336ae` 构建；v21 起文件名是
`mods/YSM-3.0-3DMODEL-1.20.1-Forge.jar`）。
**服务端和每个客户端都要装** `build/ysmguard-1.2.4.jar`（默认情况下，服务器会拒绝没装它的客户端）。

1.1.0 和 1.2.0 只能配新版 YSM。旧版 YSM（完整包 v18 及更早的 YSM jar）请继续用 1.0.0。两个版本混用时，mixin 会注入失败，游戏一加载到对应的 YSM 类就会崩溃。
1.2.3 起只能配合并了上游 `1de3ddf8` 的 YSM；合并 `3ec70681` 的 YSM（v21.5 及更早）请用 1.2.2，同样是混用就会在加载时崩溃。

**1.2.0 新增：随客户端整合包分发的加密模型包**（第五节）。服务器导出一个加密的 `models.ysmpack`，放进客户端整合包；玩家第一次进服时，模型内容直接从本地读取，不再从服务器慢慢下载。只有服务器按和下载模型内容相同的规则给了密钥，客户端才能解开某个模型。从 1.1.0 升级：服务端和客户端都换成 1.2.0 的 jar，配置文件不用改；不导出模型包时，一切和 1.1.0 一样。

**1.2.1 新增：清理"幽灵玩家"（只在服务端生效）**。有的模组在玩家重生或换维度时没有正常移除旧的玩家实体（AllTheLeaks 会报 `Cannot have null removal reason on Clone event!`），留下和玩家同一个 UUID 的旧实体：别的玩家就收不到这个玩家（看不见、连碰撞箱都没有）；他退出后，原版会让同 UUID 的新登录一直等旧的那个离开，结果登录超时进不去。1.2.1 每秒在服务器 tick 结束时检查一次：某个维度里的玩家实体不是玩家列表里的那一个，就把它从维度里移除；已经断开连接却还留在玩家列表里的玩家，下一次检查仍在就移出列表。每次移除都会在服务端日志里写一行 `ysmguard: removing ghost player …`。Forge 的假玩家不处理。这是兜底，根源在那个模组的重生流程。只需要换服务端的 jar（客户端换不换都行）。

**1.2.2 新增：单人游戏的模型缓存重启后继续有效（只在客户端生效）**。以前单人游戏里写下的缓存（下载的模型数据 `f/r`、烘焙和编译结果 `f/b`、预览图 `f/p`）都用本进程的随机密钥加密，下次启动时被当成读不了的文件删掉（日志里的 `ysmguard: removed … unreadable or unencrypted YSM cache files`），所以每次启动后进单人世界都要重新下载、重新烘焙全部模型。1.2.2 起，单人游戏里客户端直接用自己的整合服务器会发给这个玩家的那把缓存密钥：HMAC(本机 `config/ysmguard/server-secret.bin`, 玩家 UUID)，和局域网玩家进这个世界时拿到的是同一种。密钥仍然只在内存里，下次启动重新算出同一把，缓存就保留下来（第一节）。主菜单和没装 ysmguard 的服务器仍用临时密钥；连装了 ysmguard 的服务器和以前一样。只需要换客户端的 jar（服务端换不换都行）。

**1.2.3：适配合并了上游 YesSteveModel `1de3ddf8` 的 YSM**（服务端和客户端都要换）。功能和配置不变，缓存文件格式（`YGC1`）不变，已有的缓存继续有效。上游重写了 YSM 的目录访问（`DirectoryAccess` 的 `file` 和 `Snapshot` 都没有了），缓存加解密改挂在每个缓存根目录的 `CacheDirectoryGuard` 上：`reserve` 建的暂存文件 `f/<池>/s/<编号>` 加密写入，`openRead` 打开的已发布对象解密读取，启动清理挂在 `fromObservation` 上（全局缓存目录现在由启动探测直接建这个对象，不再经过 `open`）。模型内容的下载限制（`ContentPolicy`）改从 YSM 传输端的连接取请求者（上游的 `ForgeTransportPort` 不再保存玩家）。`ProtectBuiltinModels` 改写模型目录时保留上游新加的“缺失已确认”标记和每个模型的来源记录，YSM 重置已删除模型的选择等逻辑因此和不装 ysmguard 时一致。`/ysm model set` 放行管理员的那个 lambda 跟着上游改了参数类型。

**1.2.4：只改了许可**：`mods.toml` 的 license 由 “Local use” 改为 MIT，代码、配置和缓存格式都和 1.2.3 相同。

**模型目录改名为 `ysm/model`（单数）**：上游改了名字，YSM 826336ae 起只读 `ysm/model`（玩家上传在 `ysm/model/uploads/<UUID>/`，全局模型目录同样是 `…/ysm/model`），第一次启动时会把旧的 `ysm/models` 里的内容搬过去；`ysm/model` 里已经有同名条目的会留在 `ysm/models`，并写进 YSM 的日志。之后 `ysm/models` 里还剩东西时，ysmguard 在服务器启动日志里提醒（`ysmguard: YSM no longer reads …`），这些要手动合并。下文的目录都按新名字写。

## 〇、1.1.0 和 1.0.0 的区别（从 1.0.0 升级必读）

| | 1.0.0（旧 YSM） | 1.1.0（新 YSM） |
|---|---|---|
| 模型目录 | `ysm/custom`（公开）和 `ysm/auth`（需授权）；上传的模型放在 `ysm/auth/uploads/<UUID>/` | 只有一个 `ysm/models`；上传的模型放在 `ysm/models/uploads/<UUID>/`。新版 YSM **不再读取** `ysm/custom` 和 `ysm/auth` |
| 哪些模型需要授权 | 由目录决定。ysmguard 的 `ProtectCustomAndBuiltinModels` 让 custom 里的模型和内置模型也需要授权 | `ysm/models` 里的模型由 YSM 自己的 `RestrictedModelList`（`ysm-server.toml`）决定；玩家上传的模型永远需要授权；内置模型默认公开，和上游一致。ysmguard 的新配置项 `ProtectBuiltinModels = true` 可以让内置模型也需要授权 |
| 模型地址 | `local:auth/pelica`、`local:custom/x.zip`、`default` | `local:pelica`、`local:uploads/<UUID>/fox.zip`、`builtin:wine_fox/01_taisho_maid`；`default` 仍然表示默认模型 |
| `/ysm model set … [忽略授权]` | 有这个参数 | 上游删掉了。目标玩家必须已经有授权；作为目标的管理员由 ysmguard 视为已授权 |
| 撤销授权时客户端报“服务器模型列表更新无效” | 由 ysmguard 修补 | 上游已经修好，ysmguard 不再修补 |
| 客户端缓存位置 | `ysm/cache/remote`、`bake`、`previews` | `ysm/cache/f/r`（服务器模型）、`f/b`（烘焙与编译结果）、`f/p`（预览图）。Windows 上默认在 `%LOCALAPPDATA%\ysm\cache` |

升级时 YSM 自己的存档格式也变了：模型身份从 Hash256 改成了 ModelId。YSM 分支会自动把旧授权和当前选择迁移过来：以前用 `/ysm auth` 给出的授权，和每个玩家当前穿的模型，都会保留，不用重新授权或重新选择。

另外：
- 玩家客户端里旧布局的缓存（含 1.0.0 加密的那些）已经不会被读取，ysmguard 会在客户端启动时删掉它们，所以第一次进服要重新下载。
- 1.0.0 默认连内置模型（`default` 除外）也需要授权；1.1.0 默认让内置模型公开，和上游 YSM 一致。想保持 1.0.0 的做法，把 `ProtectBuiltinModels` 设为 true。

## 一、它做了什么

### 1. 加密
| 位置 | 原版 YSM | 装了 ysmguard 以后 |
|---|---|---|
| 网络传输（模型元数据、网格、贴图、动画、上传） | YSM 帧以明文走 Forge 自定义包；离线模式的服务器完全不加密 | 每个连接先做 X25519 密钥交换，之后 YSM 的所有数据包都用 AES-256-GCM 封装：两个方向各一把密钥，用计数器防重放、防篡改。对方发来的明文 YSM 包直接丢弃 |
| 客户端缓存（服务器模型的元数据和全部内容 `f/r`；烘焙网格，内含原始网格；动画输入；编译后的表达式 `f/b`；预览图 `f/p`） | 明文：贴图是 WebP，网格是 zstd，拷走就能拆 | AES-256-CTR 加密，文件头是 `YGC1`。密钥由服务器按玩家下发（HMAC(服务器密钥, 玩家 UUID)），**只在内存里**，不写盘。不连服务器就读不了缓存；换台机器、换个账号也读不了 |
| 明文缓存、读不出来的缓存 | — | 客户端启动时，以及 YSM 第一次打开某个缓存目录（包括全局缓存目录）时，ysmguard 会删掉其中的明文缓存对象和再也解不开的对象。客户端启动时还会删掉旧布局 `remote`、`bake`、`previews` 里的文件。YSM 把这些都当作缓存未命中，需要时重新下载或重新烘焙 |

单人游戏（1.2.2 起，包括对局域网开放的世界）：客户端自己就是服务器，缓存用本机整合服务器会发给这个玩家的那把密钥加密，即 HMAC(本机 `config/ysmguard/server-secret.bin`, 玩家 UUID)。它同样只在内存里，下次进单人世界时重新算出，所以缓存一直有效；换个账号，或者到没有这个文件的另一台电脑上，都读不了。这个文件不存在时，客户端第一次进单人世界就会生成它；删了它，单人游戏的缓存要重新下载、重新烘焙一次。同时拿到这个文件和缓存的人能解开单人游戏的缓存，不过单人游戏用的模型本来就在这台电脑上（`ysm/model` 和 YSM 内置模型）。

主菜单，以及没装 ysmguard 的服务器：缓存用本进程的随机密钥加密，并标记为“临时”。游戏重启后这些文件就读不了了，会在下次启动时自动删除并重新烘焙（只是慢一点，不会越积越多）。

转换缓存 `f/c`（玩家自己的本地模型转换后的结果）和 YSM 的 SQLite 索引（`f/*.sqlite`）不加密：它们只来自玩家自己电脑上本来就有的模型文件。

### 2. 授权与归属：普通玩家只能用被允许的模型
新版 YSM 的规则是：一个模型要么“公开”（谁都能选），要么“需授权”（只有被授权的人能选）。哪些模型需要授权：

- **`ysm/model` 里的模型**：由 `ysm-server.toml` 里 YSM 自己的 `RestrictedModelList` 决定（写法见下文）。推荐写 `RestrictedModelList = ["path:*"]`，让所有服务器模型都需要授权，这和 1.0.0 的默认行为一样。**这个列表默认是空的，空列表表示服务器模型全部公开**；服务器启动时 ysmguard 会在日志里提醒。
- **玩家上传的模型**（`ysm/model/uploads/<上传者UUID>/`）：永远需要授权，上传者自动拥有授权。**文件夹就是所有权记录**，换名、重传都跟着文件走，不需要另外的数据库。
- **内置模型**（`builtin:…`，例如 `builtin:wine_fox/…`、`builtin:misc/1_alex`）：默认公开，和上游一致。`ProtectBuiltinModels = true` 时，ysmguard 让除内置 `default` 外的内置模型也需要授权（1.0.0 的做法）。

所以按推荐配置（`RestrictedModelList = ["path:*"]`，`ProtectBuiltinModels` 保持默认），普通玩家能用的是：内置模型、自己上传的模型、管理员用 `/ysm auth` 明确授权给他的模型。

ysmguard 在这之上补了下面几点：
- **管理员**（权限等级 ≥ 2，也就是 op；和 YSM 自己的管理员判定 `CommandUtil.hasPermission(…, 2)` 一致；单人或局域网的房主也算）自动拥有全部模型，包括别人上传的。`/op`、`/deop` 立即生效：被 deop 的玩家马上失去别人的模型，正在穿的会退回默认模型。对管理员自己执行 `/ysm model set` 时，也不需要先 `/ysm auth`。
- 所有判定都在服务器上：GUI 选模型、被改过的客户端直接发选择包、`/ysm model set`，走的都是 YSM 服务端同一个检查（会话里的授权集合），客户端说了不算。
- **内容下载**（默认 `ContentPolicy = WORN`）：一个需授权模型的网格、贴图、动画，只发给管理员、所有者和被授权的玩家；其他人只有在**有在线玩家正穿着它**时才能下载，这样大家仍然看得到别人穿的模型。没人穿的模型，普通玩家下载不到。

#### `RestrictedModelList` 的写法（YSM 的配置，`world/serverconfig/ysm-server.toml`）
- 每条规则是 `path:<通配>` 或 `id:<通配>`。`path:` 匹配完整地址（如 `local:vip/fox.zip`），`id:` 匹配完整模型 ID（如 `hash:5e77…`，或模型声明的 `作者/名字@版本`）。
- `*` 匹配任意多个字符（包括 `/`），`?` 匹配一个字符，区分大小写，必须匹配整个字符串；不支持其他写法（没有正则、转义、去空格）。
- 例子：
  - `["path:*"]`：`ysm/model`（以及全局模型目录）里的所有模型都需要授权。推荐这样写。
  - `["path:local:vip/*", "id:hash:5e77*"]`：只有 `ysm/model/vip/` 下的模型，以及 ID 以 `hash:5e77` 开头的模型需要授权。
- 写错一条（例如漏了 `path:` 前缀）时，YSM 会拒绝整个列表并沿用上一次有效的列表。如果服务器启动时就没有有效列表，YSM 只发布内置模型，`ysm/model` 里的模型谁都看不到。
- 改了以后 YSM 会自动重新分类并推送给在线玩家，不用重启。某个模型从“公开”变成“需授权”时，没有授权的玩家如果正穿着它，会退回默认模型。
- 移动模型文件夹不会改变模型 ID，所以 `/ysm auth` 授权和 `id:` 规则不受影响；`path:` 规则要按新地址写。

## 二、安装 / 从 1.0.0 或 1.1.0 升级

从 1.1.0 升级只需要换 jar（服务端和客户端都换）：删掉 `ysmguard-1.1.0.jar`，放入 `ysmguard-1.2.4.jar`，其余不变（同时换上的新 YSM 第一次启动时会自己把 `ysm/models` 搬到 `ysm/model`，见开头）。下面是从 1.0.0 升级的完整步骤。

```bash
# 服务端（先关服）
rm <服务器>/mods/ysmguard-1.0.0.jar
cp build/ysmguard-1.2.4.jar <服务器>/mods/
# 模型搬进 ysm/model（新版 YSM 不再读 ysm/auth 和 ysm/custom）
mkdir -p <服务器>/ysm/model
mv -n <服务器>/ysm/auth/uploads <服务器>/ysm/model/uploads    # 玩家上传：auth/uploads/<UUID>/ → model/uploads/<UUID>/
mv -n <服务器>/ysm/auth/* <服务器>/ysm/model/                  # 服务器模型，例如 pelica
mv -n <服务器>/ysm/custom/* <服务器>/ysm/model/
ls <服务器>/ysm/auth <服务器>/ysm/custom                          # 应该都空了；有同名冲突的会留在原处，要手动处理
# YSM 配置：在 world/serverconfig/ysm-server.toml 顶部（[server_scheduler] 之前）加一行
#   RestrictedModelList = ["path:*"]
# 新服务器也可以直接用本目录的模板（打开了玩家上传）：
#   cp server-config/ysm-server.toml <服务器>/world/serverconfig/ysm-server.toml
cp server-config/ysmguard-server.toml <服务器>/world/serverconfig/    # 可省略，首次启动会生成默认值
chmod -R go-rwx <服务器>/ysm <服务器>/config/ysmguard                  # 服务器上的模型文件只能靠文件权限保护
# 客户端（每个玩家）：删掉旧的 ysmguard-1.0.0.jar，换成
cp build/ysmguard-1.2.4.jar <客户端>/mods/
```
pelica 移到 `ysm/model/pelica/` 以后，地址变成 `local:pelica`。
旧的 `ysmguard-server.toml` 不用改：`ProtectCustomAndBuiltinModels` 这一项会被 Forge 自动删掉，并补上 `ProtectBuiltinModels = false`，也就是内置模型公开。要保持 1.0.0 的限制，就改成 true。
`ysm/auth`、`ysm/custom` 或 `ysm/models` 里还有东西时，服务器启动日志会有 `ysmguard: YSM no longer reads …` 的警告。

服务器第一次启动会生成 `config/ysmguard/server-secret.bin`（32 字节，只有属主可读）。升级时保留它即可。**不要泄露，也不要删**：删了以后所有玩家的缓存都会失效，要重新下载；已经导出的模型包（第五节）也全部失效，要重新导出、重新分发。泄露了它，任何人都能解开模型包。

## 三、配置

`world/serverconfig/ysmguard-server.toml`：

| 键 | 默认 | 含义 |
|---|---|---|
| `RequireClientMod` | true | 拒绝没装 ysmguard 的客户端。设为 false 时这些客户端也能进，但发给它们的 YSM 数据**不加密**（服务器日志会警告） |
| `AdminsUseAllModels` | true | op 自动拥有全部模型（GUI 选择、对自己用 `/ysm model set`），不需要 `/ysm auth` |
| `ProtectBuiltinModels` | false | 默认 false，和上游一致，内置模型谁都能用。设为 true 时，内置模型（`default` 除外）也需要授权，即 1.0.0 的做法。改了以后要重启服务器 |
| `ContentPolicy` | WORN | `WORN`：见上文；`OPEN`：YSM 原规则（谁都能下载任何模型的内容，除非 YSM 的 `RestrictedAuth = true`） |

`world/serverconfig/ysm-server.toml`（YSM 自己的配置）中相关的项：
- `RestrictedModelList`：哪些 `ysm/model` 模型需要授权，见第一节。
- `[player_uploads] Enabled = true`：允许玩家上传（YSM 默认关闭）；`PermissionLevel = 0`：所有人都能上传；`MaxMegabytes`、`MaxModelsPerPlayer`：大小和数量上限。
- `RestrictedAuth`：设为 true 时，没有授权的玩家完全下载不到需授权模型的内容（他们看到的是默认模型），连别人正穿着的也一样。保密最严，代价是普通玩家看不到别人穿的上传模型。
- `CanSwitchModel = false`：禁止所有玩家自己换模型。
- `ClientNotDisplayModelPaths`：只在模型界面里隐藏，不阻止下载。

## 四、命令

玩家：
- `/ysmclient upload <名字>`：把自己客户端模型目录（`ysm/model`，或全局模型目录）里的 `<名字>`（文件夹、`.zip` 或 `.ysm`）上传到服务器，存成 `ysm/model/uploads/<自己的UUID>/<名字>.zip`。上传后只有自己能用。
- `/ysm upload list`、`/ysm upload remove <名字>`：查看和删除自己的上传。
- 按 Alt+Y 打开模型界面。别人上传的模型不会出现在界面里（管理员也一样）；其他需授权的模型，没有授权时选了也不生效。

管理员（权限 ≥ 2）：
- `/ysmguard status`：第一行是当前的授权与下载策略（`RestrictedModelList`、`ProtectBuiltinModels`、`AdminsUseAllModels`、`ContentPolicy`、`RestrictedAuth`）；接着列出每个在线玩家：是否管理员、YSM 通道是否已加密、已授权模型数（其中自己上传的数量）、当前模型。
- `/ysmguard list [玩家]`：所有模型的地址、是否需授权、所有者、当前谁在穿；加玩家名则只列他上传的。
- `/ysmguard owner "<模型地址>"`：模型 ID、所有者、是否需授权、在线玩家里谁能用、谁在穿。
- `/ysmguard transfer "<模型地址>" player <玩家>`：转给某个玩家，文件会移到 `ysm/model/uploads/<他的UUID>/`。
- `/ysmguard transfer "<模型地址>" admin`：收归管理员，文件移到 `ysm/model/` 顶层；之后是否需要授权取决于 `RestrictedModelList`（用 `path:*` 时仍然需要）。转移后会自动重新加载模型目录。转过去的如果是文件夹模型，`/ysm upload list` 里不会显示，但所有权照样生效。
- `/ysmguard pack export`：把服务器当前发布的所有模型（内置模型除外）导出成加密模型包 `<服务器目录>/ysmguard/pack/models.ysmpack`，在后台进行，完成后报告模型数、数据块数、字节数和用时。见第五节。
- YSM 自带的：
  - `/ysm auth <玩家> add|remove <模型>`、`/ysm auth <玩家> all|clear`：授权和收回。
  - `/ysm model set <玩家> <模型> <贴图|->`：替玩家选模型。目标玩家必须已经有该模型的授权（自己上传的、`/ysm auth` 给的，或者目标本人是管理员）；要给普通玩家套一个需授权的模型，先 `/ysm auth` 授权。
  - `/ysm upload list <玩家>`、`/ysm upload remove <玩家> <名字>`、`/ysm model reload`、`/ysm model errors`。
- 地址里含 `:` 或 `/` 时要加英文双引号，例如 `"local:uploads/<uuid>/fox.zip"`。短名（例如 `pelica`）可以不加。也可以用 `id:<模型ID>`。

## 五、加密模型包：玩家第一次进服不用再下载模型（1.2.0）

第一次进服时，YSM 要从服务器下载每个模型的内容（网格、贴图、动画、声音），走的是 YSM 自己限速的传输：几十个模型、几百 MB 要等很久。1.2.0 可以把这些内容**加密后**随客户端整合包分发：玩家进服时直接从本地读取，服务器只需要为每个模型发一把 32 字节的密钥。

### 1. 在服务器上导出
- 等服务器启动完、模型目录加载好（`/ysmguard list` 能列出模型）以后，执行 `/ysmguard pack export`（权限 ≥ 2，服务器控制台也可以）。
- 导出在后台线程进行，不卡服务器。完成后会报告模型数、数据块数、字节数、用时和文件位置：`<服务器目录>/ysmguard/pack/models.ysmpack`（`<服务器目录>` 就是 `server.properties` 所在的目录）。
- 同一时间只能有一个导出，正在导出时再执行会提示“已有一个模型包导出正在进行”。
- 文件是原子写入的：先写临时文件，写完才替换旧的 `models.ysmpack`。导出失败时（例如某个模型的文件读不出来）会报告原因，旧文件保持不变。
- 导出的是执行命令那一刻服务器发布的全部模型：`ysm/model` 里的服务器模型和玩家上传的模型，不管是否需授权。内置模型不导出，它们本来就在 YSM 的 jar 里。

### 2. 放进客户端整合包
- 把 `models.ysmpack` 复制到客户端游戏目录（`mods` 文件夹所在的那个目录）下的 `ysmguard/pack/`，即 `<客户端>/ysmguard/pack/models.ysmpack`，和服务器上的相对路径相同。
- 这个目录里的所有 `*.ysmpack` 都会被读取，同一份数据出现在多个文件里时，修改时间新的优先。一般只放一个，更新时直接覆盖。
- 客户端在进服后第一次加载模型时打开模型包（日志里有 `ysmguard: model pack … N chunks`），损坏的文件会被跳过并在日志里警告。模型包在游戏运行期间一直打开着（Windows 上这时无法覆盖它），所以先关游戏再更新文件，重启后生效。
- 服务端和客户端都要是 1.2.0。客户端连到不支持模型包的服务器（1.1.0，或没装 ysmguard）时根本不用模型包，和以前一样下载；1.1.0 的客户端连 1.2.0 的服务器也照常工作。

### 3. 模型有任何变化都要重新导出
- 模型包按 YSM 转换后的“容器 ID”匹配。模型一改（重新上传、换贴图、改动画、改 `ysm.json`……），它的容器 ID 就变了，模型包里的旧数据对不上，这个模型就像以前一样从服务器下载：不会出错，只是慢。没变的模型照样从模型包读取。
- 所以每次增加或修改模型以后，都重新执行 `/ysmguard pack export`，再把新的 `models.ysmpack` 发进整合包。升级 YSM 以后、删掉服务器的 `ysm/cache` 让 YSM 重新转换模型以后，也要重新导出：重新转换出的容器 ID 可能不同。
- 删掉的模型留在旧的模型包里没有关系：服务器不会再给它发密钥。
- 换了服务器密钥 `config/ysmguard/server-secret.bin` 以后，旧的模型包全部失效（客户端会发现解出来的数据校验不过，改从服务器下载），必须重新导出、重新分发。

### 4. 它保护什么，不保护什么
- 模型包里每个模型的数据都用 AES-256-CTR 加密，密钥 = HMAC-SHA256(服务器密钥, 模型的容器 ID)。服务器密钥只在服务器上，模型包里没有任何密钥：拿到整合包的人（包括从没进过服、或已经被封禁的人）解不开任何模型。
- 客户端要用某个模型时，通过 ysmguard 的加密通道向服务器要这个模型的密钥。服务器在主线程上用**和下载模型内容完全相同的规则**决定给不给：YSM 的授权检查和 `RestrictedAuth`、ysmguard 的 `ContentPolicy`（默认 `WORN`：管理员、所有者、被授权的玩家，或者有在线玩家正穿着这个模型）。也就是说，只有服务器此刻愿意把这个模型的内容发给他，他才能拿到密钥；拿不到密钥时，客户端照旧向服务器请求下载，这个请求同样会被拒绝。
- 密钥只在内存里，每次连接重新申请，断开就丢弃；不写盘，不写日志。解密出来的内容只交给 YSM，由 YSM 写进它自己的缓存，而这个缓存仍然由 ysmguard 加密（见第一节）。
- 解密出的每个数据块都要先通过 YSM 自己的校验（和从服务器下载的数据块是同一个校验：大小、BLAKE3 哈希，压缩块还要解压验证）。没通过的数据块（文件损坏、模型包不是这个服务器导出的）、密钥被拒绝或 10 秒内没有回应时，这些数据块自动改从服务器下载。
- 不保护的：服务器一旦把某个模型的密钥给了某个玩家（例如有人正穿着它），改过的客户端就能记下这把密钥，以后离线解开模型包里这个模型的数据。这和以前没有区别：以前他同样可以在那时把下载来的数据存下来。模型包的索引（模型 ID、数据块名称和大小）不加密，这些信息本来就随 YSM 的模型元数据发给所有玩家。

## 六、做不到的事（请了解）

- **客户端要渲染，就必须在内存和显卡里有解密后的网格和贴图。** 改过的客户端、内存转储、RenderDoc 这类 GL 抓帧工具，都能拿到它正在显示的模型。加密只保护网络和磁盘，挡不住一个被恶意修改的游戏进程。`WORN` 把能拿到的范围缩小到“有人正穿着的模型”；`RestrictedAuth = true` 再缩小到“自己有权用的模型”。
- 所有玩家都能拿到每个模型的缩略图、图标和元数据（名字、作者、骨骼数和面数、贴图名、动画名）。这是 YSM 模型界面的设计。`ClientNotDisplayModelPaths` 只能在界面上隐藏，不能阻止下载。
- 密钥交换不验证服务器身份。它能防被动窃听，但在离线模式下，有人在中间主动拦截（中间人攻击）就防不住。需要的话请开 `online-mode=true`，原版会再加一层带正版验证的加密。
- 改过的客户端可以记下服务器发来的缓存密钥，解开它**自己的**缓存。别人的缓存、别的机器上的缓存它解不开。
- 服务器上的模型文件是明文：`ysm/model`、YSM 转换出的 `ysm/cache/f/c/`，以及 `ysm/cache/f/catalog.sqlite` 里的模型元数据。YSM 3.0 没有服务器端加密：它只能**导入**旧版加密的 `.ysm` v3，而这种格式的 ChaCha 解密方法就在公开的 native 源码里，导入后同样转成明文缓存；而且服务器要用这个密钥，密钥就得和文件放在同一台机器上。所以服务器端只能靠文件权限保护（见上面的 `chmod`；最好用专用的系统账号运行服务器）。`/ysm export` 只在单人或局域网主机上能用，且只有管理员能用。
- YSM 的全局缓存目录被同一台电脑上所有用这个 YSM 版本的整合包共用。Windows 默认启用，位置是 `%LOCALAPPDATA%\ysm\cache`；macOS 在 `~/Library/Caches/ysm/cache`；Linux 在同时设置了 `XDG_DATA_HOME` 和 `XDG_CACHE_HOME` 时启用；设置了 `YSM_HOME` 时在 `$YSM_HOME/cache`。ysmguard 启动时会清掉里面的明文和临时缓存，所以同一台电脑上**没装 ysmguard 的整合包**在这之后要重新下载、重新烘焙（功能不受影响）。全局目录里旧布局（`remote`、`bake`、`previews`）的文件不会被自动删除；它们不会再被读取，介意的话可以手动删。
- 同一个模型如果同时出现在两个都装了 ysmguard 的服务器上，两边的缓存密钥不同，在两个服务器之间来回切换时会重复下载。旧文件会一直留在缓存目录里，因为 YSM 目前不清理被替换的下载缓存。

## 七、构建与离线检查

```bash
~/ysm/bin/heavy.sh ./build.sh       # 需要 ~/ysm/npr/mcdev（先跑一次 ~/ysm/npr/mod/tools/remap-mc.sh），YSM jar 默认 ~/ysm/ysm-merge-up/build/libs/…，可用 YSM_JAR 指定
~/ysm/bin/heavy.sh test/run.sh      # 加解密/握手/缓存测试 + 模型包测试 + Minecraft 成员引用检查 + mixin 目标检查 + 模型包端到端测试
```
`test/run.sh` 依次运行：
- `CryptoTest`：握手、记录加密、缓存通道（按 YSM 的暂存→校验→改名流程）、缓存路径规则、启动清理。
- `PackTest`：模型包的密钥和 IV 推导（对照用 Python 独立算出的固定向量）、文件格式往返与原子写入、损坏文件的处理、密钥请求/回复消息、客户端的密钥缓存（去重、拒绝、超时、断开），以及取数据包装器对各种情况的处理（全部在包里、部分在包里、某个数据块损坏、密钥被拒绝、超时、取消、网络失败）。
- `RefCheck`：jar 里引用的 Minecraft 成员在生产环境（SRG）的类里都存在。
- `MixinCheck`：对照 YSM jar 和生产环境的 Minecraft/Forge 类，静态检查每个 mixin 的目标类、目标方法（必须恰好匹配一个）、INVOKE 调用点、处理方法签名、`@Shadow` 和 `@Accessor` 字段，以及模型包挂在 `ClientModelRenderTargetManager.bindRemoteFetcher` 上的 `@ModifyVariable`。换 YSM 构建后必须先跑它：`/ysm model set` 对管理员的放行挂在 YSM 编译出的 lambda（`ModelCommand.lambda$set$2`）上，YSM 源码一变就可能需要跟着改。
- `PackRoundTrip`：不启动 Minecraft，用真正的 YSM 类和 YSM jar 里的 Linux native 库转换一个模型（默认 `~/ysm/efdata/models-v15/pelica`，可用 `MODELS`、`PACK_MODELS` 指定），用导出器写成模型包，再经取数据包装器读回每个数据块，逐个用 YSM 的 `ChunkDecoding.validateStored` 校验，并和服务器会发送的字节逐字节比较；用别的服务器的密钥时，所有数据块都必须改从“网络”获取。

`tools/moj2srg.tsrg`（公开仓库不含此文件）是 Forge 1.20.1 完整的官方名 → SRG 映射（ModDevGradle 生成的 officialToSrg，1.2.1 起替换了原来那份从 endfield_npr 复制、只含客户端常用成员的表）。
