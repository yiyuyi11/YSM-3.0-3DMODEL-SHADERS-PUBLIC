#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

#include <cglm/affine.h>
#include <cglm/cam.h>
#include <cglm/mat4.h>
#include <gtest/gtest.h>
#include <ylt/struct_pb.hpp>

#include "buffer.h"
#include "cpu.h"
#include "gfx/bake/baked_model.h"
#include "gfx/renderer/model_state.h"
#include "gfx/renderer/render.h"
#include "proto/asset/model/data/geo_model.proto.h"
#include "renderer/vertex/fallback.h"
#include "renderer/vertex/iris_54.h"
#include "renderer/vertex/iris_55.h"
#include "renderer/vertex/iris_56.h"
#include "renderer/vertex/iris_56_ar.h"
#include "renderer/vertex/vanilla.h"

namespace ysm::test {
namespace {
namespace model_proto = proto::asset::model::data;
using gfx::renderer::RenderContext;
using gfx::renderer::RenderPass;
using gfx::renderer::VertexKind;
constexpr simd::Tag<simd::Type::kNone> kGenericTag;
constexpr std::array kKinds{VertexKind::kFallback, VertexKind::kVanilla,
                            VertexKind::kIris56,   VertexKind::kIris56Ar,
                            VertexKind::kIris55,   VertexKind::kIris54};
constexpr std::array kContexts{RenderContext::kLevel, RenderContext::kIrisShadow,
                               RenderContext::kGui};
constexpr Byte kUntouched = 0xA5;

// Bytes per vertex as Render lays the kind out (Iris55 keeps its pad).
size_t VertexSize(VertexKind kind) {
    namespace vertex = gfx::renderer::vertex;
    switch (kind) {
        case VertexKind::kFallback:
            return sizeof(vertex::FallbackVertex);
        case VertexKind::kVanilla:
            return sizeof(vertex::VanillaVertex);
        case VertexKind::kIris56:
            return sizeof(vertex::Iris56Vertex);
        case VertexKind::kIris56Ar:
            return sizeof(vertex::Iris56ArVertex);
        case VertexKind::kIris55:
            return sizeof(vertex::Iris55Vertex);
        case VertexKind::kIris54:
            return sizeof(vertex::Iris54Vertex);
    }
    return 0;
}

// A player-sized draw two and a half blocks in front of a pitched camera, so
// translucent quads sort by a real view depth.
gfx::renderer::RenderParameters CameraParameters(RenderContext context,
                                                 RenderPass pass) {
    gfx::renderer::RenderParameters parameters{};
    const vec3 offset{0.4f, -1.2f, -2.5f};
    glm_translate_make(parameters.model, offset);
    glm_rotate_y(parameters.model, 2.4f, parameters.model);
    glm_scale_uni(parameters.model, 0.9375f);
    glm_mat4_identity(parameters.view);
    glm_rotate_x(parameters.view, 0.35f, parameters.view);
    glm_perspective(glm_rad(70.0f), 16.0f / 9.0f, 0.05f, 1024.0f,
                    parameters.projection);
    mat4 inverse_model;
    glm_mat4_inv(parameters.model, inverse_model);
    glm_mat4_transpose(inverse_model);
    glm_mat4_pick3(inverse_model, parameters.normal);
    parameters.ctx = context;
    parameters.pass = pass;
    parameters.light = 0x00f000a0;
    parameters.overlay = 0x000a0003;
    parameters.color.packed = 0xc0e0f0ff;
    parameters.iris_entity_id = 0x0003'0002'0001;
    return parameters;
}

// Every bone turned a little off rest, the same way every run.
std::vector<gfx::renderer::BoneAttribute> TurnedAttributes(size_t count) {
    std::vector<gfx::renderer::BoneAttribute> attributes(count);
    for (size_t bone = 0; bone < count; ++bone) {
        auto& attribute = attributes[bone];
        const auto phase = static_cast<float>(bone);
        attribute.rotation[0] = 0.3f * std::sin(1.3f * phase);
        attribute.rotation[1] = 0.3f * std::cos(0.7f * phase);
        attribute.rotation[2] = 0.2f * std::sin(2.1f * phase);
        attribute.scale[0] = attribute.scale[1] = attribute.scale[2] = 1.0f;
    }
    return attributes;
}

// One pass's output in a buffer prefilled with kUntouched and one vertex
// longer than the pass's count; the spare vertex must stay untouched.
std::vector<Byte> RenderPassBytes(const gfx::renderer::ModelState& state,
                                  VertexKind kind, RenderContext context,
                                  RenderPass pass) {
    const auto stride = VertexSize(kind);
    const auto count = gfx::renderer::PassVertexCount(state.Schedule(), pass);
    std::vector<Byte> output((count + 1) * stride, kUntouched);
    gfx::renderer::RenderResult result;
    const auto status = gfx::renderer::Render(
        output, kind, state, CameraParameters(context, pass), result);
    EXPECT_TRUE(status.ok()) << status;
    EXPECT_EQ(result, gfx::renderer::RenderResult::kSuccess);
    EXPECT_TRUE(std::all_of(output.end() - static_cast<ptrdiff_t>(stride),
                            output.end(),
                            [](Byte byte) { return byte == kUntouched; }))
        << "pass " << static_cast<int>(pass) << " wrote past its vertex count";
    output.resize(count * stride);
    return output;
}

// For every vertex kind and context, the translucent pass is byte for byte
// the main pass from translucent_vertex_offset on: the same quads in the
// same order (back to front, unsorted in the Iris shadow pass). Both start
// from the same bytes, so a byte one pass leaves alone the other must too.
void ExpectTranslucentPassMatchesMainTail(
    const gfx::renderer::ModelState& state) {
    const auto& schedule = state.Schedule();
    for (const auto context : kContexts) {
        for (const auto kind : kKinds) {
            SCOPED_TRACE(testing::Message()
                         << "context " << static_cast<int>(context)
                         << ", vertex kind " << static_cast<int>(kind));
            const auto stride = VertexSize(kind);
            const auto main =
                RenderPassBytes(state, kind, context, RenderPass::kMain);
            const auto translucent =
                RenderPassBytes(state, kind, context, RenderPass::kTranslucent);
            ASSERT_EQ(main.size(), schedule.vertex_count * stride);
            ASSERT_EQ(translucent.size(),
                      schedule.translucent_vertex_count * stride);
            const auto tail =
                main.begin() +
                static_cast<ptrdiff_t>(schedule.translucent_vertex_offset * stride);
            ASSERT_EQ(main.end() - tail,
                      static_cast<ptrdiff_t>(translucent.size()));
            const auto differs =
                std::mismatch(translucent.begin(), translucent.end(), tail).first;
            EXPECT_EQ(differs, translucent.end())
                << "first differing translucent vertex "
                << (differs - translucent.begin()) / static_cast<ptrdiff_t>(stride)
                << " of " << schedule.translucent_vertex_count;
            EXPECT_FALSE(std::all_of(translucent.begin(), translucent.end(),
                                     [](Byte byte) { return byte == kUntouched; }))
                << "neither pass wrote the translucent vertices";
        }
    }
}

// The first face_count faces of a box with corner i at
// origin + size * (i & 1, i >> 1 & 1, i >> 2 & 1), counter-clockwise seen
// from outside (+z, -z, +x, -x, +y, -y); inverted boxes point their normals
// inward. Every face samples u in [u0, u0 + 0.4], v in [0.05, 0.95].
model_proto::CubeLegacy MakeBox(std::array<float, 3> origin, float size,
                                float u0, bool inverted,
                                uint32_t face_count = 6) {
    model_proto::CubeLegacy cube;
    cube.faceCount = face_count;
    for (uint32_t corner = 0; corner < 8; ++corner) {
        for (uint32_t axis = 0; axis < 3; ++axis) {
            cube.pos.push_back(origin[axis] +
                               size * static_cast<float>(corner >> axis & 1));
        }
    }
    constexpr std::array<uint32_t, 24> kFaces{4, 5, 7, 6, 1, 0, 2, 3,
                                              5, 1, 3, 7, 0, 4, 6, 2,
                                              6, 7, 3, 2, 0, 1, 5, 4};
    const float n = inverted ? -1.0f : 1.0f;
    const std::array<float, 18> normals{0, 0, n,  0, 0, -n, n, 0, 0,
                                        -n, 0, 0, 0, n, 0,  0, -n, 0};
    cube.pos_indices.assign(kFaces.begin(), kFaces.begin() + face_count * 4);
    cube.normal.assign(normals.begin(), normals.begin() + face_count * 3);
    cube.uv = {u0, 0.05f, u0 + 0.4f, 0.05f, u0 + 0.4f, 0.95f, u0, 0.95f};
    for (uint32_t face = 0; face < face_count; ++face) {
        cube.uv_indices.insert(cube.uv_indices.end(), {0, 1, 2, 3});
    }
    return cube;
}

constexpr float kOpaqueU = 0.05f;
constexpr float kTranslucentU = 0.55f;

// Two bones whose cubes and mesh squares fill every partition of both
// passes, against a 2x1 texture opaque on the left and partly transparent on
// the right: root holds a solid box (cutout), a translucent box (translucent)
// and an inverted translucent box (translucent, culling); upper a translucent
// box and a single opaque face (cutout, no culling). The mesh has an opaque
// square on root and translucent squares on both bones at different depths.
model_proto::GeoModel MakeMixedModel() {
    model_proto::GeoModel model;
    model.bones.resize(2);
    model.bones[0].name = "root";
    model.bones[0].pivot = {0, 0, 0};
    model.bones[0].rotate = {0, 0, 0};
    model.bones[0].cubeCount = 3;
    model.bones[1].name = "upper";
    model.bones[1].parent = "root";
    model.bones[1].pivot = {0, 16, 0};
    model.bones[1].rotate = {0, 0, 0};
    model.bones[1].cubeCount = 2;
    model.cubes.cubes_legacy = {
        MakeBox({-0.75f, 0.0f, -0.25f}, 0.5f, kOpaqueU, false),
        MakeBox({0.25f, 0.0f, -0.25f}, 0.5f, kTranslucentU, false),
        MakeBox({-0.25f, 0.5f, -0.75f}, 0.5f, kTranslucentU, true),
        MakeBox({-0.25f, 1.0f, 0.25f}, 0.5f, kTranslucentU, false),
        MakeBox({-0.5f, 1.5f, -0.5f}, 1.0f, kOpaqueU, false, 1),
    };

    auto& mesh = model.mesh.emplace();
    const auto add_square = [&](float y, float z, float u0, uint32_t joint) {
        const auto first = static_cast<uint32_t>(mesh.positions.size() / 3);
        mesh.positions.insert(mesh.positions.end(),
                              {-0.5f, y, z, 0.5f, y, z, 0.5f, y + 0.5f, z,
                               -0.5f, y + 0.5f, z});
        mesh.uvs.insert(mesh.uvs.end(), {u0, 0.95f, u0 + 0.4f, 0.95f,
                                         u0 + 0.4f, 0.05f, u0, 0.05f});
        for (int vertex = 0; vertex < 4; ++vertex) {
            mesh.normals.insert(mesh.normals.end(), {0, 0, 1});
            mesh.joints.insert(mesh.joints.end(), {joint, 0, 0, 0});
            mesh.weights.insert(mesh.weights.end(), {1, 0, 0, 0});
        }
        mesh.triangles.insert(mesh.triangles.end(),
                              {first, first + 1, first + 2, first + 2,
                               first + 3, first});
    };
    add_square(0.0f, 0.5f, kOpaqueU, 0);
    add_square(0.0f, -1.0f, kTranslucentU, 0);
    add_square(1.0f, 1.0f, kTranslucentU, 1);
    return model;
}

std::string ReadFile(const std::string& path) {
    std::string bytes;
    FILE* file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) {
        return bytes;
    }
    char buffer[1 << 16];
    size_t read;
    while ((read = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        bytes.append(buffer, read);
    }
    std::fclose(file);
    return bytes;
}

std::shared_ptr<gfx::bake::BakedModel> Bake(std::string_view protobuf,
                                            gfx::bake::Texture texture,
                                            bool has_pbr) {
    auto baked = gfx::bake::BakeModel(StrBuf(protobuf), texture,
                                      {.origin_ver = 29, .has_pbr = has_pbr});
    EXPECT_TRUE(baked.ok()) << baked.status();
    return baked.ok() ? std::shared_ptr<gfx::bake::BakedModel>(std::move(*baked))
                      : nullptr;
}

TEST(TranslucentPassTest, EveryPartitionMatchesMainPassTail) {
    InitCpuInfo();
    std::string protobuf;
    struct_pb::to_pb(MakeMixedModel(), protobuf);
    const std::array<gfx::bake::Pixel, 2> pixels{
        gfx::bake::Pixel{255, 255, 255, 255},
        gfx::bake::Pixel{255, 255, 255, 160},
    };
    for (const bool has_pbr : {false, true}) {
        SCOPED_TRACE(has_pbr ? "pbr" : "no pbr");
        const auto baked =
            Bake(protobuf, gfx::bake::Texture(pixels.data(), 2, 1), has_pbr);
        ASSERT_NE(baked, nullptr);
        baked->VisitCubes([](const auto& cubes) {
            EXPECT_FALSE(cubes.cutout.empty());
            EXPECT_FALSE(cubes.cutout_no_culling.empty());
            EXPECT_EQ(cubes.translucent.size(), 2U);
            EXPECT_FALSE(cubes.translucent_culling.empty());
            EXPECT_FALSE(cubes.mesh.opaque.empty());
            EXPECT_EQ(cubes.mesh.translucent.size(), 2U);
        });

        const auto attributes = TurnedAttributes(2);
        gfx::renderer::ModelState state;
        const auto extracted =
            state.Extract(kGenericTag, baked, attributes, attributes.size());
        ASSERT_TRUE(extracted.ok()) << extracted.status();
        ASSERT_GT(state.Schedule().translucent_vertex_offset, 0U);
        ASSERT_GT(state.Schedule().translucent_vertex_count, 0U);
        ExpectTranslucentPassMatchesMainTail(state);

        // The translucent pass checks capacity against its own count.
        std::vector<Byte> too_small(
            (state.Schedule().translucent_vertex_count - 1) *
            gfx::renderer::vertex::VanillaVertex::kSize);
        gfx::renderer::RenderResult result;
        EXPECT_FALSE(gfx::renderer::Render(
                         too_small, VertexKind::kVanilla, state,
                         CameraParameters(RenderContext::kLevel,
                                          RenderPass::kTranslucent),
                         result)
                         .ok());
        EXPECT_EQ(result, gfx::renderer::RenderResult::kOutputRejected);
    }
}

// Imported models (YSM_TRANSLUCENT_MODELS: comma separated GeoModel protobufs
// written by tools/ysmgen GenGeoDump, e.g. /tmp/sp/pb/qs-new.pb and
// pelica-new.pb), baked against an 8x8 texture whose right half is partly
// transparent so both passes hold many meshlets, posed off rest.
TEST(TranslucentPassTest, ImportedModelsMatchMainPassTail) {
    const auto* list = std::getenv("YSM_TRANSLUCENT_MODELS");
    if (list == nullptr) {
        GTEST_SKIP() << "YSM_TRANSLUCENT_MODELS not set";
    }
    InitCpuInfo();
    std::array<gfx::bake::Pixel, 64> pixels{};
    for (size_t texel = 0; texel < pixels.size(); ++texel) {
        pixels[texel] = {255, 255, 255,
                         static_cast<uint8_t>(texel % 8 < 4 ? 255 : 160)};
    }
    std::string_view rest(list);
    while (!rest.empty()) {
        const auto comma = rest.find(',');
        const std::string path(rest.substr(0, comma));
        rest = comma == std::string_view::npos ? std::string_view{}
                                               : rest.substr(comma + 1);
        SCOPED_TRACE(path);
        const auto protobuf = ReadFile(path);
        ASSERT_FALSE(protobuf.empty()) << path;
        for (const bool has_pbr : {false, true}) {
            SCOPED_TRACE(has_pbr ? "pbr" : "no pbr");
            const auto baked =
                Bake(protobuf, gfx::bake::Texture(pixels.data(), 8, 8), has_pbr);
            ASSERT_NE(baked, nullptr);
            const auto attributes = TurnedAttributes(baked->Bones().list.size());
            gfx::renderer::ModelState state;
            const auto extracted =
                state.Extract(kGenericTag, baked, attributes, attributes.size());
            ASSERT_TRUE(extracted.ok()) << extracted.status();
            const auto& schedule = state.Schedule();
            ASSERT_GT(schedule.translucent_vertex_offset, 0U);
            ASSERT_GT(schedule.translucent_vertex_count, 0U);
            std::printf("translucent pass %s%s: %u of %u vertices, scheduling mode %d\n",
                        path.c_str(), has_pbr ? " (pbr)" : "",
                        schedule.translucent_vertex_count, schedule.vertex_count,
                        static_cast<int>(schedule.mode));
            ExpectTranslucentPassMatchesMainTail(state);
        }
    }
}
}  // namespace
}  // namespace ysm::test
