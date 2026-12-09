package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;
import com.elfmcys.ysm.util.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Packs the base color of every used material into one RGBA atlas so a model renders with a single texture and draw.
 * Material alpha modes are baked into the texels: OPAQUE forces alpha 255, MASK binarizes at the cutoff, and BLEND is
 * dithered with a 4x4 ordered pattern into binary coverage of the same density. YSM draws a whole model in its
 * translucent pass as soon as one texel is partially transparent, and shader packs light that pass without the shadows
 * and lighting of the opaque one, so a model with an anti-aliased hair edge or a tinted lens would look washed out;
 * binary alpha keeps it opaque, and screen-door coverage still shows faint parts faintly.
 *
 * <p>
 * A material whose uv leaves 0..1 relies on its texture repeating (MMD samples with wrap), which one region cannot
 * do: its region holds the texture repeated over the whole tiles its uv spans ({@link Tiling}), shrunk to at most
 * {@link #TILED_AREA} times the texture's texels and {@link #MAX_SIZE} a side, padded with the wrapped texels, and its
 * uv maps into that. Each vertex a material uses is its own copy already (HumanoidImport splits vertices shared by
 * materials), so a vertex shared with a material that does not repeat keeps that material's mapping.
 */
final class TextureAtlas implements Closeable {
    /** 4x4 Bayer matrix: the order in which a texel block turns opaque as alpha rises. */
    private static final int[] DITHER = {0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5};
    static final int MAX_SIZE = 4096;
    private static final int PADDING = 2;
    /** How far past a whole number a material's uv may reach and still clamp to it (float noise, a sloppy unwrap). */
    private static final float OVERSHOOT = 0.01f;
    /** A repeated texture's region holds at most this many times the texture's texels (and MAX_SIZE a side). */
    private static final int TILED_AREA = 4;
    /** More tiles than this in all is a degenerate uv: the material clamps to one tile, as without repeats. */
    private static final int MAX_TILES = 64;

    /**
     * The whole tiles of its texture a material's uv spans: across x down tiles from tile (u0, v0). Tiles are alike, so
     * materials with one texture and one count of tiles share a region whatever their first tile; {@link #ONE} is the
     * texture once, at 0..1.
     */
    record Tiling(int u0, int v0, int across, int down) {
        static final Tiling ONE = new Tiling(0, 0, 1, 1);
    }

    record Region(int x, int y, int width, int height) {
    }

    private final NativeStorage pixels;
    final int width;
    final int height;
    private final Map<Integer, Region> materialRegions;
    /** The tiles of the materials whose uv leaves 0..1 (the others are {@link Tiling#ONE}). */
    private final Map<Integer, Tiling> tilings;
    /** Texels of BLEND materials whose alpha was 0.1 to 0.9 before the dither (SpecularAtlas.sheerCloth). */
    private final java.util.BitSet partial;

    private TextureAtlas(NativeStorage pixels, int width, int height, Map<Integer, Region> materialRegions,
        Map<Integer, Tiling> tilings, java.util.BitSet partial) {
        this.pixels = pixels;
        this.width = width;
        this.height = height;
        this.materialRegions = materialRegions;
        this.tilings = tilings;
        this.partial = partial;
    }

    /** Whether the texel's material was partly transparent here before the 4 x 4 dither made it binary. */
    boolean partial(int x, int y) {
        return partial.get(y * width + x);
    }

    /** The distinct material regions (materials with the same texture and alpha handling share one). */
    java.util.Set<Region> regions() {
        return new java.util.HashSet<>(materialRegions.values());
    }

    /**
     * Maps a material-local uv to atlas uv: the region holds the whole tiles the material's uv spans ({@link Tiling}),
     * one texture repeat each; uv beyond them clamps.
     */
    void remap(int material, float u, float v, float[] out, int offset) {
        var region = Objects.requireNonNull(materialRegions.get(material), "material region");
        var tiling = tilings.getOrDefault(material, Tiling.ONE);
        out[offset] = (region.x + clamp01((u - tiling.u0()) / tiling.across()) * region.width) / width;
        out[offset + 1] = (region.y + clamp01((v - tiling.v0()) / tiling.down()) * region.height) / height;
    }

    /**
     * Where a material's texture shows once, for what is placed or exported per material (EndfieldNprPackage, RigExport):
     * as atlas uv {x0, y0, x1, y1} into out[0..3], the tile of its region nearest uv 0..1 (the whole region for a texture
     * shown once), and that tile's uv origin {u, v} into out[4..5].
     */
    void tile(int material, float[] out) {
        var tiling = tilings.getOrDefault(material, Tiling.ONE);
        var u = Math.min(Math.max(0, tiling.u0()), tiling.u0() + tiling.across() - 1);
        var v = Math.min(Math.max(0, tiling.v0()), tiling.v0() + tiling.down() - 1);
        remap(material, u, v, out, 0);
        remap(material, u + 1, v + 1, out, 2);
        out[4] = u;
        out[5] = v;
    }

    Image encode() throws IOException {
        return ImageEncoder.encodeLossless(pixels, width, height);
    }

    /**
     * The atlas as a BC7 chunk payload with the mip levels a client uploads (Bc7TextureChunk, on the encoder threads all
     * conversions share), or null when BC7 would change its alpha, the dither coverage included (the atlas then stays
     * uncompressed only).
     */
    @org.jetbrains.annotations.Nullable
    SharedNativeBuffer encodeBc7() {
        return Bc7TextureChunk.encode(pixels, width, height);
    }

    /** The atlas texel at (x, y) as packed RGBA, red in the low byte. */
    int texel(int x, int y) {
        var buffer = pixels.nio();
        var at = (y * width + x) * 4;
        return (buffer.get(at) & 0xFF) | (buffer.get(at + 1) & 0xFF) << 8 | (buffer.get(at + 2) & 0xFF) << 16
            | (buffer.get(at + 3) & 0xFF) << 24;
    }

    @Override
    public void close() {
        pixels.close();
    }

    private static final class Entry {
        final HumanoidSource.Material material;
        /** The texture's size, and the tiles the region repeats it over. */
        final int textureWidth;
        final int textureHeight;
        final int across;
        final int down;
        /** The region's size before the atlas shrinks to fit: the tiles at full size, capped for a repeat. */
        final int sourceWidth;
        final int sourceHeight;
        int width;
        int height;
        int x;
        int y;

        Entry(HumanoidSource.Material material, int across, int down) {
            this.material = material;
            this.textureWidth = material.texture() == null ? 4 : material.texture().width();
            this.textureHeight = material.texture() == null ? 4 : material.texture().height();
            this.across = across;
            this.down = down;
            if (across * down == 1) {
                sourceWidth = textureWidth;
                sourceHeight = textureHeight;
            } else {
                var scale = Math.min(1.0, Math.min(Math.sqrt((double)TILED_AREA / (across * down)),
                    (double)MAX_SIZE / Math.max((long)textureWidth * across, (long)textureHeight * down)));
                sourceWidth = Math.max(1, (int)Math.round((double)textureWidth * across * scale));
                sourceHeight = Math.max(1, (int)Math.round((double)textureHeight * down * scale));
            }
        }
    }

    /**
     * Materials with equal texture identity, factor, alpha handling and count of tiles share one region; face_01
     * always has its own.
     */
    private record Key(Object texture, float r, float g, float b, float a, int alphaMode, float cutoff, int across,
        int down) {
    }

    /**
     * The tiles each material's triangles span, for the materials whose uv leaves 0..1 by more than
     * {@link #OVERSHOOT}: their uv bounds widened to whole tiles. A material over {@link #MAX_TILES} tiles clamps as
     * before (one log line).
     */
    static Map<Integer, Tiling> tilings(HumanoidSource source) {
        var bounds = new HashMap<Integer, float[]>();
        for (var t = 0; t < source.triangleMaterials.size(); t++) {
            var box = bounds.computeIfAbsent(source.triangleMaterials.getInt(t),
                ignored -> new float[] {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE});
            for (var k = 0; k < 3; k++) {
                var vertex = source.triangles.getInt(t * 3 + k);
                var u = source.uvs.getFloat(vertex * 2);
                var v = source.uvs.getFloat(vertex * 2 + 1);
                box[0] = Math.min(box[0], u);
                box[1] = Math.min(box[1], v);
                box[2] = Math.max(box[2], u);
                box[3] = Math.max(box[3], v);
            }
        }
        var result = new HashMap<Integer, Tiling>();
        bounds.forEach((material, box) -> {
            if (!Float.isFinite(box[0]) || !Float.isFinite(box[1]) || !Float.isFinite(box[2])
                || !Float.isFinite(box[3])) {
                return;
            }
            var u0 = Math.floor(box[0] + OVERSHOOT);
            var v0 = Math.floor(box[1] + OVERSHOOT);
            var across = Math.max(1.0, Math.ceil(box[2] - OVERSHOOT) - u0);
            var down = Math.max(1.0, Math.ceil(box[3] - OVERSHOOT) - v0);
            if (u0 == 0 && v0 == 0 && across == 1 && down == 1) {
                return;
            }
            if (across * down > MAX_TILES) {
                System.out.println("[YSM] texture repeat: material " + source.materials.get(material).name() + " spans "
                    + (long)across + " x " + (long)down + " tiles, over " + MAX_TILES + ": its uv clamps to 0..1");
                return;
            }
            result.put(material, new Tiling((int)u0, (int)v0, (int)across, (int)down));
        });
        return result;
    }

    /** The atlas of the used materials; tilings ({@link #tilings}) names the materials whose texture repeats. */
    static TextureAtlas build(List<HumanoidSource.Material> materials, Iterable<Integer> used,
        Map<Integer, Tiling> tilings) throws IOException {
        var entries = new LinkedHashMap<Key, Entry>();
        var entryOfMaterial = new HashMap<Integer, Entry>();
        for (var index : used) {
            var material = materials.get(index);
            var tiling = tilings.getOrDefault(index, Tiling.ONE);
            // face_01 never shares a region: the brows (eyebrow_01 / brow_01) use its texture, and endfield_npr takes the
            // face rectangle as face only (material class FACE) and the brows as their own Eye-shader region, kept out of
            // the brow reveal so the lashes stay depth-tested against the bangs (NeoForge port, pelica.m7.face1)
            var identity = "face_01".equals(material.name()) ? (Object)index
                : material.texture() == null ? Key.class : material.texture();
            var key = new Key(identity, material.r(), material.g(), material.b(), material.a(), material.alphaMode(),
                material.cutoff(), tiling.across(), tiling.down());
            entryOfMaterial.put(index,
                entries.computeIfAbsent(key, ignored -> new Entry(material, tiling.across(), tiling.down())));
        }

        var list = new ArrayList<>(entries.values());
        var layout = pack(list);
        var storage = NativeBuffer.allocate(Math.multiplyExact(layout[0] * layout[1], 4));
        try {
            var target = storage.nio();
            for (var i = 0; i < target.capacity(); i++) {
                target.put(i, (byte)0);
            }
            var partial = new java.util.BitSet(layout[0] * layout[1]);
            for (var entry : list) {
                var soft = new boolean[entry.width * entry.height];
                blit(target, layout[0], entry, texels(entry, soft));
                for (var i = 0; i < soft.length; i++) {
                    if (soft[i]) {
                        partial.set((entry.y + i / entry.width) * layout[0] + entry.x + i % entry.width);
                    }
                }
            }
            var regions = new HashMap<Integer, Region>();
            entryOfMaterial.forEach(
                (material, entry) -> regions.put(material, new Region(entry.x, entry.y, entry.width, entry.height)));
            for (var entry : list) {
                if (entry.across * entry.down > 1) {
                    System.out.println("[YSM] texture repeat: " + entry.material.name() + " (" + entry.textureWidth
                        + " x " + entry.textureHeight + ") baked " + entry.across + " x " + entry.down + " tiles into a "
                        + entry.width + " x " + entry.height + " region");
                }
            }
            return new TextureAtlas(storage, layout[0], layout[1], regions, Map.copyOf(tilings), partial);
        } catch (IOException | RuntimeException error) {
            storage.close();
            throw error;
        }
    }

    /** Shelf packing; shrinks every region uniformly until the atlas fits {@link #MAX_SIZE}. */
    private static int[] pack(List<Entry> entries) throws IOException {
        var scale = 1.0;
        for (var attempt = 0; attempt < 64; attempt++) {
            for (var entry : entries) {
                entry.width = Math.max(1, (int)Math.round(entry.sourceWidth * scale));
                entry.height = Math.max(1, (int)Math.round(entry.sourceHeight * scale));
            }
            var sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparingInt((Entry entry) -> entry.height).reversed());
            long area = 0;
            var widest = 1;
            for (var entry : sorted) {
                area += (long)(entry.width + 2 * PADDING) * (entry.height + 2 * PADDING);
                widest = Math.max(widest, entry.width + 2 * PADDING);
            }
            var width = nextPowerOfTwo(Math.max(widest, (int)Math.ceil(Math.sqrt(area * 1.1))));
            if (width <= MAX_SIZE) {
                var x = 0;
                var y = 0;
                var shelf = 0;
                for (var entry : sorted) {
                    var w = entry.width + 2 * PADDING;
                    var h = entry.height + 2 * PADDING;
                    if (x + w > width) {
                        x = 0;
                        y += shelf;
                        shelf = 0;
                    }
                    entry.x = x + PADDING;
                    entry.y = y + PADDING;
                    x += w;
                    shelf = Math.max(shelf, h);
                }
                var height = nextPowerOfTwo(y + shelf);
                if (height <= MAX_SIZE) {
                    return new int[] {width, height};
                }
            }
            scale *= 0.85;
        }
        throw new IOException("Model textures do not fit in a " + MAX_SIZE + " atlas");
    }

    private static int nextPowerOfTwo(int value) {
        return value <= 1 ? 1 : Integer.highestOneBit(value - 1) << 1;
    }

    /**
     * Region texels as packed RGBA ints: the texture repeated over the region's tiles, box-resampled to the region size
     * with factor and alpha applied; soft marks the BLEND texels whose alpha was 0.1 to 0.9 before the dither.
     */
    private static int[] texels(Entry entry, boolean[] soft) throws IOException {
        var material = entry.material;
        var output = new int[entry.width * entry.height];
        if (material.texture() == null) {
            for (var y = 0; y < entry.height; y++) {
                for (var x = 0; x < entry.width; x++) {
                    output[y * entry.width + x] = rgba(255, 255, 255, 255, material, x, y);
                }
            }
            return output;
        }
        var data = material.texture().decode();
        var tw = entry.textureWidth;
        var th = entry.textureHeight;
        if (data.remaining() < (long)tw * th * 4) {
            throw new IOException("Decoded texture is smaller than its declared size");
        }
        var sw = (long)tw * entry.across;
        var sh = (long)th * entry.down;
        for (var y = 0; y < entry.height; y++) {
            var y0 = (int)(y * sh / entry.height);
            var y1 = Math.max(y0 + 1, (int)((y + 1) * sh / entry.height));
            for (var x = 0; x < entry.width; x++) {
                var x0 = (int)(x * sw / entry.width);
                var x1 = Math.max(x0 + 1, (int)((x + 1) * sw / entry.width));
                long r = 0;
                long g = 0;
                long b = 0;
                long a = 0;
                for (var sy = y0; sy < y1; sy++) {
                    for (var sx = x0; sx < x1; sx++) {
                        var at = data.position() + (sy % th * tw + sx % tw) * 4;
                        r += Byte.toUnsignedInt(data.get(at));
                        g += Byte.toUnsignedInt(data.get(at + 1));
                        b += Byte.toUnsignedInt(data.get(at + 2));
                        a += Byte.toUnsignedInt(data.get(at + 3));
                    }
                }
                var n = (long)(y1 - y0) * (x1 - x0);
                var alpha = (a / n) * clamp01(material.a());
                soft[y * entry.width + x] =
                    material.alphaMode() == HumanoidSource.BLEND && alpha >= 26f && alpha < 230f;
                output[y * entry.width + x] =
                    rgba((int)(r / n), (int)(g / n), (int)(b / n), (int)(a / n), material, x, y);
            }
        }
        return output;
    }

    private static int rgba(int r, int g, int b, int a, HumanoidSource.Material material, int x, int y) {
        r = Math.round(r * clamp01(material.r()));
        g = Math.round(g * clamp01(material.g()));
        b = Math.round(b * clamp01(material.b()));
        var alpha = a * clamp01(material.a());
        a = switch (material.alphaMode()) {
            case HumanoidSource.OPAQUE -> 255;
            case HumanoidSource.MASK -> alpha >= material.cutoff() * 255f ? 255 : 0;
            default -> alpha >= (DITHER[(y & 3) * 4 + (x & 3)] + 0.5f) * 255f / 16f ? 255 : 0;
        };
        return r | g << 8 | b << 16 | a << 24;
    }

    /** The region and its padding: clamped texels around a texture shown once, wrapped ones around a repeat. */
    private static void blit(ByteBuffer target, int atlasWidth, Entry entry, int[] texels) {
        var wrap = entry.across * entry.down > 1;
        for (var y = -PADDING; y < entry.height + PADDING; y++) {
            var sy = wrap ? Math.floorMod(y, entry.height) : Math.min(Math.max(y, 0), entry.height - 1);
            for (var x = -PADDING; x < entry.width + PADDING; x++) {
                var sx = wrap ? Math.floorMod(x, entry.width) : Math.min(Math.max(x, 0), entry.width - 1);
                var texel = texels[sy * entry.width + sx];
                var at = ((entry.y + y) * atlasWidth + entry.x + x) * 4;
                target.put(at, (byte)texel);
                target.put(at + 1, (byte)(texel >>> 8));
                target.put(at + 2, (byte)(texel >>> 16));
                target.put(at + 3, (byte)(texel >>> 24));
            }
        }
    }

    private static float clamp01(float value) {
        return Math.min(Math.max(value, 0f), 1f);
    }
}
