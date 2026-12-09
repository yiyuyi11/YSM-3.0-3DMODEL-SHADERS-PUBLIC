# 修改说明（MODIFICATIONS）

本目录是 [YesSteveModel-Native](https://github.com/YesSteveModel/YesSteveModel-Native)（YSM 的 native 层）的修改版：
YSM-3.0-3DMODEL 项目的 YSM 原生分支，以上游 `dev` 的 `d8bddc2` 为基础，由 pelica 修改和扩展。YSM jar 里的
`libysm.so`、`ysm.dll` 由它构建。

- **许可**：和上游一样按 Apache License 2.0 授权，许可正文见 [LICENSE](LICENSE)。本项目对它的修改同样按 Apache-2.0
  授权，不按 YSM-3.0-3DMODEL 仓库根目录的 MIT。
- **第三方组件**：清单见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)（本分支加入的 bc7enc_rdo 也列在那里），各组件
  保留自己的许可。
- **修改标注**（Apache-2.0 第 4 条 b 项）：下面列出相对上游 `d8bddc2` 改过的上游文件（M）和本分支新增的文件（A），
  没有列出的文件与上游相同。清单按本分支 `e79b6e1` 生成（`git diff --name-status --no-renames d8bddc2 e79b6e1`），
  之后的改动见提交记录。

This directory is a modified version of YesSteveModel-Native, based on upstream `dev` commit `d8bddc2` and changed by
pelica for the YSM-3.0-3DMODEL project; the natives in the YSM jars are built from it. Like upstream it is licensed
under the Apache License 2.0 (LICENSE), and so are this project's changes. Third-party components are listed in
THIRD_PARTY_LICENSES.md. The files listed below were modified (M) or added (A) relative to upstream `d8bddc2` (list
generated at `e79b6e1`); every other file is upstream's, unchanged.

## 改过的上游文件（M，28 个）

- `THIRD_PARTY_LICENSES.md`
- `docs/infrastructure/gfx.md`
- `modules/codec/include/codec/zstd.h`
- `modules/codec/src/codec/zstd.cc`
- `modules/core/src/cpu.h`
- `modules/gfx/include/gfx/bake/baked_model.h`
- `modules/gfx/include/gfx/renderer/model_state.h`
- `modules/gfx/include/gfx/renderer/render.h`
- `modules/gfx/include/gfx/renderer/schedule.h`
- `modules/gfx/src/bake/baked_model.cc`
- `modules/gfx/src/bake/baked_serializer.cc`
- `modules/gfx/src/renderer/model_state_impl.inc`
- `modules/gfx/src/renderer/render.cc`
- `modules/gfx/src/renderer/render_impl.inc`
- `modules/gfx/src/renderer/render_state.h`
- `modules/gfx/src/renderer/render_state_impl.inc`
- `modules/gfx/src/renderer/schedule.cc`
- `modules/gfx/src/renderer/vertex/iris_55.h`
- `modules/lib-jni/src/algo/zstd.cc`
- `modules/lib-jni/src/bake/bake_model.cc`
- `modules/lib-jni/src/bake/model_result.h`
- `modules/lib-jni/src/render/model_state.cc`
- `modules/lib-jni/src/render/render.cc`
- `modules/lib-jni/src/runtime/abi_version.h`
- `modules/proto/include/proto/asset/model/data/geo_model.proto.h`
- `modules/test/src/iris_vertex_test.cc`
- `modules/test/src/zstd_test.cc`
- `third-party/zstd/conandata.yml`

## 新增的文件（A，19 个）

- `modules/codec/include/codec/image/bc7.h`
- `modules/codec/src/codec/image/bc7.cc`
- `modules/codec/src/codec/image/bc7enc/bc7decomp.cpp`
- `modules/codec/src/codec/image/bc7enc/bc7decomp.h`
- `modules/codec/src/codec/image/bc7enc/bc7enc.cpp`
- `modules/codec/src/codec/image/bc7enc/bc7enc.h`
- `modules/gfx/include/gfx/renderer/gpu_skin.h`
- `modules/gfx/src/renderer/anti_clip.h`
- `modules/gfx/src/renderer/gpu_skin.cc`
- `modules/gfx/src/renderer/morph.cc`
- `modules/gfx/src/renderer/spring_lanes.inc`
- `modules/gfx/src/renderer/spring_physics.cc`
- `modules/lib-jni/src/image/bc7.cc`
- `modules/lib-jni/src/render/gpu_skin.cc`
- `modules/test/src/anti_clip_test.cc`
- `modules/test/src/mesh_render_test.cc`
- `modules/test/src/spawn_cost_test.cc`
- `modules/test/src/spring_physics_test.cc`
- `modules/test/src/translucent_pass_test.cc`
