#pragma once

#include <cstddef>
#include <cstdint>

#include "buffer.h"
#include "err.h"

namespace ysm::codec::image {
// BC7 (BPTC) blocks of an RGBA8 image and its mip levels, for GPUs that sample them as they are: 16 bytes per 4 x 4
// texels, a level's blocks row by row from the top, levels from the base down.

struct Bc7EncodeStats {
    // Opaque mode 6 blocks whose alpha p-bits were set to 1 (alpha 255 instead of 254).
    uint32_t opaque_fixed = 0;
    // Blocks encoded again in mode 5 because their alpha missed the check.
    uint32_t alpha_retried = 0;
    // Blocks whose alpha still misses the check; the chain is then unfit to stand in for the image.
    uint32_t alpha_failed = 0;
};

// What the texels of an image are, which decides what the encoder may change about them.
enum class Bc7Content {
    // Colour with coverage alpha (model atlases, class maps): the colour of a fully transparent texel is free, and
    // alpha is checked block by block (see Bc7EncodeChain).
    kColor,
    // Values in all four channels that shaders read as numbers (material property, normal and mask maps): every
    // channel of every texel is encoded as it is, the best of bc7enc's modes by linear RGBA error, with no free colour
    // and no alpha check or retry (an alpha check would push continuous alpha into mode 5 and spoil the colour).
    kData,
};

// Bytes of levels 0 to `levels` of a BC7 texture of this size.
size_t Bc7ChainSize(uint32_t width, uint32_t height, uint32_t levels);

// Encodes `rgba` and `levels` mip levels, each the rounded mean of 2 x 2 texels of the level above (what
// glGenerateMipmap makes of a power-of-two RGBA8 texture), into `dst` (Bc7ChainSize bytes). Both sides must be
// multiples of 4 << levels. `threads` workers. Colour content (the default): the colour of a fully transparent texel is
// free: it is encoded as the mean colour of its block's other texels. Alpha is checked block by block against the
// source: exact at level 0, and 0 and 255 exactly kept at the mip levels (the 4 x 4 dither coverage and an opaque
// block's mean stay exact). Data content: as Bc7Content::kData says; the stats are then all zero.
absl::StatusOr<Bc7EncodeStats> Bc7EncodeChain(BufferViewR rgba, uint32_t width, uint32_t height, uint32_t levels,
                                              BufferView dst, uint32_t threads,
                                              Bc7Content content = Bc7Content::kColor);

// Decodes one level of BC7 blocks into RGBA8 (both sides multiples of 4).
absl::Status Bc7Decode(BufferViewR blocks, uint32_t width, uint32_t height, BufferView dst);
}  // namespace ysm::codec::image
