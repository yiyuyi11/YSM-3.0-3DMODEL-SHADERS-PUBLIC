package com.elfmcys.ysm.natives.image;

import com.elfmcys.ysm.buffer.NativeBuffer;
import java.lang.ref.Reference;

/**
 * BC7 (BPTC) blocks of an RGBA8 image and its mip levels, which GPUs sample as they are: 16 bytes per 4 x 4 texels, a
 * level's blocks row by row from the top, levels from the base down.
 */
public final class Bc7 {
    private Bc7() {}

    /** Bytes of levels 0 to {@code levels} of a BC7 texture of this size. */
    public static long chainBytes(int width, int height, int levels) {
        var bytes = 0L;
        for (var level = 0; level <= levels; level++) {
            bytes += (long)((Math.max(1, width >> level) + 3) / 4) * ((Math.max(1, height >> level) + 3) / 4) * 16L;
        }
        return bytes;
    }

    /** Whether {@link #encode} takes an image of this size with {@code levels} mip levels. */
    public static boolean encodable(int width, int height, int levels) {
        var multiple = 4 << levels;
        return levels >= 0 && levels < 16 && width > 0 && height > 0 && width % multiple == 0
            && height % multiple == 0;
    }

    /**
     * Encodes RGBA8 pixels and {@code levels} mip levels, each the rounded mean of 2 x 2 texels of the level above (what
     * glGenerateMipmap makes of the texture), into {@code destination} ({@link #chainBytes} long). The colour of a fully
     * transparent texel is free. Alpha is checked block by block: exact at level 0, and 0 and 255 kept exactly at the
     * mip levels.
     *
     * @return the outcome; {@link Result#alphaFailed} blocks above zero mean the chain must not stand in for the image
     * @throws IllegalArgumentException when the native encoder rejects the arguments
     */
    public static Result encode(NativeBuffer pixels, int width, int height, int levels, NativeBuffer destination,
        int threads) {
        if (!encodable(width, height, levels) || pixels.size() != (long)width * height * 4
            || destination.size() != chainBytes(width, height, levels)) {
            throw new IllegalArgumentException("Invalid BC7 encode buffers for " + width + "x" + height);
        }
        final long packed;
        try {
            packed = nEncode(pixels.ptr(), pixels.size(), width, height, levels, destination.ptr(), destination.size(),
                Math.max(1, threads));
        } finally {
            Reference.reachabilityFence(pixels);
            Reference.reachabilityFence(destination);
        }
        if (packed < 0) {
            throw new IllegalArgumentException("BC7 encode failed for " + width + "x" + height);
        }
        return new Result((int)(packed >>> 42 & 0x1FFFFF), (int)(packed >>> 21 & 0x1FFFFF), (int)(packed & 0x1FFFFF));
    }

    /**
     * Encodes RGBA8 pixels and {@code levels} mip levels as {@link #encode} does (same sizes, same 2 x 2 rounded-mean
     * mip levels), for maps whose four channels shaders read as numbers (material properties, normals, masks): every
     * channel of every texel as it is, the best of the encoder's modes by linear RGBA error, with no free colour under
     * alpha 0 and no alpha check. Natives older than this method throw {@link UnsatisfiedLinkError}.
     *
     * @throws IllegalArgumentException when the native encoder rejects the arguments
     */
    public static void encodeData(NativeBuffer pixels, int width, int height, int levels, NativeBuffer destination,
        int threads) {
        if (!encodable(width, height, levels) || pixels.size() != (long)width * height * 4
            || destination.size() != chainBytes(width, height, levels)) {
            throw new IllegalArgumentException("Invalid BC7 encode buffers for " + width + "x" + height);
        }
        final long packed;
        try {
            packed = nEncodeData(pixels.ptr(), pixels.size(), width, height, levels, destination.ptr(),
                destination.size(), Math.max(1, threads));
        } finally {
            Reference.reachabilityFence(pixels);
            Reference.reachabilityFence(destination);
        }
        if (packed < 0) {
            throw new IllegalArgumentException("BC7 encode failed for " + width + "x" + height);
        }
    }

    /** Decodes one level of BC7 blocks into RGBA8 pixels (sides multiples of 4). */
    public static void decode(NativeBuffer blocks, int width, int height, NativeBuffer destination) {
        final boolean decoded;
        try {
            decoded = nDecode(blocks.ptr(), blocks.size(), width, height, destination.ptr(), destination.size());
        } finally {
            Reference.reachabilityFence(blocks);
            Reference.reachabilityFence(destination);
        }
        if (!decoded) {
            throw new IllegalArgumentException("BC7 decode failed for " + width + "x" + height);
        }
    }

    /**
     * @param opaqueFixed opaque blocks whose alpha was raised from 254 to 255
     * @param alphaRetried blocks encoded again so their alpha passes the check
     * @param alphaFailed blocks whose alpha still fails it
     */
    public record Result(int opaqueFixed, int alphaRetried, int alphaFailed) {
    }

    private static native long nEncode(long pixels, long pixelsSize, int width, int height, int levels, long destination,
        long destinationSize, int threads);

    private static native long nEncodeData(long pixels, long pixelsSize, int width, int height, int levels,
        long destination, long destinationSize, int threads);

    private static native boolean nDecode(long blocks, long blocksSize, int width, int height, long destination,
        long destinationSize);
}
