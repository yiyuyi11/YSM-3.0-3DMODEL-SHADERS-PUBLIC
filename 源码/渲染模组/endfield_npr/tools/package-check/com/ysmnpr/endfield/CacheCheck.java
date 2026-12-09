package com.ysmnpr.endfield;

import com.elfmcys.ysm.buffer.BorrowedNativeBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.image.Bc7;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Offline test and timing of the per-material map disk cache (NprMapCache) on serialized ModelData blobs or bare
 * package ZIPs, with YSM's native zstd, BLAKE3 and BC7 (env YSM_NATIVE_PATH). Per model and texel format (RGBA8, and
 * BC7 when the natives have the data encoder): build vs cache read times and an exact comparison of the read
 * composite (texels or blocks, layer map, table, sheet) with a fresh build; for BC7 the error of every layer's base
 * level against the RGBA8 composite (max, mean and 99.9th percentile per channel) and the brow mask texels whose side
 * of _HairBrowMaskThreshold changed. With --test on the first model: miss/hit, invalidation (resolution, budget,
 * gloss power, texel format, package bytes), corrupt files (truncated, flipped payload byte, flipped key, garbage,
 * empty), stale temporaries and LRU eviction under the size cap.
 * Usage: CacheCheck <cacheDir> [--test] <modeldata.bin | package.zip>...
 */
public final class CacheCheck {
    private static final int RESOLUTION = 2048;
    private static final long BUDGET = 48L << 20;
    private static final long CAP = 256L << 20;
    private static final NprMapCache.Settings SETTINGS = settings(RESOLUTION, BUDGET, CAP, false);
    private static int failures;

    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
        com.elfmcys.ysm.natives.NativeRuntime.initialize(
            com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.WARN));
        var dir = Path.of(args[0]);
        var test = args[1].equals("--test");
        var first = test ? 2 : 1;
        var bc7 = NprMaps.bc7Encoder();
        System.out.println("BC7 data encoder: " + (bc7 ? "yes" : "no (natives predate it: RGBA8 only)"));
        clear(dir);
        for (var a = first; a < args.length; a++) {
            var bytes = Files.readAllBytes(Path.of(args[a]));
            var zip = args[a].endsWith(".zip") ? bytes
                : ModelPackageData.findGeoEntry(ByteBuffer.wrap(bytes), ModelPackageData.GEO_KEY);
            var p = ModelPackageData.parse(zip);
            var name = Path.of(args[a]).getFileName().toString().replace(".modeldata.bin", "").replace(".zip", "");
            if (test && a == first) {
                test(dir, p, zip, bc7);
            }
            NprMaps.Composite rgba = null;
            for (var compressed : bc7 ? new boolean[] {false, true} : new boolean[] {false}) {
                var s = settings(RESOLUTION, BUDGET, CAP, compressed);
                clear(dir);
                var t0 = System.nanoTime();
                var fresh = NprMapCache.composite(p, s);
                var build = ms(t0);
                t0 = System.nanoTime();
                var missed = NprMapCache.build(p, zip, s, dir, name); // miss: built now, BC7 encoded + stored behind it
                var miss = ms(t0);
                check(name + (compressed ? " BC7" : " RGBA8") + " miss uploads RGBA8 at once",
                    missed.layers == 0 || missed.pixels != null && missed.bc7 == null);
                var upgrade = missed.upgrade;
                missed.upgrade = null;
                var upgraded = upgrade == null ? null : upgrade.join();
                var ready = ms(t0);
                if (compressed && fresh.bc7 != null) {
                    check(name + " BC7 copy behind the miss equals a fresh build", upgraded != null && same(upgraded,
                        fresh, false));
                }
                if (upgraded != null) {
                    upgraded.close();
                }
                missed.close();
                t0 = System.nanoTime();
                var key = NprMapCache.key(zip, s, NprMaps.HAIR_GLOSS_POWER);
                var keyMs = ms(t0);
                var file = NprMapCache.file(dir, key);
                var size = Files.size(file);
                var hits = new double[3];
                for (var i = 0; i < hits.length; i++) {
                    t0 = System.nanoTime();
                    var hit = NprMapCache.build(p, zip, s, dir, name);
                    hits[i] = ms(t0);
                    if (i == 0) {
                        check(name + (compressed ? " BC7" : " RGBA8") + " hit equals a fresh build", same(hit, fresh));
                    }
                    hit.close();
                }
                Arrays.sort(hits);
                var gpu = fresh.layers == 0 ? 0L : compressed
                    ? NprMaps.bc7Offset(fresh.width, fresh.height, fresh.layers, NprMaps.MIP_LEVELS + 1)
                    : NprMaps.arrayBytes(fresh.width, fresh.height, fresh.layers);
                System.out.printf("CACHE %s %s: %d layers %dx%d, gpu %.1f MiB, build=%.0f (BC7 encode %d) "
                    + "miss(until upload)=%.0f miss(BC7 stored)=%.0f hit=%.0f (median of 3; key %.1f) file=%.2fMB "
                    + "zip=%.2fMB%n", name, compressed ? "BC7" : "RGBA8", fresh.layers, fresh.width, fresh.height,
                    gpu / 1048576.0, build, fresh.encodeMillis, miss, ready, hits[1], keyMs, size / 1048576.0,
                    zip.length / 1048576.0);
                if (compressed) {
                    check(name + " BC7 composite is BC7", fresh.layers == 0 || fresh.bc7 != null && fresh.pixels == null);
                    if (rgba != null && fresh.bc7 != null) {
                        quality(name, p, rgba, fresh);
                    }
                    fresh.close();
                } else {
                    rgba = fresh;
                }
            }
            if (rgba != null) {
                rgba.close();
            }
        }
        clear(dir);
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILURES");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static NprMapCache.Settings settings(int resolution, long budget, long cap, boolean bc7) {
        return new NprMapCache.Settings(resolution, budget, cap, bc7);
    }

    /**
     * Base level of every BC7 layer against the RGBA8 composite: per channel max, mean and 99.9th percentile of the
     * absolute error; the brow mask (masks layer blue) texels on the other side of _HairBrowMaskThreshold.
     */
    private static void quality(String name, ModelPackageData.Parsed p, NprMaps.Composite rgba, NprMaps.Composite bc7) {
        var w = rgba.width;
        var h = rgba.height;
        var threshold = -1f;
        for (var m : p.materials().values()) {
            var t = m.params().get("_HairBrowMaskThreshold");
            if (m.maps().containsKey("browMask")) {
                threshold = t != null && t.length > 0 ? t[0] : 0.5f;
            }
        }
        try (var decoded = NativeBuffer.allocate(w * h * 4)) {
            for (var layer = 0; layer < rgba.layers; layer++) {
                var kinds = new StringBuilder();
                for (var k = 0; k < NprMaps.ALIGNED.length; k++) {
                    if (rgba.layerOf[k] == layer) {
                        kinds.append(kinds.length() > 0 ? "+" : "").append(NprMaps.ALIGNED[k]);
                    }
                }
                var levelBytes = (int)Bc7.chainBytes(w, h, 0);
                Bc7.decode(BorrowedNativeBuffer.at(bc7.bc7, bc7.bc7, layer * levelBytes, levelBytes), w, h, decoded);
                var out = decoded.nio().order(ByteOrder.LITTLE_ENDIAN);
                var max = new int[4];
                var sum = new double[4];
                var histogram = new long[4][256];
                var flips = 0;
                var browLayer = rgba.layerOf[5] == layer && threshold >= 0f;
                for (var i = 0; i < w * h; i++) {
                    var s = rgba.pixels.getInt((layer * w * h + i) * 4);
                    var d = out.getInt(i * 4);
                    for (var c = 0; c < 4; c++) {
                        var e = Math.abs((s >>> c * 8 & 0xFF) - (d >>> c * 8 & 0xFF));
                        max[c] = Math.max(max[c], e);
                        sum[c] += e;
                        histogram[c][e]++;
                    }
                    if (browLayer && (s >>> 16 & 0xFF) / 255f < threshold != (d >>> 16 & 0xFF) / 255f < threshold) {
                        flips++;
                    }
                }
                var line = new StringBuilder(String.format("QUALITY %s layer %d (%s):", name, layer, kinds));
                for (var c = 0; c < 4; c++) {
                    var seen = 0L;
                    var p999 = 0;
                    while (p999 < 255 && (seen += histogram[c][p999]) < 0.999 * w * h) {
                        p999++;
                    }
                    line.append(String.format(" %c max %d mean %.2f p99.9 %d", "RGBA".charAt(c), max[c],
                        sum[c] / (w * h), p999));
                }
                if (browLayer) {
                    line.append(String.format("; brow mask texels across %.2f: %d of %d", threshold, flips, w * h));
                }
                System.out.println(line);
            }
        }
    }

    private static void test(Path dir, ModelPackageData.Parsed p, byte[] zip, boolean bc7) throws Exception {
        clear(dir);
        var key = NprMapCache.key(zip, SETTINGS, NprMaps.HAIR_GLOSS_POWER);
        var file = NprMapCache.file(dir, key);
        check("miss on an empty cache", NprMapCache.load(dir, key) == null);
        var c = NprMaps.build(p, RESOLUTION, BUDGET);
        check("layer sides are multiples of the BC7 band", c.width % NprMaps.BAND == 0 && c.height % NprMaps.BAND == 0);
        NprMapCache.store(dir, key, c, CAP);
        check("stored", Files.isRegularFile(file));
        var hit = NprMapCache.load(dir, key);
        check("hit after store", hit != null && same(hit, c));
        if (hit != null) {
            hit.close();
        }
        c.close();
        // invalidation: every input of the key changes it
        var changed = zip.clone();
        changed[changed.length / 2] ^= 1;
        check("other resolution misses", NprMapCache.load(dir, NprMapCache.key(zip,
            settings(1024, BUDGET, CAP, false), NprMaps.HAIR_GLOSS_POWER)) == null);
        check("other budget misses", NprMapCache.load(dir, NprMapCache.key(zip,
            settings(RESOLUTION, 32L << 20, CAP, false), NprMaps.HAIR_GLOSS_POWER)) == null);
        check("other gloss power misses", NprMapCache.load(dir, NprMapCache.key(zip, SETTINGS, 1f)) == null);
        check("BC7 misses the RGBA8 entry", NprMapCache.load(dir, NprMapCache.key(zip,
            settings(RESOLUTION, BUDGET, CAP, true), NprMaps.HAIR_GLOSS_POWER)) == null);
        check("other package misses", NprMapCache.load(dir, NprMapCache.key(changed, SETTINGS,
            NprMaps.HAIR_GLOSS_POWER)) == null);
        check("entry survives other keys' misses", Files.isRegularFile(file));
        // corrupt files: each is detected, deleted and rebuilt by build()
        var good = Files.readAllBytes(file);
        corrupt(dir, p, zip, file, "truncated", Arrays.copyOf(good, good.length - 100));
        corrupt(dir, p, zip, file, "header only", Arrays.copyOf(good, 60));
        var flipped = good.clone();
        flipped[good.length - 50] ^= 0x55;
        corrupt(dir, p, zip, file, "flipped payload byte", flipped);
        var wrongKey = good.clone();
        wrongKey[20] ^= 1;
        corrupt(dir, p, zip, file, "flipped key byte", wrongKey);
        var trailing = Arrays.copyOf(good, good.length + 7);
        corrupt(dir, p, zip, file, "trailing bytes", trailing);
        corrupt(dir, p, zip, file, "empty", new byte[0]);
        var garbage = new byte[good.length];
        new java.util.Random(1).nextBytes(garbage);
        corrupt(dir, p, zip, file, "random bytes", garbage);
        if (bc7) {
            // a BC7 entry: stored blocks read back as they are; a texel format word naming RGBA8 is rejected
            var s = settings(RESOLUTION, BUDGET, CAP, true);
            var bc7Key = NprMapCache.key(zip, s, NprMaps.HAIR_GLOSS_POWER);
            var compressed = NprMapCache.composite(p, s);
            check("BC7 composite has blocks, no texels", compressed.layers == 0
                || compressed.bc7 != null && compressed.pixels == null);
            NprMapCache.store(dir, bc7Key, compressed, CAP);
            var bc7Hit = NprMapCache.load(dir, bc7Key);
            check("BC7 hit after store", bc7Hit != null && same(bc7Hit, compressed));
            if (bc7Hit != null) {
                bc7Hit.close();
            }
            compressed.close();
            var bc7File = NprMapCache.file(dir, bc7Key);
            var stored = Files.readAllBytes(bc7File);
            var format = 8 + 4 + 32 + 12; // magic, format, key, width, height, layers
            stored[format] = 0;
            Files.write(bc7File, stored);
            check("BC7 entry with the texel format changed rejected", NprMapCache.load(dir, bc7Key) == null);
        }
        // stale temporary from a crashed write: removed by the next trim, a fresh one kept
        var stale = dir.resolve("deadbeef.npr-maps.7.tmp");
        var live = dir.resolve("cafe.npr-maps.8.tmp");
        Files.write(stale, new byte[10]);
        Files.write(live, new byte[10]);
        Files.setLastModifiedTime(stale, FileTime.fromMillis(System.currentTimeMillis() - 3_600_000L));
        NprMapCache.trim(dir, CAP, null);
        check("stale temporary removed", !Files.exists(stale));
        check("live temporary kept", Files.exists(live));
        Files.delete(live);
        // LRU eviction: 4 entries (other resolutions) under a cap of ~2.5 entries; a hit protects the oldest
        clear(dir);
        var resolutions = new int[] {2048, 1536, 1024, 768};
        var keys = new byte[resolutions.length][];
        for (var i = 0; i < 3; i++) {
            keys[i] = NprMapCache.key(zip, settings(resolutions[i], BUDGET, CAP, false), NprMaps.HAIR_GLOSS_POWER);
            var built = NprMaps.build(p, resolutions[i], BUDGET);
            NprMapCache.store(dir, keys[i], built, CAP);
            built.close();
            Files.setLastModifiedTime(NprMapCache.file(dir, keys[i]),
                FileTime.fromMillis(System.currentTimeMillis() - (10 - i) * 60_000L));
        }
        var hit0 = NprMapCache.load(dir, keys[0]); // oldest becomes most recent
        check("lru: hit on the oldest", hit0 != null);
        if (hit0 != null) {
            hit0.close();
        }
        keys[3] = NprMapCache.key(zip, settings(resolutions[3], BUDGET, CAP, false), NprMaps.HAIR_GLOSS_POWER);
        var built = NprMaps.build(p, resolutions[3], BUDGET);
        var total = 0L;
        for (var i = 0; i < 3; i++) {
            total += Files.size(NprMapCache.file(dir, keys[i]));
        }
        // cap: room for the new entry and two of the three old ones, so exactly the least recent (keys[1]) goes
        NprMapCache.store(dir, keys[3], built, Long.MAX_VALUE);
        var newSize = Files.size(NprMapCache.file(dir, keys[3]));
        var cap = total + newSize - Files.size(NprMapCache.file(dir, keys[1]));
        NprMapCache.trim(dir, cap, NprMapCache.file(dir, keys[3]));
        built.close();
        check("lru: least recent evicted", !Files.exists(NprMapCache.file(dir, keys[1])));
        check("lru: recently hit kept", Files.exists(NprMapCache.file(dir, keys[0])));
        check("lru: others kept", Files.exists(NprMapCache.file(dir, keys[2]))
            && Files.exists(NprMapCache.file(dir, keys[3])));
        check("lru: within the cap", dirSize(dir) <= cap);
        // store() trims too: a cap of one entry keeps only the newest
        var again = NprMaps.build(p, 512, BUDGET);
        var key512 = NprMapCache.key(zip, settings(512, BUDGET, CAP, false), NprMaps.HAIR_GLOSS_POWER);
        NprMapCache.store(dir, key512, again, 1);
        again.close();
        try (var files = Files.list(dir)) {
            check("cap below one entry keeps just the newest", files.toList().equals(
                java.util.List.of(NprMapCache.file(dir, key512))));
        }
        // cache off: no files
        clear(dir);
        NprMapCache.build(p, zip, settings(RESOLUTION, BUDGET, 0, false), dir, "off").close();
        check("cache off writes nothing", !Files.exists(dir) || dirSize(dir) == 0);
        // a broken map PNG (decoded on the pool): IOException from build, nothing cached, a later good build works
        var files = new java.util.HashMap<>(p.files());
        var broken = p.materials().values().stream().flatMap(m -> m.maps().values().stream()).findFirst().orElseThrow();
        files.put(broken.file(), new byte[] {(byte)0x89, 'P', 'N', 'G', 1, 2, 3});
        var bad = new ModelPackageData.Parsed(p.atlas(), p.faceRect(), p.irisRect(), p.shading(), p.highlightVector(),
            p.matcapColor(), p.matcapNormalScale(), p.overlays(), p.textures(), files, p.materials(), p.sheer(),
            p.sclera(), p.silkStockings(), p.stockingSkin());
        var threw = false;
        try {
            NprMapCache.build(bad, changed, SETTINGS, dir, "broken").close();
        } catch (java.io.IOException expected) {
            threw = expected.getMessage().contains(broken.file());
        }
        check("broken map PNG: IOException naming the file", threw);
        check("broken map PNG: nothing cached", dirSize(dir) == 0);
        NprMaps.build(p, RESOLUTION, BUDGET).close();
        check("good build after a broken one", true);
        System.out.println("tests done");
    }

    private static void corrupt(Path dir, ModelPackageData.Parsed p, byte[] zip, Path file, String what, byte[] bytes)
        throws Exception {
        Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        var key = NprMapCache.key(zip, SETTINGS, NprMaps.HAIR_GLOSS_POWER);
        var loaded = NprMapCache.load(dir, key);
        check("corrupt (" + what + ") rejected", loaded == null);
        if (loaded != null) {
            loaded.close();
        }
        check("corrupt (" + what + ") deleted", !Files.exists(file));
        var rebuilt = NprMapCache.build(p, zip, SETTINGS, dir, "test");
        rebuilt.close();
        var hit = NprMapCache.load(dir, key);
        check("corrupt (" + what + ") rebuilt and readable", hit != null);
        if (hit != null) {
            hit.close();
        }
    }

    private static boolean same(NprMaps.Composite a, NprMaps.Composite b) {
        return same(a, b, true);
    }

    /** sheets false: the tiled sheets are not compared (the BC7 copy behind a miss drops its sheet). */
    private static boolean same(NprMaps.Composite a, NprMaps.Composite b, boolean sheets) {
        if (a.width != b.width || a.height != b.height || a.layers != b.layers || a.count != b.count
            || !Arrays.equals(a.layerOf, b.layerOf) || !Arrays.equals(a.table, b.table)) {
            return false;
        }
        if ((a.pixels == null) != (b.pixels == null) || a.pixels != null && a.pixels.clear().compareTo(b.pixels.clear()) != 0) {
            return false;
        }
        if ((a.bc7 == null) != (b.bc7 == null) || a.bc7 != null && a.bc7.clear().compareTo(b.bc7.clear()) != 0) {
            return false;
        }
        if (!sheets) {
            return true;
        }
        if ((a.sheet == null) != (b.sheet == null)) {
            return false;
        }
        if (a.sheet != null) {
            if (a.sheet.getWidth() != b.sheet.getWidth() || a.sheet.getHeight() != b.sheet.getHeight()) {
                return false;
            }
            for (var y = 0; y < a.sheet.getHeight(); y++) {
                for (var x = 0; x < a.sheet.getWidth(); x++) {
                    if (a.sheet.getPixelRGBA(x, y) != b.sheet.getPixelRGBA(x, y)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        failures += ok ? 0 : 1;
    }

    private static long dirSize(Path dir) throws Exception {
        try (var files = Files.list(dir)) {
            return files.mapToLong(f -> f.toFile().length()).sum();
        }
    }

    private static void clear(Path dir) throws Exception {
        if (Files.exists(dir)) {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).filter(f -> !f.equals(dir)).forEach(f -> f.toFile().delete());
            }
        }
    }

    private static double ms(long t0) {
        return (System.nanoTime() - t0) / 1e6;
    }

    private CacheCheck() {}
}
