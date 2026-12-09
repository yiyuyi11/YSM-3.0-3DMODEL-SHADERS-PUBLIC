# 新模型动作自动导入脚本

## 文件

```text
E:\GD656MAPEDDIT\downloads\v19.63-pose\model_action_import.py
E:\GD656MAPEDDIT\downloads\v19.63-pose\tools\LocoDump.java
```

## 用途

给新加入的 YSM 人形模型自动生成 V20 动作叠加文件：

```text
<模型目录>/animations/main.animation.json
```

它不会手写动作，也不会覆盖模型网格、贴图或基础动作；流程是：

1. 调用 YSM 自己的 importer（LocoDump）读取新模型；
2. 获取新模型实际导入后的骨架、rest 旋转和基础动作集；
3. 从 donor 模型（默认 pelica）读取 `stage:*` 动作；
4. 把 donor 的世界空间旋转差映射到新模型的 rest 骨架；
5. 写入新模型的 `animations/main.animation.json`；
6. 用 `CheckPose` 解析校验。

基础动作（HumanMega 手臂、工具挥击、匍匐、持枪等）由当前 YSM jar 在导入时生成，脚本只补充 jar 不生成的 `stage:*` 动作。

## 用法

```text
python model_action_import.py <新模型目录>
python model_action_import.py <新模型目录> --donor <模型目录>
python model_action_import.py <新模型目录> --out <输出文件>
```

默认 donor：

```text
D:\USTBL\.minecraft\versions\测试\ysm\model\pelica
```

例子：

```text
python model_action_import.py "D:\USTBL\.minecraft\versions\测试\ysm\model\新模型"
```

成功后会输出：

```text
[1/4] importing target: ...
[2/4] importing donor: ...
[3/4] retargeting 58 stage clips
[4/4] overlay: ...
[ok] CheckPose: OK
```

## 已验证

用当前客户端的 93 个模型之一做过回归：

```text
目标：鸣潮_莉莉_修模绑骨后
基础动作：328
补充 stage 动作：58
总动作：386
CheckPose：OK
```

同一模型作为 donor/target 时，retarget 前后旋转差为 0（按 360° 等价角比较）。

## 注意

- 需要 JDK 21、`checkrun.args`、`base.jar`、`ysm.dll` 和 v19.63-pose 开发工作区；
- 新模型必须是 YSM 支持的人形模型（VRM/PMX/PMD/XPS）；
- `model.json` 的 rest 来自 YSM 自己的 importer，不是手工假设；
- 如果新模型和 donor 的骨架比例差异很大，建议换一个相近骨架的 donor；
- 这是“骨架重定向”生成，不是从原始 FBX 重新解算；需要逐模型视觉检查。
