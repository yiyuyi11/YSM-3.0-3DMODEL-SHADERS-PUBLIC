#include <bitpack.h>
#include <codec/image/bc7.h>
#include <java/entry.h>
#include <log.h>

namespace ysm::lib::image {
namespace {
YSM_BIT_PACK(PackedBc7Stats, jlong,
             YSM_BIT_FIELD(alpha_failed, uint32_t, 21),
             YSM_BIT_FIELD(alpha_retried, uint32_t, 21),
             YSM_BIT_FIELD(opaque_fixed, uint32_t, 21));

uint32_t Saturate21(uint32_t value) {
    return value < (1u << 21) ? value : (1u << 21) - 1;
}
}  // namespace

YSM_JNI_ENTRY("Lcom/elfmcys/ysm/natives/image/Bc7;nEncode(JJIIIJJI)J",
              (pixels, pixels_size, width, height, levels, dst, dst_size, threads), -1) {
    YSM_ASSERT(pixels != 0 && dst != 0 && pixels_size > 0 && dst_size > 0 && width > 0 && height > 0 &&
                   levels >= 0 && threads > 0,
               absl::InvalidArgumentError("Invalid BC7 encode arguments"sv));
    BufferViewR in{reinterpret_cast<const Byte*>(pixels), static_cast<size_t>(pixels_size)};
    BufferView out{reinterpret_cast<Byte*>(dst), static_cast<size_t>(dst_size)};
    YSM_DECLARE_OR_RETURN(stats, codec::image::Bc7EncodeChain(in, static_cast<uint32_t>(width),
                                                              static_cast<uint32_t>(height),
                                                              static_cast<uint32_t>(levels), out,
                                                              static_cast<uint32_t>(threads)));
    YSM_LOG_DEBUG("Encoded BC7: {}x{}, {} mip levels, {} opaque fixed, {} alpha retried, {} alpha failed", width,
                  height, levels, stats.opaque_fixed, stats.alpha_retried, stats.alpha_failed);
    return PackedBc7Stats::pack(Saturate21(stats.alpha_failed), Saturate21(stats.alpha_retried),
                                Saturate21(stats.opaque_fixed));
}

YSM_JNI_ENTRY("Lcom/elfmcys/ysm/natives/image/Bc7;nEncodeData(JJIIIJJI)J",
              (pixels, pixels_size, width, height, levels, dst, dst_size, threads), -1) {
    YSM_ASSERT(pixels != 0 && dst != 0 && pixels_size > 0 && dst_size > 0 && width > 0 && height > 0 &&
                   levels >= 0 && threads > 0,
               absl::InvalidArgumentError("Invalid BC7 encode arguments"sv));
    BufferViewR in{reinterpret_cast<const Byte*>(pixels), static_cast<size_t>(pixels_size)};
    BufferView out{reinterpret_cast<Byte*>(dst), static_cast<size_t>(dst_size)};
    YSM_DECLARE_OR_RETURN(stats, codec::image::Bc7EncodeChain(in, static_cast<uint32_t>(width),
                                                              static_cast<uint32_t>(height),
                                                              static_cast<uint32_t>(levels), out,
                                                              static_cast<uint32_t>(threads),
                                                              codec::image::Bc7Content::kData));
    YSM_LOG_DEBUG("Encoded BC7 data: {}x{}, {} mip levels", width, height, levels);
    return PackedBc7Stats::pack(Saturate21(stats.alpha_failed), Saturate21(stats.alpha_retried),
                                Saturate21(stats.opaque_fixed));
}

YSM_JNI_ENTRY("Lcom/elfmcys/ysm/natives/image/Bc7;nDecode(JJIIJJ)Z",
              (blocks, blocks_size, width, height, dst, dst_size)) {
    YSM_ASSERT(blocks != 0 && dst != 0 && blocks_size > 0 && dst_size > 0 && width > 0 && height > 0,
               absl::InvalidArgumentError("Invalid BC7 decode arguments"sv));
    return codec::image::Bc7Decode(
        BufferViewR{reinterpret_cast<const Byte*>(blocks), static_cast<size_t>(blocks_size)},
        static_cast<uint32_t>(width), static_cast<uint32_t>(height),
        BufferView{reinterpret_cast<Byte*>(dst), static_cast<size_t>(dst_size)});
}
}  // namespace ysm::lib::image
