# 导入资源

YSM jar 里打包的导入器数据。重新构建 1.20.1 时复制到 `源码/YSM分支源码/src/main/resources/ysm/` 下，
1.21.1 移植版复制到 `源码/NeoForge/ysm/src/main/resources/ysm/` 下（endfield_mc2 已在移植版分支里）。

- `endfield_mc2/`：Magica Cloth 2 布料设置（8 个模型，每个模型一个 JSON，`index.tsv` 是索引）。
- `endfield_face/`：面部表情姿势（26 个角色，每个角色一个 JSON，`index.json` 是索引）。
- `endfield_idle/`：待机微风（v21.9 起）用的数据：26 个角色各自的识别骨骼、较安静布料组的 MC2 受风比例，以及 endminf 的待机头发/布料动作层（98 根骨，2 秒）。
- `garment_surface/`：服装贴合配置（9 份 protobuf，`index.tsv` 是索引）。

