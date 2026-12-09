package com.elfmcys.ysm.format.schema.file;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.buffer.UniBufferIO;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.natives.image.Bc7;
import com.elfmcys.ysm.util.ThreadScheduling;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadPolicy;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadRole;
import java.io.IOException;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.jetbrains.annotations.Nullable;

/**
 * A converted model's GPU-ready copy of an image blob: the BC7 blocks of the image and of the mip levels the client
 * uploads, so a client whose GPU samples BC7 uploads them as they are instead of decoding the image and generating
 * mipmaps. The chunk {@code bc7-N} stands beside the image blob {@code blob-N} it copies; only converted caches carry
 * it (exports drop it), and a reader without BC7 ignores it.
 *
 * <p>
 * Payload, zstd-compressed by the container: the magic {@code ybc7}, a version byte (1), the number of mip levels
 * below the base (byte), two zero bytes, width and height (little-endian uint32), then each level's blocks
 * ({@link Bc7}), the base first.
 */
public final class Bc7TextureChunk {
    public static final String PREFIX = "bc7-";
    /** Mip levels below the base the client uploads for a model texture (CustomPBRTextureSet.mipLevels). */
    public static final int MIP_LEVELS = 4;
    /** Container zstd level: BC7 blocks of an atlas halve in size, and the read decompresses in milliseconds. */
    public static final int COMPRESS_LEVEL = 3;
    private static final int HEADER_BYTES = 16;
    private static final int MAGIC = 'y' | 'b' << 8 | 'c' << 16 | '7' << 24;
    private static final int VERSION = 1;
    /** Encoder threads all BC7 encodes share: a quarter of the processors, one to four. */
    static final int ENCODER_THREADS = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 4));

    private Bc7TextureChunk() {}

    public static String name(int blobId) {
        return PREFIX + Integer.toUnsignedLong(blobId);
    }

    /** Mip levels below the base of a model texture of this size: up to {@link #MIP_LEVELS}, never below 1 x 1. */
    public static int mipLevels(int width, int height) {
        return Math.min(MIP_LEVELS, 31 - Integer.numberOfLeadingZeros(Math.max(Math.min(width, height), 1)));
    }

    /**
     * Encodes RGBA8 pixels into a chunk payload on the {@link #ENCODER_THREADS} encoder threads all conversions
     * share. The image is split into bands of {@code 4 << levels} rows, whose mip chains are complete on their own
     * (each mip texel averages texels of one band), so the blocks are those of a whole-image encode. The caller only
     * waits: any number of concurrent conversions runs at most {@link #ENCODER_THREADS} encoder threads.
     *
     * @return the payload, or null when the image does not fit BC7's blocks at every mip level or when BC7 would change
     * its alpha (the image then stays uncompressed)
     */
    public static @Nullable SharedNativeBuffer encode(NativeBuffer rgba, int width, int height) {
        return encode(rgba, width, height, null);
    }

    /**
     * {@link #encode(NativeBuffer, int, int)} for an image whose texels are codes rather than colours: with a check, the
     * base level is decoded again; a block whose texels the check rejects is encoded again as an exact mode 3 block
     * ({@link #exactMode3}) where its texels allow, and the payload is dropped when any block still fails.
     */
    public static @Nullable SharedNativeBuffer encode(NativeBuffer rgba, int width, int height,
        @Nullable TexelCheck check) {
        var levels = mipLevels(width, height);
        if (!Bc7.encodable(width, height, levels)) {
            return null;
        }
        if (rgba.size() != (long)width * height * 4) {
            throw new IllegalArgumentException("Invalid BC7 source size for " + width + "x" + height);
        }
        var payload = SharedNativeBuffer.allocate(Math.toIntExact(HEADER_BYTES + Bc7.chainBytes(width, height, levels)));
        var header = payload.nio().order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(0, MAGIC).put(4, (byte)VERSION).put(5, (byte)levels).putShort(6, (short)0).putInt(8, width)
            .putInt(12, height);
        var chain = payload.slice(HEADER_BYTES, payload.size() - HEADER_BYTES);
        var bandRows = 4 << levels;
        var alphaFailed = new AtomicInteger();
        var bands = new ArrayList<Future<?>>(height / bandRows);
        for (var band = 0; band < height / bandRows; band++) {
            var index = band;
            bands.add(Encoders.POOL.submit(() -> encodeBand(rgba, width, height, levels, index, chain, alphaFailed)));
        }
        awaitAll(bands);
        if (alphaFailed.get() != 0) {
            return null;
        }
        return check == null || keeps(rgba, payload, width, height, check) ? payload : null;
    }

    /**
     * Whether the check accepts every texel of the payload's base level against the source pixels. A block it rejects
     * is replaced by its {@link #exactMode3} block, else its {@link #mode2} block (decoded and checked again) when there
     * is one: bc7enc has no mode 2 or 3, so blocks where three or four codes meet came out approximate (Pelica's and a
     * PMX model's class maps were rejected for 350 and 71 such texels).
     */
    private static boolean keeps(NativeBuffer rgba, SharedNativeBuffer payload, int width, int height,
        TexelCheck check) {
        var bytes = Math.multiplyExact(width * height, 4);
        var level0 = payload.slice(HEADER_BYTES, Math.toIntExact(Bc7.chainBytes(width, height, 0)));
        try (var decoded = NativeBuffer.allocate(bytes); var one = NativeBuffer.allocate(64)) {
            Bc7.decode(level0, width, height, decoded);
            var source = rgba.nio().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            var result = decoded.nio().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            var blocks = level0.nio().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            var texels = new int[16];
            for (var blockY = 0; blockY < height / 4; blockY++) {
                for (var blockX = 0; blockX < width / 4; blockX++) {
                    var kept = true;
                    for (var i = 0; i < 16; i++) {
                        var at = ((blockY * 4 + i / 4) * width + blockX * 4 + i % 4) * 4;
                        texels[i] = source.getInt(at);
                        kept &= check.keeps(texels[i], result.getInt(at));
                    }
                    if (kept) {
                        continue;
                    }
                    var exact = exactMode3(texels);
                    exact = exact != null ? exact : mode2(texels, check);
                    if (exact == null) {
                        return false;
                    }
                    var offset = (blockY * (width / 4) + blockX) * 16;
                    blocks.putLong(offset, exact[0]).putLong(offset + 8, exact[1]);
                    Bc7.decode(level0.slice(offset, 16), 4, 4, one);
                    var again = one.nio().order(ByteOrder.LITTLE_ENDIAN);
                    for (var i = 0; i < 16; i++) {
                        if (!check.keeps(texels[i], again.getInt(i * 4))) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }
    }

    /** BC7's two-subset partitions (bit i set: texel i in subset 1) and the second subset's anchor texel. */
    private static final int[] PARTITIONS = {0xCCCC, 0x8888, 0xEEEE, 0xECC8, 0xC880, 0xFEEC, 0xFEC8, 0xEC80, 0xC800,
        0xFFEC, 0xFE80, 0xE800, 0xFFE8, 0xFF00, 0xFFF0, 0xF000, 0xF710, 0x008E, 0x7100, 0x08CE, 0x008C, 0x7310, 0x3100,
        0x8CCE, 0x088C, 0x3110, 0x6666, 0x366C, 0x17E8, 0x0FF0, 0x718E, 0x399C, 0xAAAA, 0xF0F0, 0x5A5A, 0x33CC, 0x3C3C,
        0x55AA, 0x9696, 0xA55A, 0x73CE, 0x13C8, 0x324C, 0x3BDC, 0x6996, 0xC33C, 0x9966, 0x0660, 0x0272, 0x04E4, 0x4E40,
        0x2720, 0xC936, 0x936C, 0x39C6, 0x639C, 0x9336, 0x9CC6, 0x817E, 0xE718, 0xCCF0, 0x0FCC, 0x7744, 0xEE22};
    private static final int[] ANCHORS = {15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 2, 8, 2, 2,
        8, 8, 15, 2, 8, 2, 2, 8, 8, 2, 2, 15, 15, 6, 8, 2, 8, 15, 15, 2, 8, 2, 2, 2, 15, 15, 6, 6, 2, 6, 8, 15, 15, 2, 2,
        15, 15, 15, 15, 15, 2, 2, 15};
    /** BC7's three-subset partitions (2 bits per texel: its subset) and the anchor texels of subsets 1 and 2. */
    private static final int[] PARTITIONS3 = {0xAA685050, 0x6A5A5040, 0x5A5A4200, 0x5450A0A8, 0xA5A50000, 0xA0A05050,
        0x5555A0A0, 0x5A5A5050, 0xAA550000, 0xAA555500, 0xAAAA5500, 0x90909090, 0x94949494, 0xA4A4A4A4, 0xA9A59450,
        0x2A0A4250, 0xA5945040, 0x0A425054, 0xA5A5A500, 0x55A0A0A0, 0xA8A85454, 0x6A6A4040, 0xA4A45000, 0x1A1A0500,
        0x0050A4A4, 0xAAA59090, 0x14696914, 0x69691400, 0xA08585A0, 0xAA821414, 0x50A4A450, 0x6A5A0200, 0xA9A58000,
        0x5090A0A8, 0xA8A09050, 0x24242424, 0x00AA5500, 0x24924924, 0x24499224, 0x50A50A50, 0x500AA550, 0xAAAA4444,
        0x66660000, 0xA5A0A5A0, 0x50A050A0, 0x69286928, 0x44AAAA44, 0x66666600, 0xAA444444, 0x54A854A8, 0x95809580,
        0x96969600, 0xA85454A8, 0x80959580, 0xAA141414, 0x96960000, 0xAAAA1414, 0xA05050A0, 0xA0A5A5A0, 0x96000000,
        0x40804080, 0xA9A8A9A8, 0xAAAAAA44, 0x2A4A5254};
    private static final int[] ANCHORS3_1 = {3, 3, 15, 15, 8, 3, 15, 15, 8, 8, 6, 6, 6, 5, 3, 3, 3, 3, 8, 15, 3, 3, 6,
        10, 5, 8, 8, 6, 8, 5, 15, 15, 8, 15, 3, 5, 6, 10, 8, 15, 15, 3, 15, 5, 15, 15, 15, 15, 3, 15, 5, 5, 5, 8, 5, 10,
        5, 10, 8, 13, 15, 12, 3, 3};
    private static final int[] ANCHORS3_2 = {15, 8, 8, 3, 15, 15, 3, 8, 15, 15, 15, 15, 15, 15, 15, 8, 15, 8, 15, 3, 15,
        8, 15, 8, 3, 15, 6, 10, 15, 15, 10, 8, 15, 3, 15, 10, 10, 8, 9, 10, 6, 15, 8, 15, 3, 6, 6, 8, 15, 3, 15, 15, 15,
        15, 15, 15, 15, 15, 15, 15, 3, 15, 15, 8};
    private static final int[] WEIGHTS2 = {0, 21, 43, 64};

    /**
     * The 16 opaque texels as a BC7 mode 2 block (three subsets, 5-bit endpoints, 2-bit indices) whose texels the
     * check accepts, or null: for blocks where three codes meet in a layout no two-subset partition separates. Each
     * subset of some partition may hold two colours; per channel the 5-bit endpoints whose interpolations at the
     * colours' indices come nearest, and the first indices the check accepts (an eye's exact blue 5: endpoints 0 and
     * 16 at weight 21). An anchor whose index needs its top bit swaps its subset's endpoints and indices.
     */
    static long @Nullable [] mode2(int[] texels, TexelCheck check) {
        for (var texel : texels) {
            if (texel >>> 24 != 255) {
                return null;
            }
        }
        var colors = new int[6];
        var counts = new int[3];
        var endpoints = new int[6];
        var colorIndex = new int[6];
        var indices = new int[16];
        for (var partition = 0; partition < PARTITIONS3.length; partition++) {
            java.util.Arrays.fill(counts, 0);
            var fits = true;
            for (var i = 0; i < 16 && fits; i++) {
                var subset = PARTITIONS3[partition] >>> i * 2 & 3;
                var known = counts[subset] > 0 && colors[subset * 2] == texels[i]
                    || counts[subset] > 1 && colors[subset * 2 + 1] == texels[i];
                if (!known) {
                    fits = counts[subset] < 2;
                    if (fits) {
                        colors[subset * 2 + counts[subset]++] = texels[i];
                    }
                }
            }
            for (var subset = 0; subset < 3 && fits; subset++) {
                fits = counts[subset] == 0 || solve(colors, counts[subset], check, endpoints, subset, colorIndex);
            }
            if (!fits) {
                continue;
            }
            for (var i = 0; i < 16; i++) {
                var subset = PARTITIONS3[partition] >>> i * 2 & 3;
                indices[i] = colorIndex[subset * 2 + (colors[subset * 2] == texels[i] ? 0 : 1)];
            }
            for (var subset = 0; subset < 3; subset++) {
                var anchor = subset == 0 ? 0 : subset == 1 ? ANCHORS3_1[partition] : ANCHORS3_2[partition];
                if (indices[anchor] >= 2) { // the same values from swapped endpoints and mirrored indices
                    var low = endpoints[subset * 2];
                    endpoints[subset * 2] = endpoints[subset * 2 + 1];
                    endpoints[subset * 2 + 1] = low;
                    for (var i = 0; i < 16; i++) {
                        if ((PARTITIONS3[partition] >>> i * 2 & 3) == subset) {
                            indices[i] = 3 - indices[i];
                        }
                    }
                }
            }
            var block = new long[2];
            put(block, 0, 3, 4); // mode 2: bit 2
            put(block, 3, 6, partition);
            for (var channel = 0; channel < 3; channel++) {
                for (var e = 0; e < 6; e++) {
                    put(block, 9 + channel * 30 + e * 5, 5, endpoints[e] >>> channel * 5 & 31);
                }
            }
            var at = 99;
            for (var i = 0; i < 16; i++) {
                var bits = i == 0 || i == ANCHORS3_1[partition] || i == ANCHORS3_2[partition] ? 1 : 2;
                put(block, at, bits, indices[i]);
                at += bits;
            }
            return block;
        }
        return null;
    }

    /**
     * One subset's one or two colours ({@code colors[subset * 2 ..]}): endpoints (5 bits per channel packed
     * r | g << 5 | b << 10) and an index per colour whose interpolations the check accepts for every colour.
     */
    private static boolean solve(int[] colors, int count, TexelCheck check, int[] endpoints, int subset,
        int[] colorIndex) {
        for (var pair = 0; pair < 16; pair++) {
            var first = pair & 3;
            var second = pair >> 2;
            if (count == 1 ? second != 0 : first == second) {
                continue;
            }
            var low = 0;
            var high = 0;
            var decodedFirst = 0xFF000000;
            var decodedSecond = 0xFF000000;
            for (var channel = 0; channel < 3; channel++) {
                var a = colors[subset * 2] >>> channel * 8 & 0xFF;
                var b = count == 1 ? a : colors[subset * 2 + 1] >>> channel * 8 & 0xFF;
                var best = Integer.MAX_VALUE;
                for (var c0 = 0; c0 < 32 && best != 0; c0++) {
                    for (var c1 = 0; c1 < 32 && best != 0; c1++) {
                        var e0 = c0 << 3 | c0 >> 2;
                        var e1 = c1 << 3 | c1 >> 2;
                        var va = (e0 * (64 - WEIGHTS2[first]) + e1 * WEIGHTS2[first] + 32) >> 6;
                        var vb = (e0 * (64 - WEIGHTS2[second]) + e1 * WEIGHTS2[second] + 32) >> 6;
                        var error = Math.max(Math.abs(va - a), count == 1 ? 0 : Math.abs(vb - b));
                        if (error < best) {
                            best = error;
                            low = low & ~(31 << channel * 5) | c0 << channel * 5;
                            high = high & ~(31 << channel * 5) | c1 << channel * 5;
                            decodedFirst = decodedFirst & ~(0xFF << channel * 8) | va << channel * 8;
                            decodedSecond = decodedSecond & ~(0xFF << channel * 8) | vb << channel * 8;
                        }
                    }
                }
            }
            if (check.keeps(colors[subset * 2], decodedFirst)
                && (count == 1 || check.keeps(colors[subset * 2 + 1], decodedSecond))) {
                endpoints[subset * 2] = low;
                endpoints[subset * 2 + 1] = high;
                colorIndex[subset * 2] = first;
                colorIndex[subset * 2 + 1] = second;
                return true;
            }
        }
        return false;
    }

    /**
     * The 16 opaque texels (packed RGBA, row by row) as a BC7 mode 3 block that decodes to them exactly, or null. Mode
     * 3 has two subsets of a partition, each with two endpoints of 7 bits per channel and a p-bit as the lowest bit, so
     * a colour whose three channels share their lowest bit is an endpoint as it is, and indices 0 and 3 select the
     * endpoints unchanged: a block fits when some partition leaves at most two colours in each subset. Returns the
     * block's low and high 64 bits.
     */
    static long @Nullable [] exactMode3(int[] texels) {
        for (var texel : texels) {
            var parity = texel & 1;
            if (texel >>> 24 != 255 || (texel >>> 8 & 1) != parity || (texel >>> 16 & 1) != parity) {
                return null;
            }
        }
        var endpoints = new int[4];
        var counts = new int[2];
        var indices = new int[16];
        for (var partition = 0; partition < PARTITIONS.length; partition++) {
            counts[0] = 0;
            counts[1] = 0;
            var fits = true;
            for (var i = 0; i < 16 && fits; i++) {
                var subset = PARTITIONS[partition] >>> i & 1;
                var color = texels[i] & 0xFFFFFF;
                if (counts[subset] > 0 && endpoints[subset * 2] == color) {
                    indices[i] = 0;
                } else if (counts[subset] > 1 && endpoints[subset * 2 + 1] == color) {
                    indices[i] = 3;
                } else if (counts[subset] < 2) {
                    endpoints[subset * 2 + counts[subset]] = color;
                    indices[i] = counts[subset]++ == 0 ? 0 : 3;
                } else {
                    fits = false;
                }
            }
            if (!fits) {
                continue;
            }
            for (var subset = 0; subset < 2; subset++) {
                if (counts[subset] == 1) {
                    endpoints[subset * 2 + 1] = endpoints[subset * 2];
                }
                // the anchor texel's index has an implicit zero top bit: swap the endpoints when it selects the second
                var anchor = subset == 0 ? 0 : ANCHORS[partition];
                if (indices[anchor] == 3) {
                    var first = endpoints[subset * 2];
                    endpoints[subset * 2] = endpoints[subset * 2 + 1];
                    endpoints[subset * 2 + 1] = first;
                    for (var i = 0; i < 16; i++) {
                        if ((PARTITIONS[partition] >>> i & 1) == subset) {
                            indices[i] = 3 - indices[i];
                        }
                    }
                }
            }
            var block = new long[2];
            put(block, 0, 4, 8); // mode 3: bit 3
            put(block, 4, 6, partition);
            for (var channel = 0; channel < 3; channel++) {
                for (var e = 0; e < 4; e++) {
                    put(block, 10 + channel * 28 + e * 7, 7, (endpoints[e] >>> channel * 8 & 0xFF) >>> 1);
                }
            }
            for (var e = 0; e < 4; e++) {
                put(block, 94 + e, 1, endpoints[e] & 1);
            }
            var at = 98;
            for (var i = 0; i < 16; i++) {
                var bits = i == 0 || i == ANCHORS[partition] ? 1 : 2;
                put(block, at, bits, indices[i]);
                at += bits;
            }
            return block;
        }
        return null;
    }

    private static void put(long[] block, int at, int count, long value) {
        for (var i = 0; i < count; i++) {
            if ((value >>> i & 1) != 0) {
                block[(at + i) >>> 6] |= 1L << (at + i & 63);
            }
        }
    }

    /** A check of what BC7 made of one texel of the base level, both packed RGBA (red in the low byte). */
    @FunctionalInterface
    public interface TexelCheck {
        boolean keeps(int source, int decoded);
    }

    /** Encodes one band and puts each level's blocks among the image's blocks of that level. */
    private static void encodeBand(NativeBuffer rgba, int width, int height, int levels, int band, NativeBuffer chain,
        AtomicInteger alphaFailed) {
        var bandRows = 4 << levels;
        var pixels = rgba.slice(band * bandRows * width * 4, bandRows * width * 4);
        try (var blocks = NativeBuffer.allocate(Math.toIntExact(Bc7.chainBytes(width, bandRows, levels)))) {
            alphaFailed.addAndGet(Bc7.encode(pixels, width, bandRows, levels, blocks, 1).alphaFailed());
            var source = 0;
            var levelStart = 0;
            for (var level = 0; level <= levels; level++) {
                var rowBytes = (width >> level) / 4 * 16;
                var bytes = rowBytes * ((bandRows >> level) / 4);
                UniBufferIO.copy(blocks, source, chain, levelStart + band * bytes, bytes);
                source += bytes;
                levelStart += rowBytes * ((height >> level) / 4);
            }
        }
    }

    /** Waits for every band, also when interrupted (the bands write into the caller's buffers), then rethrows. */
    private static void awaitAll(List<Future<?>> bands) {
        var interrupted = false;
        RuntimeException failure = null;
        for (var band : bands) {
            while (true) {
                try {
                    band.get();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                } catch (ExecutionException error) {
                    var cause = error.getCause() instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("BC7 band encode failed", error.getCause());
                    if (failure == null) {
                        failure = cause;
                    } else {
                        failure.addSuppressed(cause);
                    }
                    break;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** The encoder threads, started with the first encode. */
    private static final class Encoders {
        private static final ExecutorService POOL = Executors.newFixedThreadPool(ENCODER_THREADS, runnable -> {
            var thread = new Thread(ThreadScheduling.entry(ThreadRole.CATALOG_WORKER, ThreadPolicy.BELOW_NORMAL,
                runnable), "YSM BC7 Encoder");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** The BC7 chunk of an image blob, or null when the container has none. */
    public static @Nullable AssetContainerView.ChunkInfo find(AssetContainerView container, int blobId) {
        var chunk = container.getChunkInfo(name(blobId));
        return chunk == null || chunk.hash() == null ? null : chunk;
    }

    /** Reads the BC7 chunk of one image, which it must match in size and mip levels. */
    public record Source(ChunkDataSource chunks, AssetContainerView.ChunkInfo chunk, int width, int height) {
        public Source {
            Objects.requireNonNull(chunks, "chunks");
            Objects.requireNonNull(chunk, "chunk");
        }

        public Chain read(BooleanSupplier cancelled) throws IOException {
            var payload = chunks.readPayload(cancelled, chunk, BufferType.NATIVE);
            if (!(payload instanceof SharedNativeBuffer data) || data.size() < HEADER_BYTES) {
                throw AssetLoadException.content("Truncated BC7 chunk: " + chunk.type());
            }
            var header = data.nio().order(ByteOrder.LITTLE_ENDIAN);
            var levels = header.get(5) & 0xFF;
            if (header.getInt(0) != MAGIC || header.get(4) != VERSION || header.getInt(8) != width
                || header.getInt(12) != height || levels != mipLevels(width, height)
                || data.size() != HEADER_BYTES + Bc7.chainBytes(width, height, levels)) {
                throw AssetLoadException.content("BC7 chunk does not match its image: " + chunk.type());
            }
            return new Chain(width, height, levels, data);
        }
    }

    /** One image's BC7 blocks with its mip levels, as read. */
    public record Chain(int width, int height, int levels, SharedNativeBuffer payload) {
        /** Address of a level's first block (the payload stays reachable through this chain). */
        public long levelAddress(int level) {
            return payload.ptr() + HEADER_BYTES + (level == 0 ? 0 : Bc7.chainBytes(width, height, level - 1));
        }

        /** Bytes of one level. */
        public int levelBytes(int level) {
            return Math.toIntExact(Bc7.chainBytes(Math.max(1, width >> level), Math.max(1, height >> level), 0));
        }

        /** Video memory of every level once uploaded. */
        public long gpuBytes() {
            return Bc7.chainBytes(width, height, levels);
        }
    }
}
