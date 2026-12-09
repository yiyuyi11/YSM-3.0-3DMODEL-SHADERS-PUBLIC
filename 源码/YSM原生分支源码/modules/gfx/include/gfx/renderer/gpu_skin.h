#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <span>

#include <absl/status/status.h>
#include <absl/status/statusor.h>

#include "gfx/bake/baked_model.h"
#include "gfx/renderer/color.h"
#include "gfx/renderer/model_state.h"

// Flat std430 export of a baked model and of one ModelState publication for
// GPU skinning (YSM client.gpu, shaders/compute/gpuskin_*.comp). Contract:
// ~/ysm/handoff/gpuskin.md. Every section of a blob starts on a
// kSectionAlignment boundary so the host binds it with glBindBufferRange.
namespace ysm::gfx::renderer::gpu {
inline constexpr uint32_t kSectionAlignment = 256;
inline constexpr uint32_t kCubeVertexBit = 1u << 31;
inline constexpr uint32_t kQuadBackCopy = 1u;

enum class GroupKind : uint32_t {
    kMeshOpaque = 0,
    kMeshTranslucent = 1,
    kMeshOutline = 2,
    kCubeOpaque = 3,
    kCubeTranslucent = 4,
};

// Quad ranges in output order (StaticHeader::ranges index).
enum RangeIndex : uint32_t {
    kRangeMeshOpaque = 0,
    kRangeCubeOpaque = 1,
    kRangeMeshTranslucent = 2,
    kRangeCubeTranslucent = 3,
    kRangeMeshOutline = 4,
    kRangeCount = 5,
};

enum BoneFlags : uint32_t {
    kBoneVisited = 1,
    kBoneUniformScale = 2,
    kBoneNegativeOrientation = 4,
    kBoneRendered = 8,
};

// One skinned vertex. group: static group index, | kCubeVertexBit for cube
// corners; clip: GpuClip index + 1, 0 for none. Unused joint slots repeat
// joint 0 with weight 0.
struct GpuVertex {
    float pos[3];
    uint32_t group;
    float normal[3];
    uint32_t clip;
    float uv[2];
    uint32_t joints01;
    uint32_t joints23;
    float weights[4];
};
static_assert(sizeof(GpuVertex) == 64);

struct GpuMorphRange {
    uint32_t first;
    uint32_t count;
};
static_assert(sizeof(GpuMorphRange) == 8);

struct GpuMorphDelta {
    uint32_t morph;
    float delta[3];
};
static_assert(sizeof(GpuMorphDelta) == 16);

// capsules: the MeshAntiClip mask as (bits 0-31, bits 32-63), a uvec2 in
// std430 (8-byte aligned, 24-byte stride).
struct GpuClip {
    uint32_t capsules[2];
    float share;
    float allowance;
    float margin;
    uint32_t pad;
};
static_assert(sizeof(GpuClip) == 24);

// v: global vertex indices in the CPU writer's corner order (a back copy
// lists its front quad's corners as 0, 3, 2, 1).
struct GpuQuad {
    uint32_t v[4];
    float tangent[4];
    float mid_uv[2];
    uint32_t group;
    uint32_t flags;
};
static_assert(sizeof(GpuQuad) == 48);

struct GpuGroup {
    uint32_t first_quad;
    uint32_t quad_count;
    uint32_t owner_bone;
    uint32_t kind;
};
static_assert(sizeof(GpuGroup) == 16);

// Model-space bone pose; pose[r] = (m[0][r], m[1][r], m[2][r], m[3][r]),
// normal[r] = (n[0][r], n[1][r], n[2][r], 0).
struct GpuBone {
    float pose[3][4];
    float normal[3][4];
    uint32_t light;
    uint32_t opaque_color;
    uint32_t translucent_color;
    uint32_t flags;
};
static_assert(sizeof(GpuBone) == 112);

struct GpuCapsule {
    float head[3];
    float radius;
    float axis[3];
    float radius_delta;
    float center[3];
    float bound;
    float inverse_length_squared;
    float scale;
    uint32_t valid;
    uint32_t pad;
};
static_assert(sizeof(GpuCapsule) == 64);

// ranges: per RangeIndex (first_quad, quad_count). Output order: mesh.opaque,
// cutout, cutout_no_culling, mesh.translucent, translucent,
// translucent_culling, mesh.outline (baked vector order within each).
struct StaticHeader {
    uint32_t total_bytes = 0;
    uint32_t vertex_count = 0;
    uint32_t quad_count = 0;
    uint32_t group_count = 0;
    uint32_t morph_delta_count = 0;
    uint32_t clip_count = 0;
    uint32_t morph_count = 0;
    uint32_t capsule_count = 0;
    uint32_t bone_count = 0;
    uint32_t has_pbr = 0;
    uint32_t ranges[kRangeCount][2]{};
    uint32_t off_vertices = 0;
    uint32_t off_morph_range = 0;
    uint32_t off_morph_deltas = 0;
    uint32_t off_clips = 0;
    uint32_t off_quads = 0;
    uint32_t off_groups = 0;
};
static_assert(sizeof(StaticHeader) == 26 * sizeof(uint32_t));

struct FrameHeader {
    uint32_t total_bytes = 0;
    uint32_t bone_count = 0;
    uint32_t visible_words = 0;
    uint32_t morph_count = 0;
    uint32_t capsule_count = 0;
    uint32_t morph_active = 0;
    uint32_t off_bones = 0;
    uint32_t off_visible = 0;
    uint32_t off_morph_weights = 0;
    uint32_t off_capsules = 0;
};
static_assert(sizeof(FrameHeader) == 10 * sizeof(uint32_t));

absl::StatusOr<StaticHeader> StaticLayout(const bake::BakedModel& model);

// out must hold header.total_bytes; bytes between sections are zeroed.
absl::Status WriteStatic(const bake::BakedModel& model,
                         const StaticHeader& header, std::span<std::byte> out);

// Requires a valid publication.
absl::StatusOr<FrameHeader> FrameLayout(const ModelState& state);

// light and color as RenderParameters::light / color. Fails on non-finite
// poses (the CPU path rejects those draws too).
absl::Status WriteFrame(const ModelState& state, uint32_t light, Color color,
                        const FrameHeader& header, std::span<std::byte> out);
}  // namespace ysm::gfx::renderer::gpu
