package com.ysmnpr.endfield;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.client.texture.GpuTextureFormats;
import com.elfmcys.ysm.natives.Blake3;
import com.elfmcys.ysm.natives.Zstd;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Disk cache of {@link NprMaps#build} results, so a model loaded again skips the map PNG decodes, the compositing and
 * the BC7 encode. One file per key ({@link #key}: the package ZIP's BLAKE3 hash, the layer resolution and budget, the
 * hair gloss power, BC7 or RGBA8, {@link NprMaps#COMPOSITOR_VERSION} and the file {@link #FORMAT}, SHA-256 over them),
 * named by the key in hex: a header (dimensions, layer map, texel format, material table, the per-entry rain disable
 * values) and the layers (RGBA8 texels, or BC7 blocks with their mip levels) and tiled sheet as two zstd frames (YSM's
 * native zstd, each with its content hash, checked on read). A file that is short, mismatched or fails its hash is
 * deleted and the composite rebuilt. Files are written to a temporary name and moved into place, so a crash leaves no
 * partial entry. The directory is trimmed to a size cap, least recently used first (a hit refreshes the file's
 * modification time). Any thread; one writer per key at a time (the package loader and the encoder each run one job
 * at a time, and a key is encoded once per miss).
 *
 * <p>
 * A first load (a miss) with BC7 layers does not wait for the encode: the RGBA8 composite is uploaded at once, and the
 * encoder thread makes its BC7 copy, writes the cache entry and hands the copy to the maps, which put it in place of
 * the RGBA8 array on the render thread ({@link NprMaps#takeUpgrade}).
 */
final class NprMapCache {
    private static final byte[] MAGIC = "EFNPRMAP".getBytes(StandardCharsets.US_ASCII);
    /** 2: texel format word, BC7 layers, BLAKE3 package hash in the key. */
    private static final int FORMAT = 2;
    private static final int RGBA8 = 0;
    private static final int BC7 = 1;
    private static final String SUFFIX = ".npr-maps";
    private static final String TEMP = ".tmp";
    private static final int ZSTD_LEVEL = 3;
    private static final int HASH = 32;
    /** The BC7 encodes behind first loads, one at a time at the package loader's priority (bands on NprMaps' pool). */
    private static final ExecutorService ENCODER = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "endfield_npr map encoder");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private NprMapCache() {}

    /**
     * The build settings of the per-material maps, read on the render thread (NprConfig is not thread-safe):
     * {@code bc7} when the layers are to be BC7 (mapBc7, a GPU that samples BPTC and YSM's data encoder).
     */
    record Settings(int resolution, long budget, long capBytes, boolean bc7) {
        static Settings current() {
            return new Settings(Math.max(16, (int)NprConfig.f("mapResolution")),
                (long)(Math.max(1f, NprConfig.f("mapBudgetMB")) * (1 << 20)),
                (long)(Math.max(0f, NprConfig.f("mapCacheMB")) * (1 << 20)),
                NprConfig.bool("mapBc7") && GpuTextureFormats.bc7() && NprMaps.bc7Encoder());
        }
    }

    /**
     * The per-material maps through the cache in {@code dir} ({@code capBytes} <= 0: no cache): a hit as stored, a miss
     * built now; a miss with BC7 layers comes as RGBA8 with its BC7 copy encoded behind it
     * ({@link NprMaps.Composite#upgrade}). {@code label} names the model in the log lines that report where the
     * composite came from and how long it took.
     */
    static NprMaps.Composite build(ModelPackageData.Parsed p, byte[] packageZip, Settings s, Path dir, String label)
        throws IOException {
        var t0 = System.nanoTime();
        var cache = s.capBytes() > 0;
        var key = cache ? key(packageZip, s, NprMaps.HAIR_GLOSS_POWER) : null;
        if (cache) {
            var cached = load(dir, key);
            if (cached != null) {
                EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} read from the map cache in {} ms, {}",
                    label, (System.nanoTime() - t0) / 1_000_000, describe(cached));
                return cached;
            }
        }
        var c = NprMaps.build(p, s.resolution(), s.budget());
        var built = System.nanoTime();
        if (s.bc7() && c.layers > 0 && c.pixels != null) {
            try {
                c.upgrade = encodeLater(c.copy(), cache ? dir : null, key, s.capBytes(), label);
            } catch (RuntimeException failure) {
                c.close();
                throw failure;
            }
            EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} built in {} ms, {}; BC7 encoded behind them{}",
                label, (built - t0) / 1_000_000, describe(c), cache ? "" : " (map cache off)");
            return c;
        }
        if (!cache) {
            EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} built in {} ms, {} (map cache off)", label,
                (built - t0) / 1_000_000, describe(c));
            return c;
        }
        store(dir, key, c, s.capBytes());
        EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} built in {} ms, {}, cached in {} ms", label,
            (built - t0) / 1_000_000, describe(c), (System.nanoTime() - built) / 1_000_000);
        return c;
    }

    /**
     * The BC7 encode of a composite's copy on the encoder thread, then its cache entry (dir null: no cache); the copy,
     * BC7 now and without its sheet, for {@link NprMaps#takeUpgrade}, or null when it stayed RGBA8.
     */
    private static CompletableFuture<NprMaps.Composite> encodeLater(NprMaps.Composite copy, @Nullable Path dir,
        byte @Nullable [] key, long capBytes, String label) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var t0 = System.nanoTime();
                var encoded = NprMaps.compress(copy);
                copy.encodeMillis = (System.nanoTime() - t0) / 1_000_000;
                var stored = System.nanoTime();
                if (dir != null) {
                    store(dir, key, copy, capBytes);
                }
                EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} {}{}", label, describe(copy),
                    dir != null ? ", cached in " + (System.nanoTime() - stored) / 1_000_000 + " ms" : "");
                if (!encoded) {
                    copy.close();
                    return null;
                }
                if (copy.sheet != null) {
                    copy.sheet.close(); // the swap takes the layers only
                    copy.sheet = null;
                }
                return copy;
            } catch (RuntimeException failure) {
                copy.close();
                EndfieldNpr.LOG.warn("Endfield NPR: BC7 encode of the per-material maps of {} failed ({}); they stay "
                    + "RGBA8", label, failure.toString());
                throw failure;
            }
        }, ENCODER);
    }

    /** {@link NprMaps#build}, its layers then as BC7 when the settings say so ({@link NprMaps#compress}). */
    static NprMaps.Composite composite(ModelPackageData.Parsed p, Settings s) throws IOException {
        var c = NprMaps.build(p, s.resolution(), s.budget());
        if (s.bc7()) {
            try {
                var t0 = System.nanoTime();
                if (NprMaps.compress(c)) {
                    c.encodeMillis = (System.nanoTime() - t0) / 1_000_000;
                }
            } catch (RuntimeException failure) {
                c.close();
                throw failure;
            }
        }
        return c;
    }

    /** Layers, size, format and video memory of a composite, for the log. */
    private static String describe(NprMaps.Composite c) {
        if (c.layers == 0) {
            return "no layers";
        }
        var bytes = c.bc7 != null ? NprMaps.bc7Offset(c.width, c.height, c.layers, NprMaps.MIP_LEVELS + 1)
            : NprMaps.arrayBytes(c.width, c.height, c.layers);
        return String.format(java.util.Locale.ROOT, "%d layers %dx%d %s%s, %.1f MiB on the GPU", c.layers, c.width,
            c.height, c.bc7 != null ? "BC7" : "RGBA8", c.encodeMillis > 0 ? " (encoded in " + c.encodeMillis + " ms)"
                : "", bytes / 1048576.0);
    }

    /**
     * Read-ahead (ModelPackages, packagePreload): makes sure the cache holds this package's composite, without keeping
     * it. A file that is there is only touched (it is checked when the package is read); a missing one is built, stored
     * and freed. Nothing without a cache ({@code capBytes} <= 0).
     */
    static void warm(ModelPackageData.Parsed p, byte[] packageZip, Settings s, Path dir, String label)
        throws IOException {
        if (s.capBytes() <= 0) {
            return;
        }
        var t0 = System.nanoTime();
        var key = key(packageZip, s, NprMaps.HAIR_GLOSS_POWER);
        var file = file(dir, key);
        if (Files.isRegularFile(file)) {
            touch(file);
            return;
        }
        var c = composite(p, s);
        try {
            var built = System.nanoTime();
            store(dir, key, c, s.capBytes());
            EndfieldNpr.LOG.info("Endfield NPR: per-material maps of {} built in {} ms, {}, cached in {} ms "
                + "(read-ahead)", label, (built - t0) / 1_000_000, describe(c), (System.nanoTime() - built) / 1_000_000);
        } finally {
            c.close();
        }
    }

    /** The cache directory: {@code .ysm/endfield_npr/cache} in the game directory, beside YSM's own caches. */
    static Path directory() {
        return net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get().resolve(".ysm").resolve(EndfieldNpr.MOD_ID)
            .resolve("cache");
    }

    /**
     * Cache key of a package's composite under these build settings. The package is hashed with YSM's native BLAKE3
     * (a few ms for a model's ZIP; SHA-256 in Java took tens of ms of every cache hit), the settings beside it.
     */
    static byte[] key(byte[] packageZip, Settings s, float hairGlossPower) {
        var digest = sha256();
        digest.update(Blake3.computeHash(ArrayBuffer.borrow(packageZip)));
        var settings = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).putInt(NprMaps.COMPOSITOR_VERSION)
            .putInt(FORMAT).putInt(s.resolution()).putLong(s.budget()).putFloat(hairGlossPower)
            .putInt(s.bc7() ? BC7 : RGBA8);
        digest.update(settings.array());
        return digest.digest();
    }

    static Path file(Path dir, byte[] key) {
        return dir.resolve(HexFormat.of().formatHex(key) + SUFFIX);
    }

    /** The cached composite, or null (missing, or unreadable: then deleted). */
    @Nullable
    static NprMaps.Composite load(Path dir, byte[] key) {
        var file = file(dir, key);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException missing) {
            return null;
        } catch (IOException failure) {
            EndfieldNpr.LOG.warn("Endfield NPR: map cache {} unreadable ({}); rebuilding", file.getFileName(), failure);
            return null;
        }
        NprMaps.Composite c = null;
        try {
            var in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            var magic = new byte[MAGIC.length];
            var stored = new byte[HASH];
            in.get(magic);
            var format = in.getInt();
            in.get(stored);
            if (!Arrays.equals(magic, MAGIC) || format != FORMAT || !Arrays.equals(stored, key)) {
                throw new IOException("header or key mismatch");
            }
            var width = in.getInt();
            var height = in.getInt();
            var layers = in.getInt();
            var texels = in.getInt();
            if (width <= 0 || height <= 0 || layers < 0 || layers > NprMaps.ALIGNED.length
                || texels != RGBA8 && texels != BC7
                || texels == BC7 && (width % NprMaps.BAND != 0 || height % NprMaps.BAND != 0)) {
                throw new IOException("bad dimensions");
            }
            c = new NprMaps.Composite(width, height);
            c.layers = layers;
            for (var k = 0; k < c.layerOf.length; k++) {
                c.layerOf[k] = in.getInt();
                if (c.layerOf[k] < -1 || c.layerOf[k] >= layers) {
                    throw new IOException("bad layer index");
                }
            }
            c.count = in.getInt();
            if (c.count < 0 || c.count > NprMaps.MAX_MATERIALS) {
                throw new IOException("bad material count");
            }
            in.asFloatBuffer().get(c.table, 0, c.count * 32);
            in.position(in.position() + c.count * 32 * 4);
            in.asFloatBuffer().get(c.rain, 0, c.count); // NprMaps.COMPOSITOR_VERSION 3
            in.position(in.position() + c.count * 4);
            var sheetW = in.getInt();
            var sheetH = in.getInt();
            var layerBytes = texels == BC7 ? NprMaps.bc7Offset(width, height, layers, NprMaps.MIP_LEVELS + 1)
                : (long)layers * width * height * 4;
            var pixels = section(in, layerBytes);
            var sheet = section(in, (long)sheetW * sheetH * 4);
            if (in.hasRemaining()) {
                throw new IOException("trailing bytes");
            }
            if (pixels != null) {
                var copy = MemoryUtil.memAlloc(pixels.size()).order(ByteOrder.LITTLE_ENDIAN);
                if (texels == BC7) {
                    c.bc7 = copy;
                } else {
                    c.pixels = copy;
                }
                try (pixels) {
                    MemoryUtil.memCopy(pixels.nio(), copy);
                }
            }
            if (sheet != null) {
                try (sheet) {
                    c.sheet = new NativeImage(sheetW, sheetH, false);
                    var sheetTexels = sheet.nio().order(ByteOrder.LITTLE_ENDIAN);
                    for (var y = 0; y < sheetH; y++) {
                        for (var x = 0; x < sheetW; x++) {
                            c.sheet.setPixelRGBA(x, y, sheetTexels.getInt((y * sheetW + x) * 4));
                        }
                    }
                }
            }
            touch(file);
            return c;
        } catch (IOException | RuntimeException failure) {
            if (c != null) {
                c.close();
            }
            EndfieldNpr.LOG.warn("Endfield NPR: map cache {} is corrupt ({}); deleted, rebuilding", file.getFileName(),
                failure.toString());
            delete(file);
            return null;
        }
    }

    /** One zstd section: raw size, stored size, content hash, frame; null for an empty one. */
    @Nullable
    private static com.elfmcys.ysm.buffer.BufferStorage section(ByteBuffer in, long expected) throws IOException {
        var raw = in.getInt();
        var stored = in.getInt();
        var hash = new byte[HASH];
        in.get(hash);
        if (raw != expected || stored < 0 || stored > in.remaining()) {
            throw new IOException("bad section size");
        }
        if (raw == 0) {
            return null;
        }
        var frame = in.slice(in.position(), stored);
        in.position(in.position() + stored);
        // validates the content hash; throws on a damaged frame
        return Zstd.decompressAndValidate(UniBuffer.borrow(frame), raw, hash, BufferType.NATIVE);
    }

    /** Writes a composite (before upload frees it) and trims the directory to {@code capBytes}. */
    static void store(Path dir, byte[] key, NprMaps.Composite c, long capBytes) {
        var file = file(dir, key);
        var temp = dir.resolve(file.getFileName() + "." + Thread.currentThread().getId() + TEMP);
        try {
            Files.createDirectories(dir);
            var pixelsHash = new byte[HASH];
            var sheetHash = new byte[HASH];
            ByteBuffer sheetTexels = null;
            var layerData = c.bc7 != null ? c.bc7 : c.pixels;
            try (var pixels = compress(layerData, pixelsHash)) {
                if (c.sheet != null) {
                    sheetTexels = MemoryUtil.memAlloc(c.sheet.getWidth() * c.sheet.getHeight() * 4)
                        .order(ByteOrder.LITTLE_ENDIAN);
                    var w = c.sheet.getWidth();
                    for (var y = 0; y < c.sheet.getHeight(); y++) {
                        for (var x = 0; x < w; x++) {
                            sheetTexels.putInt((y * w + x) * 4, c.sheet.getPixelRGBA(x, y));
                        }
                    }
                }
                try (var sheet = compress(sheetTexels, sheetHash)) {
                    var header = ByteBuffer.allocate(MAGIC.length + 4 + HASH + 4 * (4 + c.layerOf.length + 1)
                        + c.count * 33 * 4 + 8 + 2 * (8 + HASH)).order(ByteOrder.LITTLE_ENDIAN);
                    header.put(MAGIC).putInt(FORMAT).put(key).putInt(c.width).putInt(c.height).putInt(c.layers)
                        .putInt(c.bc7 != null ? BC7 : RGBA8);
                    for (var layer : c.layerOf) {
                        header.putInt(layer);
                    }
                    header.putInt(c.count);
                    for (var i = 0; i < c.count * 32; i++) {
                        header.putFloat(c.table[i]);
                    }
                    for (var i = 0; i < c.count; i++) {
                        header.putFloat(c.rain[i]);
                    }
                    header.putInt(c.sheet != null ? c.sheet.getWidth() : 0);
                    header.putInt(c.sheet != null ? c.sheet.getHeight() : 0);
                    try (var out = Files.newByteChannel(temp, java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)) {
                        out.write(header.flip());
                        writeSection(out, layerData, pixels, pixelsHash);
                        writeSection(out, sheetTexels, sheet, sheetHash);
                    }
                }
            } finally {
                if (sheetTexels != null) {
                    MemoryUtil.memFree(sheetTexels);
                }
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            EndfieldNpr.LOG.warn("Endfield NPR: could not write map cache {} ({})", file.getFileName(),
                failure.toString());
            delete(temp);
            return;
        }
        trim(dir, capBytes, file);
    }

    @Nullable
    private static com.elfmcys.ysm.buffer.BufferStorage compress(@Nullable ByteBuffer texels, byte[] hash) {
        return texels == null ? null : Zstd.compressAndHash(UniBuffer.borrow(texels.duplicate().clear()), hash,
            BufferType.NATIVE, ZSTD_LEVEL);
    }

    private static void writeSection(java.nio.channels.WritableByteChannel out, @Nullable ByteBuffer raw,
        @Nullable com.elfmcys.ysm.buffer.BufferStorage stored, byte[] hash) throws IOException {
        var head = ByteBuffer.allocate(8 + HASH).order(ByteOrder.LITTLE_ENDIAN);
        head.putInt(raw == null ? 0 : raw.capacity()).putInt(stored == null ? 0 : stored.size()).put(hash).flip();
        while (head.hasRemaining()) {
            out.write(head);
        }
        if (stored != null) {
            var body = stored.nio().duplicate().clear();
            while (body.hasRemaining()) {
                out.write(body);
            }
        }
    }

    /** Deletes the least recently used entries (and stale temporaries) until the directory fits {@code capBytes}. */
    static void trim(Path dir, long capBytes, @Nullable Path keep) {
        record Entry(Path path, long size, FileTime time) {
        }
        var entries = new ArrayList<Entry>();
        var total = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (var path : stream) {
                var name = path.getFileName().toString();
                try {
                    if (name.endsWith(TEMP)) {
                        // a write that a crash interrupted; a live one is younger than a minute
                        if (Files.getLastModifiedTime(path).toMillis() < System.currentTimeMillis() - 60_000L) {
                            delete(path);
                        }
                        continue;
                    }
                    if (!name.endsWith(SUFFIX)) {
                        continue;
                    }
                    var entry = new Entry(path, Files.size(path), Files.getLastModifiedTime(path));
                    entries.add(entry);
                    total += entry.size();
                } catch (IOException ignored) {
                    // removed meanwhile
                }
            }
        } catch (IOException failure) {
            return;
        }
        entries.sort(Comparator.comparing(Entry::time));
        for (var entry : entries) {
            if (total <= capBytes) {
                break;
            }
            if (entry.path().equals(keep)) {
                continue;
            }
            delete(entry.path());
            total -= entry.size();
        }
    }

    private static void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
            // read-only cache: still usable
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // retried on the next trim
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
