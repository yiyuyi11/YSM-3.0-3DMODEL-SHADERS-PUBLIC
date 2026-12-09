#include "codec/image/bc7.h"

#include <algorithm>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <system_error>
#include <thread>
#include <utility>
#include <vector>

#include "codec/image/bc7enc/bc7decomp.h"
#include "codec/image/bc7enc/bc7enc.h"

namespace ysm::codec::image {
namespace {
constexpr size_t kBlockBytes = 16;

void InitializeEncoder() {
    static const bool kInitialized = [] {
        bc7enc_compress_block_init();
        return true;
    }();
    (void)kInitialized;
}

void SetBits(uint8_t* block, uint32_t start, uint32_t count, uint32_t value) {
    for (uint32_t i = 0; i < count; i++) {
        const uint32_t bit = start + i;
        const auto mask = static_cast<uint8_t>(1u << (bit & 7));
        if ((value >> i) & 1) {
            block[bit >> 3] |= mask;
        } else {
            block[bit >> 3] &= static_cast<uint8_t>(~mask);
        }
    }
}

// Mode 6 keeps alpha in its endpoints (7 bits and a p-bit each); bc7enc picks an opaque block's p-bits for its colour
// alone, and a p-bit of 0 decodes alpha 254. Sets both alpha endpoints to 127 and both p-bits to 1: alpha 255, each
// colour endpoint up by 1 at most.
bool ForceMode6Opaque(uint8_t* block) {
    if ((block[0] & 0x7f) != 0x40) {
        return false;
    }
    SetBits(block, 49, 16, 0xffff);
    return true;
}

// Mode 5 (rotation 0) keeps alpha apart: 8-bit endpoints at bits 50 and 58 and a 2-bit index per texel from bit 97,
// the first texel's top bit implied 0. Sets the endpoints to the block's lowest and highest alpha and each index to the
// nearest of the four values, so 0 and 255 come out exactly.
bool ForceMode5Alpha(uint8_t* block, const color_rgba* source) {
    if ((block[0] & 0x3f) != 0x20 || (block[0] >> 6) != 0) {
        return false;
    }
    int low = 255;
    int high = 0;
    for (int i = 0; i < 16; i++) {
        low = std::min<int>(low, source[i].m_c[3]);
        high = std::max<int>(high, source[i].m_c[3]);
    }
    const int values[4] = {low, (low * 43 + high * 21 + 32) >> 6, (low * 21 + high * 43 + 32) >> 6, high};
    uint32_t selectors[16];
    for (int i = 0; i < 16; i++) {
        uint32_t best = 0;
        for (uint32_t s = 1; s < 4; s++) {
            if (std::abs(values[s] - source[i].m_c[3]) < std::abs(values[best] - source[i].m_c[3])) {
                best = s;
            }
        }
        selectors[i] = best;
    }
    if (selectors[0] & 2) {
        std::swap(low, high);
        for (auto& selector : selectors) {
            selector = 3 - selector;
        }
    }
    SetBits(block, 50, 8, static_cast<uint32_t>(low));
    SetBits(block, 58, 8, static_cast<uint32_t>(high));
    SetBits(block, 97, 1, selectors[0]);
    for (uint32_t i = 1; i < 16; i++) {
        SetBits(block, 98 + (i - 1) * 2, 2, selectors[i]);
    }
    return true;
}

// The rounded mean of each 2 x 2 texel quad of `source` (even sides).
std::vector<Byte> HalveLevel(const Byte* source, uint32_t width, uint32_t height) {
    const uint32_t out_width = width / 2;
    const uint32_t out_height = height / 2;
    std::vector<Byte> result(static_cast<size_t>(out_width) * out_height * 4);
    for (uint32_t y = 0; y < out_height; y++) {
        const Byte* row0 = source + static_cast<size_t>(2 * y) * width * 4;
        const Byte* row1 = row0 + static_cast<size_t>(width) * 4;
        Byte* out = result.data() + static_cast<size_t>(y) * out_width * 4;
        for (uint32_t x = 0; x < out_width; x++) {
            for (uint32_t c = 0; c < 4; c++) {
                const uint32_t sum = row0[x * 8 + c] + row0[x * 8 + 4 + c] + row1[x * 8 + c] + row1[x * 8 + 4 + c];
                out[x * 4 + c] = static_cast<Byte>((sum + 2) >> 2);
            }
        }
    }
    return result;
}

struct LevelJob {
    const Byte* rgba;
    uint32_t width;
    uint32_t height;
    bool exact;  // level 0: every alpha exact; mip levels: 0 and 255 exact
    uint8_t* blocks;
};

struct Counters {
    std::atomic<uint32_t> opaque_fixed{0};
    std::atomic<uint32_t> alpha_retried{0};
    std::atomic<uint32_t> alpha_failed{0};
};

bool AlphaKept(const color_rgba* source, const color_rgba* decoded, bool exact) {
    for (int i = 0; i < 16; i++) {
        const int a = source[i].m_c[3];
        const int d = decoded[i].m_c[3];
        if (exact ? a != d : ((a == 255 || a == 0) && a != d)) {
            return false;
        }
    }
    return true;
}

// Data content: the block as it is, bc7enc's best mode, nothing checked or retried.
void EncodeDataBlock(const LevelJob& level, uint32_t block_x, uint32_t block_y,
                     const bc7enc_compress_block_params& params) {
    color_rgba source[16];
    for (uint32_t i = 0; i < 16; i++) {
        std::memcpy(source[i].m_c,
                    level.rgba + ((static_cast<size_t>(block_y) * 4 + i / 4) * level.width + block_x * 4 + i % 4) * 4,
                    4);
    }
    bc7enc_compress_block(level.blocks + (static_cast<size_t>(block_y) * (level.width / 4) + block_x) * kBlockBytes,
                          source, &params);
}

void EncodeBlock(const LevelJob& level, uint32_t block_x, uint32_t block_y,
                 const bc7enc_compress_block_params& params, const bc7enc_compress_block_params& alpha_params,
                 Counters& counters) {
    color_rgba source[16];
    color_rgba input[16];
    color_rgba decoded[16];
    uint32_t sum[3] = {0, 0, 0};
    uint32_t covered = 0;
    uint32_t opaque = 0;
    for (uint32_t i = 0; i < 16; i++) {
        const Byte* texel =
            level.rgba + ((static_cast<size_t>(block_y) * 4 + i / 4) * level.width + block_x * 4 + i % 4) * 4;
        std::memcpy(source[i].m_c, texel, 4);
        opaque += texel[3] == 255;
        if (texel[3] != 0) {
            for (uint32_t c = 0; c < 3; c++) {
                sum[c] += texel[c];
            }
            covered++;
        }
    }
    for (uint32_t i = 0; i < 16; i++) {
        input[i] = source[i];
        if (source[i].m_c[3] == 0 && covered != 0) {
            for (uint32_t c = 0; c < 3; c++) {
                input[i].m_c[c] = static_cast<uint8_t>((sum[c] + covered / 2) / covered);
            }
        }
    }
    uint8_t* block = level.blocks + (static_cast<size_t>(block_y) * (level.width / 4) + block_x) * kBlockBytes;
    bc7enc_compress_block(block, input, &params);
    bc7decomp::unpack_bc7(block, reinterpret_cast<bc7decomp::color_rgba*>(decoded));
    if (AlphaKept(source, decoded, level.exact)) {
        return;
    }
    if (opaque == 16) {
        // bc7enc encodes an opaque block in mode 1 (no alpha) or mode 6.
        if (ForceMode6Opaque(block)) {
            counters.opaque_fixed.fetch_add(1, std::memory_order_relaxed);
            bc7decomp::unpack_bc7(block, reinterpret_cast<bc7decomp::color_rgba*>(decoded));
        }
    } else {
        counters.alpha_retried.fetch_add(1, std::memory_order_relaxed);
        bc7enc_compress_block(block, input, &alpha_params);
        ForceMode5Alpha(block, source);
        bc7decomp::unpack_bc7(block, reinterpret_cast<bc7decomp::color_rgba*>(decoded));
    }
    if (!AlphaKept(source, decoded, level.exact)) {
        counters.alpha_failed.fetch_add(1, std::memory_order_relaxed);
    }
}
}  // namespace

size_t Bc7ChainSize(uint32_t width, uint32_t height, uint32_t levels) {
    size_t size = 0;
    for (uint32_t level = 0; level <= levels && level < 32; level++) {
        const size_t blocks_x = (std::max(1u, width >> level) + 3) / 4;
        const size_t blocks_y = (std::max(1u, height >> level) + 3) / 4;
        size += blocks_x * blocks_y * kBlockBytes;
    }
    return size;
}

absl::StatusOr<Bc7EncodeStats> Bc7EncodeChain(BufferViewR rgba, uint32_t width, uint32_t height, uint32_t levels,
                                              BufferView dst, uint32_t threads, Bc7Content content) {
    YSM_ASSERT(levels < 16 && width > 0 && height > 0 && width % (4u << levels) == 0 &&
                   height % (4u << levels) == 0,
               absl::InvalidArgumentError("BC7 needs sides that are multiples of 4 << levels"sv));
    YSM_ASSERT(rgba.size() == static_cast<size_t>(width) * height * 4,
               absl::InvalidArgumentError("Invalid BC7 source size"sv));
    YSM_ASSERT(dst.size() == Bc7ChainSize(width, height, levels),
               absl::InvalidArgumentError("Invalid BC7 output size"sv));
    InitializeEncoder();

    std::vector<std::vector<Byte>> mips;
    mips.reserve(levels);
    std::vector<LevelJob> jobs;
    jobs.reserve(levels + 1);
    jobs.push_back({rgba.data(), width, height, true, dst.data()});
    size_t offset = Bc7ChainSize(width, height, 0);
    for (uint32_t level = 1; level <= levels; level++) {
        const LevelJob above = jobs.back();
        mips.push_back(HalveLevel(above.rgba, above.width, above.height));
        const uint32_t level_width = above.width / 2;
        const uint32_t level_height = above.height / 2;
        jobs.push_back({mips.back().data(), level_width, level_height, false, dst.data() + offset});
        offset += static_cast<size_t>(level_width / 4) * (level_height / 4) * kBlockBytes;
    }

    // Linear RGBA weights: the error is measured on the stored values, which is how the textures are sampled.
    bc7enc_compress_block_params params;
    bc7enc_compress_block_params_init(&params);
    bc7enc_compress_block_params_init_linear_weights(&params);
    auto alpha_params = params;
    alpha_params.m_mode_mask = 1u << 5;

    // Work items are rows of blocks, level after level.
    std::vector<std::pair<uint32_t, uint32_t>> rows;
    for (uint32_t level = 0; level < jobs.size(); level++) {
        for (uint32_t row = 0; row < jobs[level].height / 4; row++) {
            rows.emplace_back(level, row);
        }
    }
    Counters counters;
    std::atomic<size_t> next{0};
    auto work = [&] {
        for (;;) {
            const size_t index = next.fetch_add(1, std::memory_order_relaxed);
            if (index >= rows.size()) {
                return;
            }
            const auto& job = jobs[rows[index].first];
            for (uint32_t column = 0; column < job.width / 4; column++) {
                if (content == Bc7Content::kData) {
                    EncodeDataBlock(job, column, rows[index].second, params);
                } else {
                    EncodeBlock(job, column, rows[index].second, params, alpha_params, counters);
                }
            }
        }
    };
    const uint32_t workers = std::clamp(threads, 1u, 64u);
    std::vector<std::thread> pool;
    pool.reserve(workers - 1);
    try {
        for (uint32_t i = 1; i < workers; i++) {
            pool.emplace_back(work);
        }
    } catch (const std::system_error&) {
        // Fewer workers: those started and this thread take every row.
    }
    work();
    for (auto& thread : pool) {
        thread.join();
    }
    return Bc7EncodeStats{counters.opaque_fixed.load(), counters.alpha_retried.load(),
                          counters.alpha_failed.load()};
}

absl::Status Bc7Decode(BufferViewR blocks, uint32_t width, uint32_t height, BufferView dst) {
    YSM_ASSERT(width > 0 && height > 0 && width % 4 == 0 && height % 4 == 0,
               absl::InvalidArgumentError("BC7 sides must be multiples of 4"sv));
    YSM_ASSERT(blocks.size() == Bc7ChainSize(width, height, 0) &&
                   dst.size() == static_cast<size_t>(width) * height * 4,
               absl::InvalidArgumentError("Invalid BC7 decode buffers"sv));
    bc7decomp::color_rgba texels[16];
    for (uint32_t y = 0; y < height / 4; y++) {
        for (uint32_t x = 0; x < width / 4; x++) {
            bc7decomp::unpack_bc7(blocks.data() + (static_cast<size_t>(y) * (width / 4) + x) * kBlockBytes, texels);
            for (uint32_t i = 0; i < 16; i++) {
                std::memcpy(dst.data() + ((static_cast<size_t>(y) * 4 + i / 4) * width + x * 4 + i % 4) * 4,
                            &texels[i], 4);
            }
        }
    }
    return OkStatus();
}
}  // namespace ysm::codec::image
