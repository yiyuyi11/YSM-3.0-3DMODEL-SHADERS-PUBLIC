#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <span>

#include <gtest/gtest.h>

#include "cpu.h"
#include "renderer/buffer/iris.h"
#include "renderer/vertex/iris_54.h"
#include "renderer/vertex/iris_55.h"
#include "renderer/vertex/iris_56.h"
#include "renderer/vertex/iris_56_ar.h"

namespace ysm::test {

TEST(IrisVertexTest, SetTangent) {
    gfx::renderer::vertex::Iris54Vertex iris54;
    gfx::renderer::vertex::Iris55Vertex iris55;
    gfx::renderer::vertex::Iris56Vertex iris56;
    gfx::renderer::vertex::Iris56ArVertex iris56_ar;
    iris54.SetIrisTangent(1);
    iris55.SetIrisTangent(2);
    iris56.SetIrisTangent(3);
    iris56_ar.SetIrisTangent(4);
    EXPECT_EQ(iris54.tangent, 1);
    EXPECT_EQ(iris55.tangent, 2);
    EXPECT_EQ(iris56.tangent, 3);
    EXPECT_EQ(iris56_ar.tangent, 4);
}

// The host's 55-byte Iris entity format (YSM GpuVertexLayoutTest.iris54And55):
// vanilla NEW_ENTITY (position 0, colour 12, uv0 16, overlay 24, light 28,
// normal 32 + its pad byte), then iris_Entity 36, mc_midTexCoord 42,
// at_tangent 50 and one ELEMENT_PADDING byte at 54.
TEST(IrisVertexTest, Iris55MatchesHostLayout) {
    using gfx::renderer::vertex::Iris55Vertex;
    EXPECT_EQ(sizeof(Iris55Vertex), 55u);
    EXPECT_EQ(Iris55Vertex::kSize, 55u);
    EXPECT_EQ(offsetof(Iris55Vertex, pos), 0u);
    EXPECT_EQ(offsetof(Iris55Vertex, color), 12u);
    EXPECT_EQ(offsetof(Iris55Vertex, tex_uv), 16u);
    EXPECT_EQ(offsetof(Iris55Vertex, overlay), 24u);
    EXPECT_EQ(offsetof(Iris55Vertex, light), 28u);
    EXPECT_EQ(offsetof(Iris55Vertex, normal), 32u);
    EXPECT_EQ(offsetof(Iris55Vertex, entity_id), 36u);
    EXPECT_EQ(offsetof(Iris55Vertex, mid_tex_uv), 42u);
    EXPECT_EQ(offsetof(Iris55Vertex, tangent), 50u);
    EXPECT_EQ(offsetof(Iris55Vertex, padding_), 54u);
}

// The writer steps 55 bytes a vertex through the host's buffer: every
// vertex's attributes land at its host offsets, and nothing past the quad.
TEST(IrisVertexTest, Iris55WriterUsesHostStride) {
    using gfx::renderer::vertex::Iris55Vertex;
    constexpr size_t kStride = 55;
    constexpr uint8_t kUntouched = 0xA5;
    std::array<uint8_t, kStride * 4 + 8> bytes;
    bytes.fill(kUntouched);
    {
        std::span<Iris55Vertex> vertices{reinterpret_cast<Iris55Vertex*>(bytes.data()), 4};
        gfx::renderer::buffer::IrisVertexWriter<Iris55Vertex, simd::Type::kNone, false> writer{vertices};
        writer.BeginQuad();
        for (uint32_t i = 0; i < 4; ++i) {
            auto& vertex = writer.QuadVertex(i);
            const vec2 uv{0.25f * i, 0.5f};
            const vec2 mid_uv{0.125f, 0.75f * i};
            vertex.SetVertex(1.0f + i, 2.0f, 3.0f, uv);
            vertex.SetColor(0x11223300u + i);
            vertex.SetOverlay(0x000A0000u + i);
            vertex.SetLight(0x00F000F0u + i);
            vertex.SetNormal(0x007F0000u + i);
            vertex.SetIrisEntityId(0x0000'0003'0002'0001ull + i);
            vertex.SetIrisMidUV(mid_uv);
            vertex.SetIrisTangent(0x7F000000u + i);
        }
        writer.EndQuad();
    }
    auto read_u32 = [&](size_t offset) {
        uint32_t value;
        std::memcpy(&value, bytes.data() + offset, sizeof(value));
        return value;
    };
    auto read_f32 = [&](size_t offset) {
        float value;
        std::memcpy(&value, bytes.data() + offset, sizeof(value));
        return value;
    };
    for (uint32_t i = 0; i < 4; ++i) {
        const size_t base = kStride * i;
        EXPECT_FLOAT_EQ(read_f32(base + 0), 1.0f + i);
        EXPECT_FLOAT_EQ(read_f32(base + 8), 3.0f);
        EXPECT_EQ(read_u32(base + 12), 0x11223300u + i);
        EXPECT_FLOAT_EQ(read_f32(base + 16), 0.25f * i);
        EXPECT_FLOAT_EQ(read_f32(base + 20), 0.5f);
        EXPECT_EQ(read_u32(base + 24), 0x000A0000u + i);
        EXPECT_EQ(read_u32(base + 28), 0x00F000F0u + i);
        EXPECT_EQ(read_u32(base + 32), 0x007F0000u + i);
        uint64_t entity = 0;
        std::memcpy(&entity, bytes.data() + base + 36, 6);
        EXPECT_EQ(entity, 0x0000'0003'0002'0001ull + i);
        EXPECT_FLOAT_EQ(read_f32(base + 42), 0.125f);
        EXPECT_FLOAT_EQ(read_f32(base + 46), 0.75f * i);
        EXPECT_EQ(read_u32(base + 50), 0x7F000000u + i);
    }
    for (size_t offset = kStride * 4; offset < bytes.size(); ++offset) {
        EXPECT_EQ(bytes[offset], kUntouched) << "byte " << offset;
    }
}

}  // namespace ysm::test
