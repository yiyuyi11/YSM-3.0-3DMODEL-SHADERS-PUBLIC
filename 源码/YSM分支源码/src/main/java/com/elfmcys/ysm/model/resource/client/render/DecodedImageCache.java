package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.mixin.client.NativeImageAccessor;
import com.elfmcys.ysm.natives.Zstd;
import com.mojang.blaze3d.platform.NativeImage;
import java.lang.ref.Reference;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.LongSupplier;
import net.minecraftforge.common.ForgeConfigSpec;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * L2 of model textures: decoded RGBA pixels kept zstd-compressed in native memory (the converter's own compressor),
 * keyed by the image's content identity, so loading a model again (or a preloaded one) decompresses instead of
 * decoding. Least recently used entries go first once the compressed bytes exceed ModelCpuCacheMB; zero turns the cache
 * off. No GL work.
 *
 * <p>
 * Execution: thread-safe. Compression and decompression run outside the monitor; an entry being read stays allocated
 * until its last reader is done, even when it is evicted meanwhile.
 */
public final class DecodedImageCache {
    private static final long MIB = 1024L * 1024L;
    /** The codec reaches image memory through the client mixin accessor; without it (tools, tests) the cache is off. */
    private static final boolean ACCESSIBLE = NativeImageAccessor.class.isAssignableFrom(NativeImage.class);
    private static final DecodedImageCache PRODUCTION = new DecodedImageCache(
        () -> ACCESSIBLE ? configuredMegabytes(ClientConfig.MODEL_CPU_CACHE_MB) * MIB : 0, ZstdCodec.INSTANCE);

    private final LongSupplier budget;
    private final Codec codec;
    private final LinkedHashMap<TextureIdentity, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;
    private long largest;
    private long hits;
    private long misses;
    private long evictions;

    DecodedImageCache(LongSupplier budget, Codec codec) {
        this.budget = Objects.requireNonNull(budget, "budget");
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    public static DecodedImageCache production() {
        return PRODUCTION;
    }

    /** Whether the cache takes entries at all (ModelCpuCacheMB above zero). */
    public boolean enabled() {
        return budget.getAsLong() > 0;
    }

    /**
     * Decompresses the cached pixels of the image into a new image the caller owns.
     *
     * @return the pixels, or null on a miss (counted)
     */
    @Nullable
    NativeImage get(TextureIdentity identity) {
        final Entry entry;
        synchronized (this) {
            entry = entries.get(identity);
            if (entry == null) {
                misses++;
                return null;
            }
            hits++;
            entry.readers++;
            entry.prefetched = false;
        }
        try {
            var image = new NativeImage(NativeImage.Format.RGBA, identity.width(), identity.height(), false);
            try {
                codec.decompress(entry.data, image);
                return image;
            } catch (RuntimeException | Error failure) {
                image.close();
                throw failure;
            }
        } finally {
            BufferStorage freed = null;
            synchronized (this) {
                if (--entry.readers == 0 && entry.evicted) {
                    freed = entry.data;
                }
            }
            if (freed != null) {
                freed.close();
            }
        }
    }

    synchronized boolean contains(TextureIdentity identity) {
        return entries.containsKey(identity);
    }

    /**
     * Compresses and keeps a copy of the decoded pixels, then drops entries beyond the budget: prefetched ones nobody
     * has read yet first, then the least recently used. The caller keeps the image. Does nothing when disabled, when the
     * image is cached already, or when it alone exceeds the budget.
     *
     * @return whether the image is cached now
     */
    boolean put(TextureIdentity identity, NativeImage pixels) {
        return put(identity, pixels, false);
    }

    /** {@link #put} for the background preloader: the entry is evicted before any read one until it is read. */
    boolean putPrefetched(TextureIdentity identity, NativeImage pixels) {
        return put(identity, pixels, true);
    }

    private boolean put(TextureIdentity identity, NativeImage pixels, boolean prefetched) {
        if (pixels.getWidth() != identity.width() || pixels.getHeight() != identity.height()
            || identity.rgbaBytes() > UniBuffer.MAX_SIZE) {
            return false;
        }
        var limit = budget.getAsLong();
        if (limit <= 0 || contains(identity)) {
            return limit > 0;
        }
        var data = codec.compress(pixels);
        BufferStorage rejected = data;
        try {
            synchronized (this) {
                if (entries.containsKey(identity)) {
                    return true;
                }
                if (data.size() > limit) {
                    return false;
                }
                entries.put(identity, new Entry(data, prefetched));
                rejected = null;
                bytes += data.size();
                largest = Math.max(largest, data.size());
                trimLocked(limit);
                return entries.containsKey(identity);
            }
        } finally {
            if (rejected != null) {
                rejected.close();
            }
        }
    }

    /**
     * Whether another texture of the largest size seen would not fit without dropping an entry; with the cache off it is
     * never full.
     */
    public synchronized boolean isFull() {
        var limit = budget.getAsLong();
        return limit > 0 && bytes + largest > limit;
    }

    /** Drops least recently used entries beyond the current budget (it can shrink at run time). */
    public synchronized void trim() {
        trimLocked(Math.max(0, budget.getAsLong()));
    }

    public synchronized Stats stats() {
        return new Stats(entries.size(), bytes, budget.getAsLong(), hits, misses, evictions);
    }

    private void trimLocked(long limit) {
        // prefetched entries no load has read yet go first, then the least recently used
        for (var pass = 0; pass < 2 && bytes > limit; pass++) {
            var iterator = entries.values().iterator();
            while (bytes > limit && iterator.hasNext()) {
                var eldest = iterator.next();
                if (pass == 0 && !eldest.prefetched) {
                    continue;
                }
                iterator.remove();
                bytes -= eldest.data.size();
                evictions++;
                eldest.evicted = true;
                if (eldest.readers == 0) {
                    eldest.data.close();
                }
            }
        }
    }

    private static long configuredMegabytes(@Nullable ForgeConfigSpec.IntValue value) {
        if (value == null) {
            return 0;
        }
        try {
            return value.get();
        } catch (IllegalStateException unloaded) {
            // Before the client config is loaded (tools, tests) the cache stays off.
            return 0;
        }
    }

    /** Entries, their compressed bytes, the budget, and lookups that hit or missed since start. */
    public record Stats(int entries, long bytes, long budget, long hits, long misses, long evictions) {
    }

    /** Turns decoded RGBA pixels into owned compressed storage and back. */
    interface Codec {
        BufferStorage compress(NativeImage pixels);

        /** Fills {@code destination}, of the stored image's size, from {@code stored}. */
        void decompress(BufferStorage stored, NativeImage destination);
    }

    private static final class Entry {
        private final BufferStorage data;
        private int readers;
        private boolean evicted;
        /** Put by the background preloader and not read since. */
        private boolean prefetched;

        private Entry(BufferStorage data, boolean prefetched) {
            this.data = data;
            this.prefetched = prefetched;
        }
    }

    /** Native zstd at its fastest level: the cache trades a little ratio for compressing on the load path. */
    static final class ZstdCodec implements Codec {
        static final ZstdCodec INSTANCE = new ZstdCodec(1);
        private final int level;

        ZstdCodec(int level) {
            this.level = level;
        }

        @Override
        public BufferStorage compress(NativeImage pixels) {
            var accessor = (NativeImageAccessor)(Object)pixels;
            try {
                var source = NativeBuffer.borrow(MemoryUtil.memByteBuffer(accessor.ysm$pixels(), size(accessor)));
                return Zstd.compressAndHash(source, null, BufferType.NATIVE, level);
            } finally {
                Reference.reachabilityFence(pixels);
            }
        }

        @Override
        public void decompress(BufferStorage stored, NativeImage destination) {
            var accessor = (NativeImageAccessor)(Object)destination;
            var size = size(accessor);
            try (var pixels = Zstd.decompressAndValidate(stored, size, null, BufferType.NATIVE)) {
                MemoryUtil.memCopy(((NativeBuffer)pixels).ptr(), accessor.ysm$pixels(), size);
            } finally {
                Reference.reachabilityFence(stored);
                Reference.reachabilityFence(destination);
            }
        }

        private static int size(NativeImageAccessor image) {
            return Math.toIntExact(image.ysm$size());
        }
    }
}
