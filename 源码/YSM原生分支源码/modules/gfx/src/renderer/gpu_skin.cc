#include "gfx/renderer/gpu_skin.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <vector>

#include "anti_clip.h"
#include "err.h"

namespace ysm::gfx::renderer::gpu {
namespace {
constexpr uint64_t AlignUp(uint64_t value) noexcept {
    return (value + kSectionAlignment - 1) / kSectionAlignment *
           kSectionAlignment;
}

uint32_t PackPair(uint32_t low, uint32_t high) noexcept {
    return (low & 0xFFFFu) | (high << 16);
}

// The static export in host order, before it is laid out in sections.
struct StaticData {
    std::vector<GpuVertex> vertices;
    std::vector<GpuMorphRange> morph_ranges;
    std::vector<GpuMorphDelta> morph_deltas;
    std::vector<GpuClip> clips;
    std::vector<GpuQuad> quads;
    std::vector<GpuGroup> groups;
    uint32_t ranges[kRangeCount][2]{};
    uint32_t morph_count = 0;
};

// Visits the groups in output order: f(range, kind, meshlet) for mesh
// groups, c(range, kind, cube group, back_copies) for cube groups.
template <typename Cubes, typename MeshFn, typename CubeFn>
absl::Status VisitGroups(const Cubes& cubes, MeshFn&& mesh, CubeFn&& cube) {
    for (const auto& meshlet : cubes.mesh.opaque) {
        YSM_RETURN_IF_ERROR(
            mesh(kRangeMeshOpaque, GroupKind::kMeshOpaque, meshlet));
    }
    for (const auto& group : cubes.cutout) {
        YSM_RETURN_IF_ERROR(
            cube(kRangeCubeOpaque, GroupKind::kCubeOpaque, group, false));
    }
    for (const auto& group : cubes.cutout_no_culling) {
        YSM_RETURN_IF_ERROR(
            cube(kRangeCubeOpaque, GroupKind::kCubeOpaque, group, true));
    }
    for (const auto& meshlet : cubes.mesh.translucent) {
        YSM_RETURN_IF_ERROR(mesh(kRangeMeshTranslucent,
                                 GroupKind::kMeshTranslucent, meshlet));
    }
    for (const auto& group : cubes.translucent) {
        YSM_RETURN_IF_ERROR(cube(kRangeCubeTranslucent,
                                 GroupKind::kCubeTranslucent, group, true));
    }
    for (const auto& group : cubes.translucent_culling) {
        YSM_RETURN_IF_ERROR(cube(kRangeCubeTranslucent,
                                 GroupKind::kCubeTranslucent, group, false));
    }
    for (const auto& meshlet : cubes.mesh.outline) {
        YSM_RETURN_IF_ERROR(
            mesh(kRangeMeshOutline, GroupKind::kMeshOutline, meshlet));
    }
    return absl::OkStatus();
}

template <typename Cubes>
absl::StatusOr<StaticData> BuildStatic(const Cubes& cubes) {
    using Block = typename std::remove_cvref_t<decltype(cubes.mesh)>::Block;
    static constexpr size_t kLanes = Block::kLanes;
    const auto& mesh = cubes.mesh;
    const bool has_morphs =
        !mesh.morphs.empty() && mesh.morph_offsets.size() == mesh.blocks.size() + 1;
    const bool has_clips = mesh.anti_clip_offsets.size() == mesh.blocks.size() + 1;

    StaticData data;
    data.morph_count = has_morphs ? static_cast<uint32_t>(mesh.morphs.size()) : 0;
    uint32_t current_range = 0;
    auto begin_group = [&](uint32_t range) {
        if (range != current_range || data.groups.empty()) {
            for (auto r = current_range; r <= range; ++r) {
                if (r > current_range || data.groups.empty()) {
                    data.ranges[r][0] = static_cast<uint32_t>(data.quads.size());
                }
            }
            current_range = range;
        }
    };

    auto add_mesh = [&](uint32_t range, GroupKind kind,
                        const bake::Meshlet& meshlet) -> absl::Status {
        YSM_ASSERT(static_cast<size_t>(meshlet.first_block) + meshlet.block_count <=
                           mesh.blocks.size() &&
                       static_cast<size_t>(meshlet.first_quad) + meshlet.quad_count <=
                           mesh.quads.size(),
                   absl::InternalError("Meshlet exceeds the mesh streams."));
        begin_group(range);
        const auto group_index = static_cast<uint32_t>(data.groups.size());
        const auto first_quad = static_cast<uint32_t>(data.quads.size());
        std::vector<uint32_t> block_base(meshlet.block_count);
        for (uint32_t local = 0; local < meshlet.block_count; ++local) {
            const auto global = meshlet.first_block + local;
            const auto& block = mesh.blocks[global];
            YSM_ASSERT(block.vertex_count <= kLanes && block.joint_count <= Block::kMaxJoints,
                       absl::InternalError("Mesh block lane count is invalid."));
            block_base[local] = static_cast<uint32_t>(data.vertices.size());
            uint32_t clip_first = 0;
            uint32_t clip_last = 0;
            if (has_clips) {
                clip_first = mesh.anti_clip_offsets[global];
                clip_last = mesh.anti_clip_offsets[global + 1];
                YSM_ASSERT(clip_first <= clip_last && clip_last <= mesh.anti_clip.size(),
                           absl::InternalError("Anti-clip offsets are invalid."));
            }
            uint32_t morph_first = 0;
            uint32_t morph_last = 0;
            if (has_morphs) {
                morph_first = mesh.morph_offsets[global];
                morph_last = mesh.morph_offsets[global + 1];
                YSM_ASSERT(morph_first <= morph_last && morph_last <= mesh.morph_deltas.size(),
                           absl::InternalError("Morph offsets are invalid."));
            }
            for (uint32_t lane = 0; lane < block.vertex_count; ++lane) {
                GpuVertex vertex{};
                for (size_t axis = 0; axis < 3; ++axis) {
                    vertex.pos[axis] = block.pos[axis][lane];
                    vertex.normal[axis] = block.normal[axis][lane];
                }
                vertex.uv[0] = block.uv[0][lane];
                vertex.uv[1] = block.uv[1][lane];
                uint32_t joints[4];
                for (size_t k = 0; k < 4; ++k) {
                    const bool used = k < block.joint_count;
                    joints[k] = used ? block.joint[k] : block.joint[0];
                    vertex.weights[k] = used ? block.weight[k][lane] : 0.0f;
                }
                vertex.joints01 = PackPair(joints[0], joints[1]);
                vertex.joints23 = PackPair(joints[2], joints[3]);
                vertex.group = group_index;
                for (auto c = clip_first; c < clip_last; ++c) {
                    const auto& clip = mesh.anti_clip[c];
                    if (clip.lane != lane) {
                        continue;
                    }
                    YSM_ASSERT(vertex.clip == 0,
                               absl::InternalError("Two anti-clip records for one lane."));
                    data.clips.push_back(
                        {{static_cast<uint32_t>(clip.capsules),
                          static_cast<uint32_t>(clip.capsules >> 32)},
                         clip.share,
                         clip.allowance,
                         clip.margin,
                         0});
                    vertex.clip = static_cast<uint32_t>(data.clips.size());
                }
                if (has_morphs) {
                    GpuMorphRange morph_range{
                        static_cast<uint32_t>(data.morph_deltas.size()), 0};
                    for (auto d = morph_first; d < morph_last; ++d) {
                        const auto& delta = mesh.morph_deltas[d];
                        if (delta.lane != lane) {
                            continue;
                        }
                        YSM_ASSERT(delta.morph < mesh.morphs.size(),
                                   absl::InternalError("Morph delta target is out of range."));
                        data.morph_deltas.push_back(
                            {delta.morph,
                             {delta.delta[0], delta.delta[1], delta.delta[2]}});
                        ++morph_range.count;
                    }
                    data.morph_ranges.push_back(morph_range);
                }
                data.vertices.push_back(vertex);
            }
            for (auto c = clip_first; c < clip_last; ++c) {
                YSM_ASSERT(mesh.anti_clip[c].lane < block.vertex_count,
                           absl::InternalError("Anti-clip record names a padding lane."));
            }
            for (auto d = morph_first; d < morph_last; ++d) {
                YSM_ASSERT(mesh.morph_deltas[d].lane < block.vertex_count,
                           absl::InternalError("Morph delta names a padding lane."));
            }
        }
        for (uint32_t q = 0; q < meshlet.quad_count; ++q) {
            const auto& source = mesh.quads[meshlet.first_quad + q];
            GpuQuad quad{};
            float mid_u = 0.0f;
            float mid_v = 0.0f;
            for (size_t corner = 0; corner < 4; ++corner) {
                const auto slot = source.slot[corner];
                const auto local = slot / kLanes;
                const auto lane = slot % kLanes;
                YSM_ASSERT(local < meshlet.block_count &&
                               lane < mesh.blocks[meshlet.first_block + local].vertex_count,
                           absl::InternalError("Mesh quad names a padding lane."));
                quad.v[corner] = block_base[local] + static_cast<uint32_t>(lane);
                const auto& block = mesh.blocks[meshlet.first_block + local];
                mid_u += block.uv[0][lane] * 0.25f;
                mid_v += block.uv[1][lane] * 0.25f;
            }
            for (size_t k = 0; k < 4; ++k) {
                quad.tangent[k] = source.tangent[k];
            }
            quad.mid_uv[0] = mid_u;
            quad.mid_uv[1] = mid_v;
            quad.group = group_index;
            data.quads.push_back(quad);
        }
        data.groups.push_back({first_quad, meshlet.quad_count, meshlet.bone_index,
                               static_cast<uint32_t>(kind)});
        data.ranges[range][1] += meshlet.quad_count;
        return absl::OkStatus();
    };

    auto add_cube = [&](uint32_t range, GroupKind kind, const auto& group,
                        bool back_copies) -> absl::Status {
        using Group = std::remove_cvref_t<decltype(group)>;
        begin_group(range);
        const auto group_index = static_cast<uint32_t>(data.groups.size());
        const auto first_quad = static_cast<uint32_t>(data.quads.size());
        const auto cube_count =
            Group::kCubeGroupCapacity > 1 ? group.cube_count : 1U;
        YSM_ASSERT(cube_count <= Group::kCubeGroupCapacity,
                   absl::InternalError("Cube group count is invalid."));
        const uint32_t bone = group.bone_index;
        for (uint32_t cube = 0; cube < cube_count; ++cube) {
            const auto& attr = group.cube_attr[cube];
            YSM_ASSERT(attr.quad_count <= 6,
                       absl::InternalError("Cube quad count is invalid."));
            for (uint32_t q = 0; q < attr.quad_count; ++q) {
                const auto attr_index = Group::GetQuadAttrIndex(cube, q);
                const auto& quad_attr = attr.quad_attr[q];
                const auto base = static_cast<uint32_t>(data.vertices.size());
                for (size_t corner = 0; corner < 4; ++corner) {
                    const auto index = group.vertex_index[corner][attr_index];
                    YSM_ASSERT(index < group.pos[0].size(),
                               absl::InternalError("Cube corner index is invalid."));
                    GpuVertex vertex{};
                    for (size_t axis = 0; axis < 3; ++axis) {
                        vertex.pos[axis] = group.pos[axis][index];
                        vertex.normal[axis] = group.normal[axis][attr_index];
                    }
                    vertex.uv[0] = quad_attr.uv[corner][0];
                    vertex.uv[1] = quad_attr.uv[corner][1];
                    vertex.group = group_index | kCubeVertexBit;
                    vertex.joints01 = PackPair(bone, bone);
                    vertex.joints23 = PackPair(bone, bone);
                    vertex.weights[0] = 1.0f;
                    if (has_morphs) {
                        data.morph_ranges.push_back(
                            {static_cast<uint32_t>(data.morph_deltas.size()), 0});
                    }
                    data.vertices.push_back(vertex);
                }
                GpuQuad quad{};
                for (size_t k = 0; k < 4; ++k) {
                    quad.v[k] = base + static_cast<uint32_t>(k);
                    quad.tangent[k] = group.tangent[k][attr_index];
                }
                quad.mid_uv[0] = quad_attr.mid_uv[0];
                quad.mid_uv[1] = quad_attr.mid_uv[1];
                quad.group = group_index;
                data.quads.push_back(quad);
                if (back_copies) {
                    quad.v[1] = base + 3;
                    quad.v[3] = base + 1;
                    quad.flags = kQuadBackCopy;
                    data.quads.push_back(quad);
                }
            }
        }
        const auto quad_count =
            static_cast<uint32_t>(data.quads.size()) - first_quad;
        data.groups.push_back({first_quad, quad_count, bone,
                               static_cast<uint32_t>(kind)});
        data.ranges[range][1] += quad_count;
        return absl::OkStatus();
    };

    YSM_RETURN_IF_ERROR(VisitGroups(cubes, add_mesh, add_cube));
    // Empty trailing ranges start at the end.
    for (auto r = current_range + 1; r < kRangeCount; ++r) {
        data.ranges[r][0] = static_cast<uint32_t>(data.quads.size());
    }
    if (data.groups.empty()) {
        for (auto& range : data.ranges) {
            range[0] = 0;
        }
    }
    return data;
}

absl::StatusOr<StaticHeader> LayoutStatic(const bake::BakedModel& model,
                                          const StaticData& data) {
    StaticHeader header;
    header.vertex_count = static_cast<uint32_t>(data.vertices.size());
    header.quad_count = static_cast<uint32_t>(data.quads.size());
    header.group_count = static_cast<uint32_t>(data.groups.size());
    header.morph_delta_count = static_cast<uint32_t>(data.morph_deltas.size());
    header.clip_count = static_cast<uint32_t>(data.clips.size());
    header.morph_count = data.morph_count;
    header.capsule_count = static_cast<uint32_t>(model.Springs().body.size());
    header.bone_count = static_cast<uint32_t>(model.Bones().list.size());
    header.has_pbr = model.Info().has_pbr ? 1 : 0;
    std::memcpy(header.ranges, data.ranges, sizeof(header.ranges));
    uint64_t offset = 0;
    auto section = [&](uint32_t& field, uint64_t bytes) {
        offset = AlignUp(offset);
        field = static_cast<uint32_t>(offset);
        offset += bytes;
    };
    section(header.off_vertices, data.vertices.size() * sizeof(GpuVertex));
    section(header.off_morph_range, data.morph_ranges.size() * sizeof(GpuMorphRange));
    section(header.off_morph_deltas, data.morph_deltas.size() * sizeof(GpuMorphDelta));
    section(header.off_clips, data.clips.size() * sizeof(GpuClip));
    section(header.off_quads, data.quads.size() * sizeof(GpuQuad));
    section(header.off_groups, data.groups.size() * sizeof(GpuGroup));
    offset = AlignUp(offset);
    YSM_ASSERT(offset <= std::numeric_limits<uint32_t>::max() &&
                   header.bone_count <= 0x10000u,
               absl::ResourceExhaustedError("GPU skin export is too large."));
    header.total_bytes = static_cast<uint32_t>(offset);
    return header;
}

template <typename T>
void CopySection(std::span<std::byte> out, uint32_t offset,
                 const std::vector<T>& values) {
    if (!values.empty()) {
        std::memcpy(out.data() + offset, values.data(), values.size() * sizeof(T));
    }
}

template <typename Cubes>
uint32_t CountGroups(const Cubes& cubes) noexcept {
    return static_cast<uint32_t>(
        cubes.mesh.opaque.size() + cubes.cutout.size() +
        cubes.cutout_no_culling.size() + cubes.mesh.translucent.size() +
        cubes.translucent.size() + cubes.translucent_culling.size() +
        cubes.mesh.outline.size());
}

uint8_t MultiplyChannel(uint8_t parent, uint8_t value) noexcept {
    return static_cast<uint8_t>(
        (static_cast<uint32_t>(parent) * value + 127u) / 255u);
}

bool Finite(const float* values, size_t count) noexcept {
    for (size_t i = 0; i < count; ++i) {
        if (!std::isfinite(values[i])) {
            return false;
        }
    }
    return true;
}
}  // namespace

absl::StatusOr<StaticHeader> StaticLayout(const bake::BakedModel& model) {
    return model.VisitCubes([&](const auto& cubes) -> absl::StatusOr<StaticHeader> {
        YSM_DECLARE_OR_RETURN(data, BuildStatic(cubes));
        return LayoutStatic(model, data);
    });
}

absl::Status WriteStatic(const bake::BakedModel& model,
                         const StaticHeader& header, std::span<std::byte> out) {
    return model.VisitCubes([&](const auto& cubes) -> absl::Status {
        YSM_DECLARE_OR_RETURN(data, BuildStatic(cubes));
        YSM_DECLARE_OR_RETURN(expected, LayoutStatic(model, data));
        YSM_ASSERT(std::memcmp(&expected, &header, sizeof(header)) == 0,
                   absl::InvalidArgumentError("Stale GPU skin static header."));
        YSM_ASSERT(out.size() >= header.total_bytes,
                   absl::InvalidArgumentError("GPU skin static buffer is too small."));
        std::memset(out.data(), 0, header.total_bytes);
        CopySection(out, header.off_vertices, data.vertices);
        CopySection(out, header.off_morph_range, data.morph_ranges);
        CopySection(out, header.off_morph_deltas, data.morph_deltas);
        CopySection(out, header.off_clips, data.clips);
        CopySection(out, header.off_quads, data.quads);
        CopySection(out, header.off_groups, data.groups);
        return absl::OkStatus();
    });
}

absl::StatusOr<FrameHeader> FrameLayout(const ModelState& state) {
    YSM_ASSERT(state.IsValid(),
               absl::FailedPreconditionError("ModelState is invalid."));
    const auto& model = *state.Model();
    FrameHeader header;
    header.bone_count = static_cast<uint32_t>(model.Bones().list.size());
    const auto group_count =
        model.VisitCubes([](const auto& cubes) { return CountGroups(cubes); });
    header.visible_words = (group_count + 31) / 32;
    header.morph_count = model.VisitCubes([](const auto& cubes) {
        const auto& mesh = cubes.mesh;
        return !mesh.morphs.empty() &&
                       mesh.morph_offsets.size() == mesh.blocks.size() + 1
                   ? static_cast<uint32_t>(mesh.morphs.size())
                   : 0U;
    });
    header.capsule_count = static_cast<uint32_t>(model.Springs().body.size());
    header.morph_active =
        header.morph_count != 0 && state.HasActiveMorphs() ? 1 : 0;
    uint64_t offset = 0;
    auto section = [&](uint32_t& field, uint64_t bytes) {
        offset = AlignUp(offset);
        field = static_cast<uint32_t>(offset);
        offset += bytes;
    };
    section(header.off_bones, uint64_t{header.bone_count} * sizeof(GpuBone));
    section(header.off_visible, uint64_t{header.visible_words} * 4);
    section(header.off_morph_weights, uint64_t{header.morph_count} * 4);
    section(header.off_capsules, uint64_t{header.capsule_count} * sizeof(GpuCapsule));
    offset = AlignUp(offset);
    YSM_ASSERT(offset <= std::numeric_limits<uint32_t>::max(),
               absl::ResourceExhaustedError("GPU skin frame is too large."));
    header.total_bytes = static_cast<uint32_t>(offset);
    return header;
}

absl::Status WriteFrame(const ModelState& state, uint32_t light, Color color,
                        const FrameHeader& header, std::span<std::byte> out) {
    YSM_DECLARE_OR_RETURN(expected, FrameLayout(state));
    YSM_ASSERT(std::memcmp(&expected, &header, sizeof(header)) == 0,
               absl::InvalidArgumentError("Stale GPU skin frame header."));
    YSM_ASSERT(out.size() >= header.total_bytes,
               absl::InvalidArgumentError("GPU skin frame buffer is too small."));
    std::memset(out.data(), 0, header.total_bytes);
    const auto& model = *state.Model();
    const auto pose_view = state.PoseView();
    const auto bone_count = header.bone_count;
    auto visited = [&](uint32_t bone) {
        return bone < pose_view.bone_visited.size() &&
               bone < pose_view.bone_poses.size() &&
               pose_view.bone_visited[bone] != 0;
    };
    std::vector<uint8_t> rendered(bone_count, 0);
    for (const auto bone : pose_view.render_bone_indices) {
        YSM_ASSERT(bone < bone_count,
                   absl::InternalError("Render bone index is out of range."));
        rendered[bone] = 1;
    }

    auto* bones = reinterpret_cast<GpuBone*>(out.data() + header.off_bones);
    for (uint32_t bone = 0; bone < bone_count; ++bone) {
        auto& destination = bones[bone];
        if (!visited(bone)) {
            continue;
        }
        const auto& source = pose_view.bone_poses[bone];
        YSM_ASSERT(Finite(&source.pose[0][0], 16) && Finite(&source.normal[0][0], 9) &&
                       std::isfinite(source.tangent_orientation),
                   absl::InvalidArgumentError("Non-finite bone pose."));
        for (size_t row = 0; row < 3; ++row) {
            for (size_t column = 0; column < 4; ++column) {
                destination.pose[row][column] = source.pose[column][row];
            }
            for (size_t column = 0; column < 3; ++column) {
                destination.normal[row][column] = source.normal[column][row];
            }
        }
        Color opaque;
        opaque.components.r = MultiplyChannel(color.components.r, source.color.components.r);
        opaque.components.g = MultiplyChannel(color.components.g, source.color.components.g);
        opaque.components.b = MultiplyChannel(color.components.b, source.color.components.b);
        opaque.components.a = color.components.a;
        auto translucent = opaque;
        translucent.components.a =
            MultiplyChannel(color.components.a, source.color.components.a);
        destination.opaque_color = opaque.packed;
        destination.translucent_color = translucent.packed;
        destination.light = source.glowing == 0xFFu
                                ? light
                                : (static_cast<uint32_t>(source.glowing) << 4) |
                                      (static_cast<uint32_t>(source.glowing) << 20);
        destination.flags = kBoneVisited |
                            (source.uniform_scale ? kBoneUniformScale : 0U) |
                            (source.tangent_orientation < 0.0f ? kBoneNegativeOrientation : 0U) |
                            (rendered[bone] != 0 ? kBoneRendered : 0U);
    }

    auto* visible = reinterpret_cast<uint32_t*>(out.data() + header.off_visible);
    uint32_t group = 0;
    auto mark = [&](bool shown) {
        if (shown) {
            visible[group / 32] |= 1u << (group % 32);
        }
        ++group;
    };
    auto owner_rendered = [&](uint32_t bone) {
        return bone < bone_count && rendered[bone] != 0 && visited(bone);
    };
    YSM_RETURN_IF_ERROR(model.VisitCubes([&](const auto& cubes) -> absl::Status {
        const auto& mesh = cubes.mesh;
        return VisitGroups(
            cubes,
            [&](uint32_t, GroupKind, const bake::Meshlet& meshlet) -> absl::Status {
                bool shown = owner_rendered(meshlet.bone_index);
                for (uint32_t local = 0; shown && local < meshlet.block_count; ++local) {
                    const auto& block = mesh.blocks[meshlet.first_block + local];
                    for (size_t k = 0; k < block.joint_count; ++k) {
                        shown &= visited(block.joint[k]);
                    }
                }
                mark(shown);
                return absl::OkStatus();
            },
            [&](uint32_t, GroupKind, const auto& cube_group, bool) -> absl::Status {
                mark(owner_rendered(cube_group.bone_index));
                return absl::OkStatus();
            });
    }));

    if (header.morph_active != 0) {
        auto* weights = reinterpret_cast<float*>(out.data() + header.off_morph_weights);
        const auto source = state.MorphWeights();
        const auto count = std::min<size_t>(source.size(), header.morph_count);
        std::memcpy(weights, source.data(), count * sizeof(float));
    }

    const auto& body = model.Springs().body;
    auto* capsules = reinterpret_cast<GpuCapsule*>(out.data() + header.off_capsules);
    for (size_t index = 0; index < body.size(); ++index) {
        const auto bone = body[index].bone;
        if (!visited(bone)) {
            continue;
        }
        PosedBodyCapsule posed;
        PoseBodyCapsule(body[index], pose_view.bone_poses[bone].pose, posed);
        auto& destination = capsules[index];
        std::memcpy(destination.head, posed.head, sizeof(destination.head));
        std::memcpy(destination.axis, posed.axis, sizeof(destination.axis));
        std::memcpy(destination.center, posed.center, sizeof(destination.center));
        destination.radius = posed.radius;
        destination.radius_delta = posed.radius_delta;
        destination.bound = posed.bound;
        destination.inverse_length_squared = posed.inverse_length_squared;
        destination.scale = posed.scale;
        destination.valid = posed.valid ? 1 : 0;
    }
    return absl::OkStatus();
}
}  // namespace ysm::gfx::renderer::gpu
