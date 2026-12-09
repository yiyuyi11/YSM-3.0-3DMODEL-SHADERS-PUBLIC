package com.elfmcys.ysm.model.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversionAdmissionTest {
    private static final long MB = 1L << 20;

    @Test
    void admitsUpToTheConversionLimit() {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        admission.conversionThreads(() -> 2);
        var first = admission.tryAcquireConversion(100 * MB);
        var second = admission.tryAcquireConversion(100 * MB);
        assertNotNull(first);
        assertNotNull(second);
        assertNull(admission.tryAcquireConversion(100 * MB));
        first.close();
        assertNotNull(admission.tryAcquireConversion(100 * MB));
    }

    @Test
    void conversionsShareTheBudget() {
        var admission = new ConversionAdmission(() -> 1000 * MB);
        admission.conversionThreads(() -> 8);
        var first = admission.tryAcquireConversion(400 * MB);
        assertNotNull(admission.tryAcquireConversion(400 * MB));
        assertNull(admission.tryAcquireConversion(400 * MB), "1200 MB reserved would exceed 1000 MB");
        assertNotNull(admission.tryAcquireConversion(200 * MB), "exactly the budget fits");
        assertEquals(1000 * MB, admission.reserved());
        first.close();
        assertEquals(600 * MB, admission.reserved());
        assertNotNull(admission.tryAcquireConversion(400 * MB));
    }

    @Test
    void oneConversionIsAlwaysAdmitted() {
        var admission = new ConversionAdmission(() -> 100 * MB);
        var large = admission.tryAcquireConversion(800 * MB);
        assertNotNull(large, "nothing reserved: admitted whatever its estimate");
        assertNull(admission.tryAcquireConversion(1));
        large.close();
        assertNotNull(admission.tryAcquireConversion(800 * MB));
    }

    @Test
    void theBudgetIsReadAtEveryAdmission() {
        var budget = new AtomicLong(1000 * MB);
        var admission = new ConversionAdmission(budget::get);
        admission.conversionThreads(() -> 8);
        assertNotNull(admission.tryAcquireConversion(500 * MB));
        budget.set(600 * MB);
        assertNull(admission.tryAcquireConversion(500 * MB), "the system's available memory dropped");
        budget.set(1000 * MB);
        assertNotNull(admission.tryAcquireConversion(500 * MB));
    }

    @Test
    void aLimitBelowOneAdmitsOne() {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        admission.conversionThreads(() -> 0);
        assertNotNull(admission.tryAcquireConversion(MB));
        assertNull(admission.tryAcquireConversion(MB));
    }

    @Test
    void pauseAdmitsNoNewConversionButThePreloadScreen() {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        var running = admission.tryAcquireConversion(MB);
        admission.pause(true);
        assertTrue(admission.paused());
        assertNull(admission.tryAcquireConversion(MB));
        var preload = admission.tryAcquirePreload(MB);
        assertNotNull(preload, "the preload screen opens after the world loaded");
        preload.close();
        running.close();
        assertNull(admission.tryAcquireConversion(MB), "paused even with nothing running");
        admission.pause(false);
        assertNotNull(admission.tryAcquireConversion(MB));
        assertNotNull(admission.tryAcquirePreload(MB));
    }

    @Test
    void preloadsShareTheBudgetButNotTheConversionLimit() {
        var admission = new ConversionAdmission(() -> 1000 * MB);
        admission.conversionThreads(() -> 1);
        assertNotNull(admission.tryAcquireConversion(500 * MB));
        assertNotNull(admission.tryAcquirePreload(256 * MB));
        assertNull(admission.tryAcquirePreload(256 * MB), "1012 MB reserved would exceed 1000 MB");
        assertNotNull(admission.tryAcquirePreload(64 * MB));
        assertEquals(820 * MB, admission.reserved());
    }

    @Test
    void reservedPreloadsDelayAConversionUntilReleased() {
        var admission = new ConversionAdmission(() -> 600 * MB);
        var preload = admission.tryAcquirePreload(256 * MB);
        assertNotNull(preload);
        assertNull(admission.tryAcquireConversion(500 * MB));
        preload.close();
        assertNotNull(admission.tryAcquireConversion(500 * MB));
    }

    @Test
    void aWaitingConversionWakesWhenMemoryIsReleased() throws Exception {
        var admission = new ConversionAdmission(() -> 1000 * MB);
        var running = admission.tryAcquireConversion(800 * MB);
        var waiting = CompletableFuture.supplyAsync(() -> acquire(admission, 400 * MB));
        awaitWaiting(admission, 1);
        assertNull(admission.tryAcquirePreload(MB), "no preload starts ahead of a waiting conversion");
        assertFalse(waiting.isDone());
        running.close();
        var permit = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(400 * MB, permit.bytes());
        assertEquals(0, admission.waiting());
        assertEquals(400 * MB, admission.reserved());
    }

    @Test
    void aWaitingConversionWakesWhenResumed() throws Exception {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        admission.pause(true);
        var waiting = CompletableFuture.supplyAsync(() -> acquire(admission, MB));
        awaitWaiting(admission, 1);
        assertFalse(waiting.isDone());
        admission.pause(false);
        assertNotNull(waiting.get(10, TimeUnit.SECONDS));
    }

    @Test
    void anInterruptedWaitReservesNothing() throws Exception {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        admission.pause(true);
        var failure = new CompletableFuture<Throwable>();
        var thread = new Thread(() -> {
            try {
                admission.acquireConversion(MB);
                failure.complete(null);
            } catch (Throwable thrown) {
                failure.complete(thrown);
            }
        });
        thread.start();
        awaitWaiting(admission, 1);
        thread.interrupt();
        assertTrue(failure.get(10, TimeUnit.SECONDS) instanceof InterruptedException);
        assertEquals(0, admission.waiting());
        assertEquals(0, admission.reserved());
    }

    @Test
    void releasingTwiceReleasesOnce() {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        var first = admission.tryAcquireConversion(100 * MB);
        admission.tryAcquireConversion(50 * MB);
        first.close();
        first.close();
        assertEquals(50 * MB, admission.reserved());
    }

    @Test
    void negativeReservationsAreRejected() {
        var admission = new ConversionAdmission(() -> Long.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> admission.tryAcquireConversion(-1));
        assertEquals(0, admission.reserved());
    }

    @Test
    void estimatesGrowWithSourcesAndPixelsUpToOneAtlas() {
        var small = new ConversionEstimate(4 * MB, 1024 * 1024).bytes();
        var larger = new ConversionEstimate(24 * MB, 1024 * 1024).bytes();
        var atlas = new ConversionEstimate(24 * MB, ConversionEstimate.ATLAS_PIXELS).bytes();
        assertTrue(small < larger && larger < atlas);
        assertEquals(atlas, new ConversionEstimate(24 * MB, 8 * ConversionEstimate.ATLAS_PIXELS).bytes());
        assertTrue(ConversionEstimate.unknown().bytes() >= atlas);
    }

    @Test
    void measuresFilesAndImageHeaders(@TempDir Path folder) throws Exception {
        Files.write(folder.resolve("model.pmx"), new byte[1000]);
        Files.createDirectories(folder.resolve("tex"));
        Files.write(folder.resolve("tex/a.png"), png(2048, 1024));
        Files.write(folder.resolve("tex/b.bmp"), bmp(256, -128));
        Files.write(folder.resolve("tex/c.jpg"), jpeg(640, 480));
        Files.write(folder.resolve("tex/d.tga"), tga(64, 32));
        Files.write(folder.resolve("tex/e.png"), new byte[10]);
        var estimate = ConversionEstimate.measure(folder);
        var bytes = 1000 + png(2048, 1024).length + bmp(256, -128).length + jpeg(640, 480).length + tga(64, 32).length
            + 10;
        assertEquals(bytes, estimate.sourceBytes());
        assertEquals(2048 * 1024 + 256 * 128 + 640 * 480 + 64 * 32 + 10, estimate.texturePixels(),
            "an unreadable header counts its bytes");
    }

    @Test
    void embeddedTexturesCountTheirBytes(@TempDir Path folder) throws Exception {
        Files.write(folder.resolve("model.vrm"), new byte[5000]);
        var estimate = ConversionEstimate.measure(folder);
        assertEquals(5000, estimate.sourceBytes());
        assertEquals(5000, estimate.texturePixels());
        assertEquals(ConversionEstimate.unknown(), ConversionEstimate.measure(folder.resolve("missing")));
    }

    private static ConversionAdmission.Permit acquire(ConversionAdmission admission, long bytes) {
        try {
            return admission.acquireConversion(bytes);
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private static void awaitWaiting(ConversionAdmission admission, int count) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (admission.waiting() != count) {
            assertTrue(System.nanoTime() < deadline, "no conversion started waiting");
            Thread.sleep(5);
        }
    }

    private static byte[] png(int width, int height) {
        var data = ByteBuffer.allocate(33).order(ByteOrder.BIG_ENDIAN);
        data.putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(width).putInt(height);
        return data.array();
    }

    private static byte[] bmp(int width, int height) {
        var data = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN);
        data.put(0, (byte)'B').put(1, (byte)'M').putInt(18, width).putInt(22, height);
        return data.array();
    }

    private static byte[] jpeg(int width, int height) {
        var data = ByteBuffer.allocate(2 + 18 + 19).order(ByteOrder.BIG_ENDIAN);
        data.putShort((short)0xFFD8);
        data.putShort((short)0xFFE0).putShort((short)16).put(new byte[14]);
        data.putShort((short)0xFFC0).putShort((short)17).put((byte)8).putShort((short)height).putShort((short)width);
        return data.array();
    }

    private static byte[] tga(int width, int height) {
        var data = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN);
        data.putShort(12, (short)width).putShort(14, (short)height);
        return data.array();
    }
}
