#pragma once

#include <cstdint>

#include <cglm/mat4.h>

#include "buffer.h"
#include "color.h"
#include "vertex/kind.h"
#include "model_state.h"

namespace ysm::gfx::renderer {
enum class RenderContext : uint16_t { kLevel, kIrisShadow, kGui };
// kMain emits every partition except mesh outlines, filling
// RenderSchedule::vertex_count vertices; kOutline emits only the opaque
// inverted-hull outline meshlets, filling RenderSchedule::outline_vertex_count;
// kTranslucent emits only the translucent cube and mesh partitions, filling
// RenderSchedule::translucent_vertex_count vertices with the bytes kMain writes
// from translucent_vertex_offset on (same quads, same depth order).
enum class RenderPass : uint8_t { kMain, kOutline, kTranslucent };
enum class RenderResult : uint32_t { kStateInvalid = 0, kSuccess = 1, kOutputRejected = 2 };

struct alignas(64) RenderParameters {
    mat4 model;
    mat4 view;
    mat4 projection;
    mat3 normal;
    RenderContext ctx;
    RenderPass pass = RenderPass::kMain;
    uint32_t light = 0;
    uint32_t overlay = 0;
    Color color;

    uint64_t iris_entity_id = 0;
};

[[nodiscard]] inline uint32_t PassVertexCount(const RenderSchedule& schedule,
                                              RenderPass pass) noexcept {
    switch (pass) {
        case RenderPass::kOutline:
            return schedule.outline_vertex_count;
        case RenderPass::kTranslucent:
            return schedule.translucent_vertex_count;
        case RenderPass::kMain:
            break;
    }
    return schedule.vertex_count;
}

absl::Status Render(BufferView vertex_buffer, VertexKind vertex_kind,
                    const ModelState& model_state,
                    const RenderParameters& parameters, RenderResult& result);

inline absl::Status Render(BufferView vertex_buffer, VertexKind vertex_kind,
                          const ModelState& model_state,
                          const RenderParameters& parameters) {
    RenderResult result;
    return Render(vertex_buffer, vertex_kind, model_state, parameters, result);
}
}  // namespace ysm::gfx::renderer
