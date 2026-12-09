# 渲染设计

上级契约：[系统边界](../README.md#系统边界)。

## 职责与边界

CPU 渲染管线将已验证模型几何与骨骼姿态转换为 Minecraft 可提交的顶点数据。Java 侧选择纹理、绘制状态与宿主输出路径；native 侧执行几何烘焙（bake）、帧状态提取（extract）与顶点计算（render）；缓冲上传与 draw 调用交由 Minecraft 或 Iris 完成。

## Seam Contract

- 获取可消费的几何、帧状态或 locator：[帧状态发布与借用](#帧状态发布与借用)。
- 将顶点交给宿主 consumer 并裁决宿主接管：[顶点输出与宿主接管](#顶点输出与宿主接管)。

### 共同规则

适用范围：本页两项交接。

#### 本地呈现边界

本机显隐开关见[本地呈现决策](../../product-decisions/requirements/req-control-local-presentation.md#ddlocal-player-controls-presentation)，仅影响本机呈现。本机 body 生产与绘制许可分离：屏蔽自身时 body 仍可推进动画，第一人称手臂结束使用，恢复时按 body 实际安装重配对。[一致渲染需求](../../product-decisions/requirements/req-render-model-consistently.md#reqrender-model-consistently)要求受支持路径视觉等价，内部 `BakedModel`、schedule 与序列化 cache 不构成公开格式。Renderer 经模型管理 lease 保活共享资源，不另建 target cache 或独立引用计数。

```mermaid
flowchart LR
    Content["模型几何与基础纹理"] --> Bake["bake：不可变几何"]
    Bake --> Extract["extract：帧状态"]
    Pose["实体动画姿态"] --> Extract
    Extract --> Render["render：顶点输出"]
    Context["绘制元数据与输出区间"] --> Render
    Render --> Host["Minecraft 或 Iris 提交"]
```

| 阶段 | 输入 | 输出与边界 |
|---|---|---|
| Bake | 几何、基础纹理 alpha、UV 约定与选项 | 不可变几何与前序骨骼映射；不传纹理，不算动画 |
| Extract | 已烘焙几何与实体 `BoneAttribute` | 帧状态、借用 view、locator 与调度计划；不生顶点 |
| Render | 有效帧状态、矩阵光照上下文、顶点布局与输出区间 | 成功后交给宿主 consumer；不改动画，不提交 draw |

#### 几何烘焙、分区与缓存归属

Model Schema、`BakedModel`（只读运行期对象）与 Serialized cache（依赖机器 SIMD 与 ABI 的可删派生物）三者独立。Renderer 仅向[模型存储](../model-management/storage/derived-artifacts.md)提供 bake profile（版本、ABI、SIMD、UV、选项），内容身份归存储层；cache 校验或 SIMD 不匹配直接拒绝不迁移。

稳定前序骨骼遍历约束 Java/native 层级；每 `CubeGroup` 归属单骨骼与单逻辑分区。基础纹理 UV 采样决定 alpha 分类（全透面省略，二值透明归透明分区，版本化 UV 在分类前确定）。内部名 `cutout` 表示不透明 opaque：

| 逻辑分区 | 映射语义 |
|---|---|
| `cutout` / `cutout_no_culling` | 不透明：前者允许背面剔除，后者保留正反两面 |
| `translucent` / `translucent_culling` | 透明：前者保留正反两面，后者保留烘焙绕序下的反向完整 cube 语义 |

#### 状态与绘制并发

- 同一 `ModelState` 的 Extract/Render/resize/释放串行；不同实体的 Java 动画求值与 Extract 并行。
- 当前 `NativeRenderer` 共享 `ParallelExecutor`、translucent scratch 与 fallback 缓冲，故 `Render` 调用侧目前全局串行（拆共享可变态后可放开多实体并发）。
- `AnimationParallelTicker.renderWorld` 在 `renderLevel` 入口开启范围（每负责方至多登记一次），绘制按需单实体 `Future.get` 或渲染线程直跑未领任务，出口 `finally` 汇合剩余任务并交付 `body -> arm` 投影（遇中断先 `get` 再恢复）。GUI 模型列表固定 `GuiFrameInput` 并授予专属单次许可，全 `join` 后主线程发布与注册纹理。共享事实读写窗口须等全部世界与 GUI 读者交接完毕才重开写入（见[共享事实读写窗口](../integration/overview.md#共享事实读写窗口)）。

### 帧状态发布与借用

**前置条件与输入**

帧结果仅在原负责方、原安装、对应输出槽与兼容 `RenderContext` 下有效；安装替换、撤销或 hook 改许可后须重新核验资格，不凭可达 view 或已完成任务复用旧资格。

**结果与保证**

Extract 通过后按三阶段契约交付帧状态、借用 view、locator 与调度计划。前序遍历遇非有限值或零缩放跳过整棵子树；隐藏当前几何影响本骨骼与 locator，隐藏子级保留当前骨骼跳过后代；颜色/透明/glow 不继承，非法 packed 值直接失败。

#### 几何与可见面

Cube 完整性按原始六面判断（正/负尺寸完整块要求三轴同正/同负，零厚度不具剔除资格）：

| 几何条件 | 可见面规则 |
|---|---|
| 完整且全不透明正尺寸块 | 背面剔除 |
| 完整负尺寸块（含三轴镜像） | 正面剔除（保描边外壳），不因透明改变 |
| 不完整块或透明正尺寸块 | 保留可见背面 |

一/二轴镜像及从内部向外观察不在保证范围内。

#### 局部根提取与第一人称配对

`extractSubtree()` 接收合法根索引与完整同序属性，忽略根外祖先变换、隐藏与无效属性；越界或长度不匹配失效。第一人称按 target 与 `GeoModel` 维护 `LeftArm`/`RightArm`/`Background` 三槽（左右手读共享纯动画属性，缺一侧根骨骼仅影响该侧；背景读声明初始属性；`PreparedPart` 绑定安装/几何/部位/revision 不保活资源）。本体结果交回主线程与 client tick 均对齐手臂，新手臂按本体实际 FULL 请求取独立 Ready lease；旧本体合法但当前拒新 lease 时，旧本体继续画、手部交回宿主。

每次绘制刷新矩阵/光照/相机，`RenderContext` 决定槽位与复用（仅本地玩家第一人称主世界身体可让渡外部第一人称动画；Iris shadow 均按阴影路径）：

| 路径 | 槽位与执行 |
|---|---|
| 合格 / 未预调度 level 实体 | Canonical immutable 槽（预调度走动画 worker，未预调度同步） |
| inventory / paperDoll / firstPersonMod / 本地玩家独立或第一人称 irisShadow | Mutable 槽，同步求值，不覆盖 canonical |
| GUI 预览 / 独立 hand | GUI 同帧复用（列表走专属许可）；hand 沿 level immutable 局部提取，背景不推进 |

Canonical 复用仅在完整发布后记录，新帧/mutable 求值/不兼容请求即撤销；恢复输出不重放已提交动作。

**所有权与时序**

#### 资源与状态

`BakedModel` 跨实体共享；`ModelState` 保活底层 backing 并独占姿态与调度。Java 侧 `BonePoseView` 与 locator 为纯借用 view，Extract 后不留输入 `BoneAttribute`。下一次 Extract、`invalidate` 或 `close` 前须结束旧 view 消费——Java 引用可达不延长 native 地址有效期（内存安全边界）。`GeoRenderData` 绑定负责方与安装，`consumePrepared` 同窗口借用并在 hook 返回后复核资格；回调触发 reset/retire 立即撤销资格，借用退出后物理释放。

**失败与拒收**

**先撤后发**：`GeoModelState.extract()` 先撤销 Java 消费资格，JNI 入口先清 native valid 标志；层级遍历、调度构建、JNI 写回与 Java 后置校验全通过才发布，任一步失败保持不可消费。成功 draw 或纯输出拒绝不撤销姿态；状态损坏则撤销。

**证据与依赖**

依赖[实体执行权](../animation/entity-lifecycle.md#执行权与任务交接)与[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)。

### 顶点输出与宿主接管

**前置条件与输入**

帧状态须满足[帧状态发布与借用](#帧状态发布与借用)资格。三正交维度决定输出：Java `RenderType` 选宿主状态与 consumer，native context 表绘制环境（Iris shadow 属环境非 `VertexKind`），`VertexKind` 选顶点布局。

骨骼网格（导入的人形模型）另有两处差异。未启用光影包且模型没有半透明顶点时，不透明部分改用 `ysm_toon` 类型：顶点格式同原版实体，纹理状态另把模型的 LabPBR 高光贴图绑到 `Sampler3`（`CustomPBRTextureSet.toonSpecular` 首次使用时上传并随贴图组关闭；没有高光贴图时绑定中性的布料值）。着色器 `assets/ysm/shaders/core/ysm_toon` 取终末地、少女前线2 的写实向三渲二（软阴影、无描边、靠边缘光勾轮廓、按材质区分粗糙度、主光暖而阴影冷）：光照方向取原版实体的两盏灯，主光微暖（1/0.985/0.96）；漫反射以 N·L 0.1–0.4 平滑过渡（次表面散射的皮肤 0.25±0.3，并在交界处带一点暖色散射光），亮部随光照角再柔和衰减到 84%，不像平涂；暗部按材质着色并略补饱和度，不发灰：衣服转向冷的天光（0.78/0.80/0.88，与这类模型自带 MMD `toon_defo` 色阶的暗端相近）、头发偏冷（0.84/0.82/0.90）、皮肤保持暖色且足够深以塑造体积（0.94/0.80/0.78；模型自带的 `skin` 色阶暗端 0.98/0.88/0.85 是为 MMD 自带的环境光调的，照搬会让皮肤发平）；朝下的面保留 88% 的光、朝上的面全亮（天光与地面反射），暗部不死黑；高光为 GGX（光滑度与 F0 来自高光贴图，金属以反照率为 F0 并压低漫反射），强度 0.35、轻度压缩；头发（高光贴图蓝通道 115–135，按头发而非皮肤着色；140 以上为皮肤）改用沿世界竖直方向、宽而柔的 Kajiya-Kay 光泽（强度 0.08，七成取发色，浅色头发不会被推成白条）；菲涅尔边缘光（1−|N·V| 0.5–0.9）亮侧偏暖 20%、暗侧偏冷 14%，代替描边把人物从背景里勾出来。输出保持在显示范围内：这类模型的皮肤和布料贴图画得接近纯白，漫反射整体乘 0.94，高光与边缘光以滤色（screen）叠在漫反射上而不是相加，亮部不会被推成一块死白。世界光照（lightmap）最后整体相乘，所以高光、散射光和边缘光都随环境亮度变暗，夜里不会自己发亮。眼睛（蓝通道孔隙度 5）照终末地的做法不接收由头部形状产生的明暗，也不叠加高光与边缘光，贴图里画好的明暗和高光原样显示；世界光照照常作用，只在夜里保留固有色的 35% 作为下限（下限，不是发光）。双面网格的背面翻转法线，色调、受伤红闪、世界光照与雾同原版。第一人称手臂（`CustomFirstPersonArmRenderer`）在模型带骨骼网格时用同一类型，与身体同一套明暗：原版实体着色的两盏灯在手臂朝上的面上相加到饱和，接近纯白的皮肤贴图就成了一根没有明暗的白柱。启用光影包时（Oculus `isShaderPackInUse`）光影包的实体程序必须负责光照，网格照旧走原版 `entityCutoutNoCull`，同一张高光贴图经 Iris 的 PBR 加载器交给光影包；`ysm_toon` 的明暗、冷暖、边缘光此时都不生效。YSM 对光影包光照唯一的控制是顶点色：`ToonRenderTypes.tint()` 把网格（含第一人称手臂与描边外壳）乘以客户端配置 `ShaderPackMeshBrightness`（默认 0.85，0.5–1；1 为不改动），为卡通着色画得接近纯白的贴图在光影包的日光下不再整片过曝。直写路径由原生端按 Iris 实体格式写入逐顶点平滑法线与逐四边形切线；回退路径逐顶点交给 `VertexConsumer`，而 Oculus 的 `BufferBuilder` 扩展在四边形模式下每凑满四个顶点就用面法线覆盖它们（三角形模式才保留逐顶点法线），所以回退路径在光影包下是逐面法线。模型带描边外壳时（`humanoid.json` 的 `"outline": true`），主体绘制成功后，非阴影通道再以背面剔除的 `entityCutout` 绘制同一份发布的描边外壳（native outline pass，顶点数单独发布）；外壳只是几何，有无光影包都显示。Battlefield Movement 趴下时，`GeoReplacedEntityRenderer.setupRotations` 用它的身体朝向（`ProneGeometry.bodyYaw`）代替原版身体朝向转模型：它按这个朝向把摄像机放在身体前方，原版朝向跟着视线转，会把头转离摄像机。

发光实体（药水 Glowing、光灵箭、队伍色轮廓）经原版 `OutlineBufferSource` 绘制：只有 `outline()` 非空的类型才会在主 consumer 之外再把轮廓写进实体轮廓目标（`entity_outline` 后处理读取它）。原版由 `createCompositeState(true)` 从纹理状态的 cutout 贴图推导轮廓类型 `RenderType.outline(texture)`，它的 `TextureStateShard` 每次 setup 都对模型贴图调 `setFilter(false, false)`，这个最近邻、无 mipmap 的过滤状态会一直留在贴图上，之后 `ysm_toon` 与 endfield_npr（都按上传时的状态采样：层内最近邻、层间线性）就丢了 mip 层。所以 `ysm_toon` 包成 `ToonRenderTypes.Wrapped`，`outline()` 返回自己的发光轮廓类型（`ToonRenderTypes.GLOW`：与原版 outline 同样的着色器、剔除、深度与输出目标，`isOutline()` 为真以便套队伍色，纹理只用 `RenderSystem.setShaderTexture` 绑定、不改过滤）。发光时这次 draw 拿到的是多路 consumer，GPU 蒙皮不接管，整次走 CPU 回放，同时写入主缓冲与轮廓缓冲。取消 `RenderModelEvent` 自行绘制的扩展不经过这里，发光轮廓需要自己写入（endfield_npr 取 `renderType().outline()`，同样是这个类型）。

**结果与保证**

绘制接管使用当次本体更新结果：玩家本体缺有效输出跳帧防闪现；载具/投射物失败交回宿主一次（鱼漂用零俯仰样本，退休跳过并告警一次）；第一人称左右手成功（含合法空几何）取消该侧宿主手臂，缺根保留宿主；hook 返回后复核借用，若退休实体则在借用退出后释放安装。

#### RenderType、context 与 VertexKind

| 路径 | 选择与交接 |
|---|---|
| Vanilla / Iris direct | Consumer 暴露 `VertexBufferAccessor` 且匹配 `NEW_ENTITY` 或 Iris 布局；native 成功后直接推进区间 |
| Fallback（`FallbackVertexWriter`） | 无 accessor 或未知布局；native 成功后完整回放至原 `VertexConsumer` |

- RGB 按 `round(parent * bone / 255)`，不透明保留上层 alpha，透明乘骨骼 alpha；glow `-1` 沿用上层光照，`0–15` 覆盖双光照；双面背面反转法线，非保角重归一化，PBR 切线修正镜像与背面手性。透明顶点仅在单次 draw 内由远及近排序（Iris shadow 保原序），未写入预留容量不得暴露旧内存。
- `NativeRenderer.render()` 返回 `boolean`：有效空结果校验通过返 `true`，非空须推进 direct 区间或完成整段 fallback 回放才返 `true`。

**所有权与时序**

#### 并行输出与宿主提交

并行顶点任务写入预分配互不重叠区间，同一几何组不跨任务拆分。宿主输出区间同步借用给单次 Render（扩容、anchor、禁止重入与 fence 见[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)）。

**失败与拒收**

#### 输出与失败

| 失败类型 | 处理与传播 |
|---|---|
| 纯输出拒绝（姿态完整，但区间不足/矩阵非法/输出溢出） | 仅拒本次输出，保留姿态；不推进 direct，不回放 fallback |
| 状态撤销（姿态损坏/顶点数不匹配；混合失败优先） | 撤销发布状态；不推进 direct，不回放 fallback |
| Fallback 回放期间宿主 `VertexConsumer` 抛异常 | 原样向外传播，无回滚 |
| 实体求值期 OOM | 执行负责方收尾，绘制拿不到 Prepared；不包宿主 consumer |

公共错误不默认切输出路径兜底，语义等价见[创作语义优先](../../product-decisions/requirements/req-render-model-consistently.md#ddauthoring-semantics-before-optimization)。

**证据与依赖**

依赖[帧状态发布与借用](#帧状态发布与借用)、[帧内借用](../native-runtime/jni-and-memory.md#帧内借用)与[渲染问题](../../status/known-issues/rendering.md)。

## 设计取舍

- **按完整几何组预分配互不重叠输出区间**：消除多线程 append 竞争，保证顶点顺序确定与容量一次算清；代价是超大几何组可能导致尾部负载不均。
- **共享 scratch/fallback 缓冲与执行器**：降低单帧临时分配；代价是 `Render` 调用侧目前全局串行，未来并发 `Render` 需先拆分共享态。

## 实现与验证入口

| 核心入口 | 职责 |
|---|---|
| `NativeBakedModel` | `bake`/`read`/`serialize` 不可变几何与前序骨骼映射 |
| `GeoModelState` / `NativeModelState` | 先撤后发、canonical/mutable 槽与局部根提取 |
| `BonePoseView` | Extract 产出的帧内借用姿态与 locator 视图 |
| `NativeRenderer` / `FallbackVertexWriter` | 路径探测、direct 推进、fallback 完整回放与提交判定 |
| `IGeoRenderer` / `GeoRenderData` | 宿主接管裁决、借用窗口与 hook 后复核 |
| `AnimationParallelTicker` | `renderLevel` 异步求值范围、按需汇合与 `body -> arm` 投影 |

视觉、重入与验证缺口见[渲染问题](../../status/known-issues/rendering.md)。

## 分支扩展（pelica）

本节记录本分支在上游渲染设计之上增加的烘焙分区、弹簧物理与输出路径（原 `implementation/bake-and-partition.md`、`implementation/vertex-output.md` 中的分支内容，上游已合并删除这两份文档）。

### 蒙皮网格分区

GeoModel 的 `SkinnedMesh` 烘焙为两个额外分区：`mesh_opaque` 写 opaque 输出，`mesh_translucent` 进入透明排序区。三角形按基础纹理 UV 覆盖区域分类：含部分 alpha 的进入透明分区；全不透明与二值透明留在 opaque，由宿主 alpha test 丢弃透明像素，避免逐面排序；全透明三角形省略。

每个三角形归属权重和最大的 joint（owner bone），owner 提供 light、颜色与 `cubes_hidden` 语义，并决定该三角形进入哪根骨骼的调度区间。同一 owner 与分区内，共享一条反向边的两个三角形合并为一个 quad，共享边作为 quad 对角线（顶点 0 到 2），与宿主 QUADS 索引顺序一致；无法配对的三角形以重复顶点的 quad 输出。

Quad 按 meshlet 组织：每个 meshlet 最多 256 个顶点槽与 128 个 quad，只引用自身顶点，因此 worker 能在 L1 scratch 中完成蒙皮与输出，不需要跨 worker 同步。Meshlet 内顶点按 joint 集合分为 SIMD 宽度的 lane block，同一 block 共享 joint，蒙皮时每个 joint 广播一个矩阵、按 lane 权重混合；单 joint block 等价于刚性变换。Mesh 不做 CPU 背面剔除，法线逐顶点输出。

Extract 记录本帧实际写入姿态的骨骼。Render 只为模型引用的 joint 计算外层矩阵与骨骼姿态的乘积；任一 joint 本帧未被提取（隐藏子树、零缩放、非有限姿态）时，依赖它的 meshlet 输出退化 quad，输出容量与调度不变。

Morph target 在烘焙时按 lane 落到 block：`morph_offsets` 给出每个 block 的偏移条目区间，条目记录 morph 下标、lane 与满权重偏移；没有 morph 的模型两者为空。Extract 按驱动骨骼的动画属性算出各 morph 权重；Render 只为有条目的 block 复制一份静止位置、加上加权偏移后再蒙皮，全部权重为 0 时跳过。顶点在 meshlet 间复制时偏移随之复制，因此 worker 仍只读本 meshlet 的数据。

`outline_triangles` 烘焙为第三个网格分区 `mesh_outline`（反向外壳描边）。它们不做纹素分类、始终不透明，按 owner bone 分组并配对成 quad 的规则与普通三角形相同；配对后的两个半 quad 都是源三角形的循环轮换，单独的三角形输出为 (v0, v1, v2, v2)，所以每个三角形保持原绕序，可交给背面剔除。普通 `Render` 不输出该分区，publication 的总顶点数也不含它；描边 pass（JNI flags 第 18–19 位为 1）只输出该分区，顶点数单独发布（`NativeModelState.getOutlineVertexCount()`），偏移从 0 开始写入调用方另给的 buffer。

### 弹簧骨骼

GeoModel 的 `SpringBones` 烘焙为 `BakedSprings`：joint 换算到烘焙骨骼序并按骨骼升序排列，祖先先于后代模拟；碰撞体与链按原下标保留。Baked cache 携带同一数据，读取时校验下标、升序与有限值。

完整 Extract（不含第一人称子树提取）在骨骼姿态写完后执行一步模拟，状态按 `ModelState`（即每个渲染上下文）保存：每个 joint 保留末端的当前与上一位置，先用宿主给出的上一步到本步模型空间的变换搬运，再按 VRM SpringBone 规则积分惯性（`drag` 按 1/60 s 定义，按实际步长换算）、指向动画方向的刚度与重力，保持骨长，推出链上碰撞体，最后以 pivot 为中心把 joint 的整个子树旋转到末端方向（姿态与法线矩阵同步）。与 VRM 不同，平移部分的阻尼作用在相对身体的速度上，只保留 15% 作为空气阻力：VRM 按世界速度衰减，持续移动会像强风一样把头发压向身后，而 Minecraft 常长时间以疾跑速度移动；起步、急停与转身仍按惯性摆动。步长超过 0.1 s 按 0.1 s 积分；宿主要求重置、模型更换、骨骼本帧未提取或出现非有限值时，从动画姿态重新开始。

宿主输入（`PhysicsFrame`）由 Java 在每次 level / GUI 绘制时记录模型到世界的变换得到：level 用相机位置与逆视图旋转把相机空间还原到世界坐标，GUI 留在屏幕空间（下方为 +Y），Iris 阴影 pass 不记录。下一次 Extract 使用前后两次被记录的绘制之间的运动和当前的重力方向，因此物理跟随宿主运动滞后一帧，但游泳、鞘翅、骑乘与 GUI 旋转都按实际绘制变换处理。两次 Extract 间隔超过 0.5 s、坐标空间切换或一步移动超过 8 个模型单位时重置。

环境碰撞：活体实体（预览与 GUI 除外）在每次姿态更新时给出地板点与身边的方块，随之后的 level 绘制记录，下一次 Extract 换算到该绘制的模型空间写入 `PhysicsFrame`。地板点在骑乘或坐下时（乘客且载具让骑手坐下，Carry On 抱在怀里的除外）取载具的座位点（脚下 0.6 格，随实体缩放，即 `MotionRulesSeat` 让座位落到的位置），否则取脚下的地面（足迹内最高、不高于脚的方块碰撞顶面，向下至多 2 格）；方块是足迹 1.5 格内高出地面的方块碰撞盒（墙、台阶、半砖、栅栏，相接的合并，最近的至多 8 个）。`SpringEnvironment` 只在实体换方块格或姿态时（另每 40 tick 一次，接住身边的改动）重新读取，其余帧不分配内存。地板是只向上推的平面，身体代理胶囊轴线的最低点更低时（腿垂在座位下的坐骑、椅子：脚踝）降到那里；头部低于地板不超过 0.02 模型单位的 joint 与布料岛粒子按平面碰撞体保持在地板之上，离地取命中半径但最多 0.02（Magica Cloth 2 外套 8–15 cm 的粒子半径是为大腿胶囊定的，用满会把外套撑在腰间）。方块把尾端从头部或本步起点所在一侧最近的面推出（同样的离地距离），头部与起点都在方块里的链照旧。默认弹簧在碰撞 pass 中处理两者；布料岛把地板作为够得着它的粒子的近邻平面碰撞体（Magica Cloth 2 点接触与其他碰撞体一起平均并带摩擦），方块按逐字段的数组在 SIMD lane 中检测（`Blocks`，按粒子批次，推出时记一次接触），每步先用各链的包围盒判断方块是否靠近布料岛，不靠近时整段跳过。地板随 23 个 float、方块随 120 个 float 的帧下发，按 native 的 `nPhysicsFloatCount` 选择，旧 native 仍收 21 个 float；无环境数据时逐位同前。

### 半透明 pass

半透明 pass（`NativeRenderer.renderTranslucent()`，native `RenderPass::kTranslucent`，JNI flags 第 18–19 位为 2）只输出半透明 cube 与网格分区，顶点数为 `NativeModelState.getTranslucentVertexCount()`，字节与 `render()` 在不透明顶点之后写出的部分完全相同（同样的 quad 与排序）。不透明部分改走 GPU 蒙皮的 draw 用它把半透明部分照旧交给宿主 consumer；它不向弹簧物理报告 draw，报告由同一 draw 的不透明部分负责。

### GPU 蒙皮路径

`IGeoRenderer.render()` / `renderOutline()` 先尝试 `GpuDraw`（`client.gpu`），不成立时整次 draw 退回上面的 CPU 路径。GPU 路径只接管 level 与 Iris shadow context 下、consumer 为可识别布局的普通 BufferBuilder 的 draw；GUI、纸娃娃、第一人称、离屏、其他来源的多路 consumer、未知布局、`GpuSkinning=false`、兼容渲染器、缺少 OpenGL 4.3 compute 或 SSBO 能力不足时一律走 CPU，`GpuSkinning` 在首次判定及状态变化时记录日志。

发光实体经 vanilla `OutlineBufferSource` 绘制：带 outline 类型的 RenderType 拿到的是多路 consumer，即主缓冲加上把每个顶点的颜色换成队伍颜色的 outline 缓冲。`GpuDraw` 从 `OutlineBufferSource` 取出主缓冲，照常蒙皮并绘制本体或外描边 hull，再用同一份蒙皮结果在 outline 类型的状态下立即绘制它的全部区间（本体含半透明区间）：outline shader 丢弃纹理中完全透明的像素，输出到实体描边目标，其 Color 属性取队伍颜色常量。隐身的发光实体只绘制这层轮廓，蒙皮写成 outline 类型自身的布局。outline shader 无法读取蒙皮布局时，轮廓仍由 CPU 写入 outline 缓冲。取消 YSM 的绘制、自行绘制角色的渲染 mod 用 `GpuDraw.drawGlow()` 补上这层轮廓：它按调用方给的 pose 绘制 `GpuSkinnedMesh.of()`（白色 tint）那份模型空间蒙皮，返回 false 时由调用方用 CPU 写出。

| 环节 | 写入者与交接 |
|---|---|
| 静态数据 | Native `gpu::StaticLayout/WriteStatic`（每个烘焙模型一次，每个 mesh LOD 级别是独立模型）由 `GpuSkinModel` 上传为一个 GL buffer；模型被回收后由 `GpuSkinner` 删除 |
| 帧数据 | Native `gpu::FrameLayout/WriteFrame` 从当前 publication 导出模型空间骨骼矩阵、所属骨骼的光照与颜色、组可见性、morph 权重与模型空间身体胶囊 |
| 计算 | 阶段 A 逐顶点做 morph、蒙皮、防穿模推出与外层变换；阶段 B 逐 quad 按宿主 `VertexFormat` 的元素偏移写出 4 个顺序顶点（vanilla `NEW_ENTITY` 与各 Iris 实体布局） |
| 绘制 | `GpuDraw` 在 RenderType 状态下用其 shader 立即绘制不透明网格与 cube 区间；半透明分区仍经 `renderTranslucent()` 由 CPU 排序后交给宿主 consumer |

同一 publication 在同一帧内按（空间、布局、外层矩阵、光照、overlay、颜色、实体 id）只蒙皮一次：Iris `ExtendedShader` 使用模型空间结果并把 pose 并入 `ModelViewMat`（Iris 由它推导 `NormalMat`），因此 shadow pass 与主 pass 共用一次蒙皮；其他 shader（vanilla、`ysm_toon`、`ysm_outline`）读取 pose 空间的位置与法线计算雾与光照，使用带 pose 的结果。防穿模推出在模型空间进行，对相似变换与 CPU 等价。隐藏的组输出零面积 quad；cube 的无剔除面带一份反向副本，cube 区间总是剔除背面绘制。输出页每帧重新分配、在下一帧开始前不变；GL 命令顺序保证下一帧的计算写入排在本帧读取之后。渲染 mod 通过 `GpuSkinnedMesh.of()` 读取模型空间的 `NEW_ENTITY` 结果，契约见该类说明。
