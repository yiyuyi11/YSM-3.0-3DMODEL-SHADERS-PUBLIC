package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.image.Image;
import com.mojang.blaze3d.platform.NativeImage;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecodedImageCacheTest {
    private final AtomicLong budget = new AtomicLong(250);
    private final FakeCodec codec = new FakeCodec();
    private final DecodedImageCache cache = new DecodedImageCache(budget::get, codec);

    @Test
    void aHitDecompressesTheCachedPixelsIntoANewImage() {
        var identity = identity(1);
        assertNull(cache.get(identity));
        try (var pixels = image(0xFF112233)) {
            assertTrue(cache.put(identity, pixels));
        }
        try (var restored = cache.get(identity)) {
            assertNotNull(restored);
            assertEquals(0xFF112233, restored.getPixelRGBA(0, 0));
        }
        assertEquals(new DecodedImageCache.Stats(1, 100, 250, 1, 1, 0), cache.stats());
        assertTrue(cache.contains(identity));
        assertTrue(cache.enabled());
    }

    @Test
    void leastRecentlyUsedEntriesGoFirstOnceTheCompressedBytesExceedTheBudget() {
        put(1);
        put(2);
        cache.get(identity(1)).close();
        put(3);
        assertTrue(cache.contains(identity(1)));
        assertFalse(cache.contains(identity(2)));
        assertTrue(cache.contains(identity(3)));
        assertTrue(codec.stored.get(identity(2).hash()).closed);
        assertFalse(codec.stored.get(identity(1).hash()).closed);
        var stats = cache.stats();
        assertEquals(2, stats.entries());
        assertEquals(200, stats.bytes());
        assertEquals(1, stats.evictions());
    }

    @Test
    void anImageLargerThanTheWholeBudgetIsNotKept() {
        codec.size = 300;
        try (var pixels = image(1)) {
            assertFalse(cache.put(identity(1), pixels));
        }
        assertFalse(cache.contains(identity(1)));
        assertTrue(codec.stored.get(identity(1).hash()).closed);
        assertEquals(0, cache.stats().bytes());
    }

    @Test
    void aZeroBudgetTurnsTheCacheOff() {
        budget.set(0);
        try (var pixels = image(1)) {
            assertFalse(cache.put(identity(1), pixels));
        }
        assertFalse(cache.enabled());
        assertFalse(cache.isFull());
        assertNull(cache.get(identity(1)));
        assertTrue(codec.stored.isEmpty());
    }

    @Test
    void trimDropsEntriesBeyondAShrunkBudget() {
        put(1);
        put(2);
        budget.set(150);
        cache.trim();
        assertFalse(cache.contains(identity(1)));
        assertTrue(cache.contains(identity(2)));
        assertEquals(100, cache.stats().bytes());
    }

    @Test
    void fullOnceTheLargestEntryNoLongerFits() {
        put(1);
        assertFalse(cache.isFull());
        put(2);
        assertTrue(cache.isFull());
    }

    @Test
    void anEvictedEntryStaysAllocatedUntilItsReaderIsDone() throws Exception {
        put(1);
        codec.entered = new CountDownLatch(1);
        codec.proceed = new CountDownLatch(1);
        var reader = Executors.newSingleThreadExecutor();
        try {
            var reading = reader.submit(() -> cache.get(identity(1)));
            assertTrue(codec.entered.await(10, TimeUnit.SECONDS));
            codec.entered = null;
            codec.proceed = null;
            put(2);
            put(3);
            assertFalse(cache.contains(identity(1)));
            var first = codec.stored.get(identity(1).hash());
            assertFalse(first.closed, "evicted while read");
            readerProceed();
            try (var restored = reading.get(10, TimeUnit.SECONDS)) {
                assertEquals(1, restored.getPixelRGBA(0, 0));
            }
            assertTrue(first.closed);
        } finally {
            reader.shutdownNow();
        }
    }

    private CountDownLatch pendingProceed;

    private void readerProceed() {
        pendingProceed.countDown();
    }

    private void put(int marker) {
        try (var pixels = image(marker)) {
            assertTrue(cache.put(identity(marker), pixels));
        }
    }

    private static NativeImage image(int pixel) {
        var image = new NativeImage(NativeImage.Format.RGBA, 1, 1, false);
        image.setPixelRGBA(0, 0, pixel);
        return image;
    }

    private static TextureIdentity identity(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return new TextureIdentity(new Hash256(bytes), Image.Format.PNG, 1, 1);
    }

    /** Keeps the one pixel and reports a chosen compressed size; can hold a reader inside decompress. */
    private final class FakeCodec implements DecodedImageCache.Codec {
        private final Map<Hash256, Stored> stored = new HashMap<>();
        private long size = 100;
        private volatile CountDownLatch entered;
        private volatile CountDownLatch proceed;

        @Override
        public BufferStorage compress(NativeImage pixels) {
            var pixel = pixels.getPixelRGBA(0, 0);
            var result = new Stored((int)size, pixel);
            var bytes = new byte[Hash256.SIZE];
            bytes[0] = (byte)pixel;
            stored.put(new Hash256(bytes), result);
            return result;
        }

        @Override
        public void decompress(BufferStorage data, NativeImage destination) {
            var waiting = proceed;
            if (entered != null) {
                pendingProceed = waiting;
                entered.countDown();
                try {
                    assertTrue(waiting.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
            }
            var value = (Stored)data;
            assertFalse(value.closed, "read after free");
            destination.setPixelRGBA(0, 0, value.pixel);
        }
    }

    private static final class Stored implements BufferStorage {
        private final ByteBuffer data;
        private final int pixel;
        private volatile boolean closed;

        private Stored(int size, int pixel) {
            data = ByteBuffer.allocate(size);
            this.pixel = pixel;
        }

        @Override
        public ByteBuffer nio() {
            return data.duplicate();
        }

        @Override
        public BufferType type() {
            return BufferType.ARRAY;
        }

        @Override
        public int size() {
            return data.capacity();
        }

        @Override
        public UniBuffer slice(int offset, int size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
