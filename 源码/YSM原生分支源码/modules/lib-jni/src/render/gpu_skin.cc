#include <bit>
#include <cstdint>
#include <cstring>
#include <span>

#include <absl/status/statusor.h>
#include <java/array.h>
#include <java/entry.h>
#include <java/opaque_ptr.h>
#include <gfx/bake/baked_model.h>
#include <gfx/renderer/gpu_skin.h>
#include <gfx/renderer/model_state.h>

#include "err.h"

// GPU skinning export (YSM natives.render.GpuSkinExport). The int arrays carry
// gpu::StaticHeader (26 ints) and gpu::FrameHeader (10 ints) verbatim.
namespace ysm::lib::render {
namespace {
namespace gpu = gfx::renderer::gpu;

template <typename Header>
absl::Status StoreHeader(JNIEnv_* env, jintArray array, const Header& header) {
    constexpr auto kInts = static_cast<jint>(sizeof(Header) / sizeof(jint));
    YSM_DECLARE_OR_RETURN(
        destination, java::CriticalIntArray<false>::Get(env, array, 0, kInts));
    std::memcpy(destination.data(), &header, sizeof(Header));
    return OkStatus();
}

template <typename Header>
absl::StatusOr<Header> LoadHeader(JNIEnv_* env, jintArray array) {
    constexpr auto kInts = static_cast<jint>(sizeof(Header) / sizeof(jint));
    YSM_DECLARE_OR_RETURN(
        source, java::CriticalIntArray<false>::Get(env, array, 0, kInts));
    Header header;
    std::memcpy(&header, source.data(), sizeof(Header));
    return header;
}

absl::StatusOr<std::span<std::byte>> Destination(jlong address, jlong capacity) {
    YSM_ASSERT(address != 0 && capacity >= 0,
               absl::InvalidArgumentError("GPU skin destination is null."));
    return std::span(reinterpret_cast<std::byte*>(static_cast<uintptr_t>(address)),
                     static_cast<size_t>(capacity));
}
}  // namespace

YSM_JNI_ENTRY(
    "Lcom/elfmcys/ysm/natives/render/GpuSkinExport;nStaticLayout(J[I)Z",
    (baked_model_ptr, header_array)) {
    YSM_DECLARE_OR_RETURN(
        model, java::CastOpaquePtr<gfx::bake::BakedModel>(baked_model_ptr));
    YSM_DECLARE_OR_RETURN(header, gpu::StaticLayout(*model));
    return StoreHeader(env, header_array, header);
}

YSM_JNI_ENTRY(
    "Lcom/elfmcys/ysm/natives/render/GpuSkinExport;nStaticWrite(J[IJJ)Z",
    (baked_model_ptr, header_array, address, capacity)) {
    YSM_DECLARE_OR_RETURN(
        model, java::CastOpaquePtr<gfx::bake::BakedModel>(baked_model_ptr));
    YSM_DECLARE_OR_RETURN(header,
                          LoadHeader<gpu::StaticHeader>(env, header_array));
    YSM_DECLARE_OR_RETURN(destination, Destination(address, capacity));
    return gpu::WriteStatic(*model, header, destination);
}

YSM_JNI_ENTRY(
    "Lcom/elfmcys/ysm/natives/render/GpuSkinExport;nFrameLayout(J[I)Z",
    (model_state_ptr, header_array)) {
    YSM_DECLARE_OR_RETURN(
        state, java::CastOpaquePtr<gfx::renderer::ModelState>(model_state_ptr));
    YSM_DECLARE_OR_RETURN(header, gpu::FrameLayout(*state));
    return StoreHeader(env, header_array, header);
}

YSM_JNI_ENTRY(
    "Lcom/elfmcys/ysm/natives/render/GpuSkinExport;nFrameWrite(JII[IJJ)Z",
    (model_state_ptr, light, color, header_array, address, capacity)) {
    YSM_DECLARE_OR_RETURN(
        state, java::CastOpaquePtr<gfx::renderer::ModelState>(model_state_ptr));
    YSM_DECLARE_OR_RETURN(header,
                          LoadHeader<gpu::FrameHeader>(env, header_array));
    YSM_DECLARE_OR_RETURN(destination, Destination(address, capacity));
    return gpu::WriteFrame(*state, static_cast<uint32_t>(light),
                           std::bit_cast<gfx::renderer::Color>(static_cast<uint32_t>(color)),
                           header, destination);
}
}  // namespace ysm::lib::render
