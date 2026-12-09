package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.io.IOException;
import org.jetbrains.annotations.Nullable;

/**
 * The specular map of an imported humanoid in the LabPBR 1.3 layout that shader packs read beside the color atlas: red
 * is perceptual smoothness, green the reflectance at normal incidence (255 for a metal tinted by its albedo), blue
 * porosity up to 64 and subsurface scattering above, alpha emission. Imported materials carry no such maps, so every
 * texel gets the constants of its surface class, the way stylized PBR character shaders set metalness and roughness per
 * material. Classes come from the triangles drawn over a texel; uncovered texels and texels of an unknown class are
 * skin when their color is a skin tone, cloth otherwise.
 *
 * <p>
 * Skin, face and cloth stay rough (roughness about 0.6), so the sharp highlights of ray-traced shader packs do not
 * light every flat face of a low-poly limb on its own. Hair is only a little smoother (roughness about 0.3): a pack's
 * isotropic highlight on glossy hair is a hard white streak. Skin scatters moderately (about 0.45 to 0.5): painted skin
 * is already near white, and strong scattering under a pack's sun washes it out. Nothing emits: path-traced packs turn
 * emissive texels into light sources, and eyes would glow like lamps; eyes keep their painted highlights and a
 * moderately glossy cornea.
 *
 * <p>
 * The blue values double as class codes for the model's own toon shader: porosity (up to 64) for cloth (11), metal (1),
 * eyes (5) and stockings (33), 81 for woven cloth, 115-135 for hair, 140-170 for skin and face.
 */
final class SpecularAtlas {
    static final byte UNKNOWN = 0;
    static final byte CLOTH = 1;
    static final byte SKIN = 2;
    static final byte FACE = 3;
    static final byte HAIR = 4;
    static final byte EYE = 5;
    static final byte METAL = 6;
    /** On the head but not hair or eye: face where the color is a skin tone, cloth (hats, ornaments) elsewhere. */
    static final byte FACE_TONE = 7;
    /**
     * Parts of the face its expressions move (the inside of the mouth, eye whites and highlights, lids, lashes, brows):
     * face where skin-toned, skin elsewhere, never cloth. The toon shader tests cloth nearer the camera (endfield_npr
     * clothDepthBias, 1 cm), which pulled the inside of a closed mouth through the lips (an open mouth that no mouth
     * shape moved) and eye highlights through closed lids.
     */
    static final byte FEATURE = 8;
    /**
     * Stockings, tights and pantyhose (HumanoidImport's stocking materials): opaque in the texture, but endfield_npr
     * shades them as nylon over skin. A porosity code of their own, so packs and the toon shader still take them for
     * cloth.
     */
    static final byte STOCKING = 9;
    /**
     * Woven cloth (humanoid.json "woven_materials" / "woven_vertex_ranges"): cloth whose blue is 81, which endfield_npr
     * reads as its fabric sheen tag (near FULL-tier characters only); otherwise shaded as cloth.
     */
    static final byte WOVEN = 10;
    /**
     * LabPBR texels per class, red in the low byte. Alpha 255 is LabPBR's "not emissive"; an alpha of 0 would also mean
     * no emission, but the lossless encoder drops the color of fully transparent texels, which zeroed the map. Every
     * channel is odd: BC7 mode 6 stores such an opaque color exactly (p-bit 1), so the map's BC7 copy keeps blocks of
     * one or two classes exact, and blocks where three or four classes meet are made exact in mode 3 when a partition
     * keeps two classes per subset (Bc7TextureChunk, {@link #keepsSurface}).
     */
    private static final int[] TEXELS = {0, rgba(51, 11, 11, 255), rgba(55, 7, 151, 255), rgba(55, 7, 161, 255),
        rgba(111, 13, 125, 255), rgba(181, 7, 5, 255), rgba(191, 255, 1, 255), 0, 0, rgba(91, 11, 33, 255),
        rgba(51, 11, 81, 255)};
    /** Atlases from this size up get a half-resolution map: classes are large uniform areas. */
    private static final int HALF_RESOLUTION_FROM = 2048;
    /** How far BC7 may move smoothness, reflectance and blue within a class: a few units change nothing visible. */
    private static final int BC7_TOLERANCE = 8;

    private SpecularAtlas() {}

    /** The map as a lossless image ({@link #texels}, made once per import: HumanoidImport.specularTexels). */
    static Image encode(Texels texels) throws IOException {
        try (var storage = pixels(texels)) {
            return ImageEncoder.encodeLossless(storage, texels.width(), texels.height());
        }
    }

    /**
     * The map as a BC7 chunk payload with the mip levels a client uploads (Bc7TextureChunk, on the encoder threads all
     * conversions share), or null when BC7 would change what a texel of the base level codes ({@link #keepsSurface}) or
     * the map's size has no BC7 mip chain (the map then stays uncompressed only). The mip levels average neighbouring
     * classes in the RGBA8 upload as well.
     */
    @Nullable
    static SharedNativeBuffer encodeBc7(Texels texels) {
        try (var storage = pixels(texels)) {
            return Bc7TextureChunk.encode(storage, texels.width(), texels.height(), SpecularAtlas::keepsSurface);
        }
    }

    /**
     * Whether a texel as BC7 decoded it still codes its source texel's surface: blue in the same class the toon shader
     * reads ({@link #blueClass}), green 255 still a metal (254 and up, as the toon shader tests), every color channel
     * within {@link #BC7_TOLERANCE} and alpha (emission) unchanged.
     */
    static boolean keepsSurface(int source, int decoded) {
        for (var shift = 0; shift < 24; shift += 8) {
            if (Math.abs((source >>> shift & 0xFF) - (decoded >>> shift & 0xFF)) > BC7_TOLERANCE) {
                return false;
            }
        }
        return ((source >>> 8 & 0xFF) == 255) == ((decoded >>> 8 & 0xFF) >= 254)
            && blueClass(source >>> 16 & 0xFF) == blueClass(decoded >>> 16 & 0xFF) && source >>> 24 == decoded >>> 24;
    }

    /**
     * What blue codes for the toon shader: an eye (exactly 5), stockings (25-41: 33 within the BC7 tolerance), other
     * porosity (up to 64), hair (115-135), scattering.
     */
    private static int blueClass(int blue) {
        return blue == 5 ? 0 : blue >= 25 && blue <= 41 ? 4 : blue <= 64 ? 1 : blue >= 115 && blue <= 135 ? 2 : 3;
    }

    /** The LabPBR texel of a surface class (not {@link #UNKNOWN}, {@link #FACE_TONE} or {@link #FEATURE}). */
    static int texel(byte surface) {
        return TEXELS[surface];
    }

    /** The texels as RGBA8 pixels. */
    private static NativeStorage pixels(Texels texels) {
        var storage = NativeBuffer.allocate(Math.multiplyExact(texels.width() * texels.height(), 4));
        var target = storage.nio();
        for (var i = 0; i < texels.rgba().length; i++) {
            var texel = texels.rgba()[i];
            target.put(i * 4, (byte)texel);
            target.put(i * 4 + 1, (byte)(texel >>> 8));
            target.put(i * 4 + 2, (byte)(texel >>> 16));
            target.put(i * 4 + 3, (byte)(texel >>> 24));
        }
        return storage;
    }

    /** The map's texels, packed RGBA (red in the low byte) row by row from the top. */
    record Texels(int width, int height, int[] rgba) {
    }

    /**
     * The map's texels: what {@link #encode}, {@link #encodeBc7} and {@link #sheerCloth} read (the rig export writes
     * them as PNG).
     *
     * @param uvs atlas uvs per output vertex
     * @param triangles output vertex indices, three per triangle
     * @param classes one class per triangle; {@link #UNKNOWN} lets the color decide
     */
    static Texels texels(TextureAtlas atlas, FloatArrayList uvs, IntArrayList triangles, ByteArrayList classes) {
        var shift = atlas.width >= HALF_RESOLUTION_FROM && atlas.height >= HALF_RESOLUTION_FROM ? 1 : 0;
        var width = atlas.width >> shift;
        var height = atlas.height >> shift;
        var map = new byte[width * height];
        for (var t = 0; t < classes.size(); t++) {
            var type = classes.getByte(t);
            if (type != UNKNOWN) {
                fill(map, width, height, uvs, triangles.getInt(t * 3), triangles.getInt(t * 3 + 1),
                    triangles.getInt(t * 3 + 2), type);
            }
        }
        var rgba = new int[width * height];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var type = map[y * width + x];
                if (type == UNKNOWN || type == FACE_TONE || type == FEATURE) {
                    var skin = isSkinTone(atlas.texel(x << shift, y << shift));
                    type = skin ? type == UNKNOWN ? SKIN : FACE : type == FEATURE ? SKIN : CLOTH;
                }
                rgba[y * width + x] = texel(type);
            }
        }
        return new Texels(width, height, rgba);
    }

    /** Share of a region's cloth and hair texels that are partly transparent from which it is sheer. */
    private static final float SHEER_SHARE = 0.03f;
    /** Partly transparent cloth and hair texels a region needs to be sheer (class map texels; 32 x 32). */
    private static final int SHEER_MIN = 1024;

    /**
     * Whether the model has sheer cloth (gauze, lace, veils, sheer dresses, glass): in some atlas region at least
     * {@link #SHEER_SHARE}, and at least {@link #SHEER_MIN}, of the class map's cloth and hair texels were partly
     * transparent before TextureAtlas dithered them into binary coverage (4 x 4 screen door). Hair counts because
     * veils and scarves on head spring bones are classed hair (Wuthering Waves Lili's nurse veil, MI_Transparent1).
     * Per region, so a small sheer part of a model with much opaque cloth counts. Seen close, the dither showed what
     * lay under such cloth through a fine grid of holes; endfield_npr's sheerFabric averages it back and draws the
     * cloth over the body at that alpha.
     */
    static boolean sheerCloth(TextureAtlas atlas, Texels texels) {
        for (var region : atlas.regions()) {
            var counts = sheerCounts(atlas, texels, region);
            if (counts[1] >= SHEER_MIN && counts[1] >= SHEER_SHARE * counts[0]) {
                return true;
            }
        }
        return false;
    }

    /** The class map's cloth and hair texels in the region, and how many were partly transparent: {all, sheer}. */
    static long[] sheerCounts(TextureAtlas atlas, Texels texels, TextureAtlas.Region region) {
        var shift = atlas.width >= HALF_RESOLUTION_FROM && atlas.height >= HALF_RESOLUTION_FROM ? 1 : 0;
        long all = 0, sheer = 0;
        for (var y = region.y() >> shift; y < (region.y() + region.height()) >> shift; y++) {
            for (var x = region.x() >> shift; x < (region.x() + region.width()) >> shift; x++) {
                var code = texels.rgba()[y * texels.width() + x];
                if (code != TEXELS[CLOTH] && code != TEXELS[WOVEN] && code != TEXELS[HAIR] && code != TEXELS[STOCKING]) {
                    continue;
                }
                var ax = x << shift;
                var ay = y << shift;
                if ((atlas.texel(ax, ay) >>> 24) == 0 && !atlas.partial(ax, ay)) {
                    continue; // fully transparent: nothing there
                }
                all++;
                if (atlas.partial(ax, ay)) {
                    sheer++;
                }
            }
        }
        return new long[] {all, sheer};
    }

    /**
     * Marks the texels whose centers lie in the triangle, and the texel under each corner so slivers are not lost.
     */
    private static void fill(byte[] map, int width, int height, FloatArrayList uvs, int a, int b, int c, byte type) {
        var ax = uvs.getFloat(a * 2) * width;
        var ay = uvs.getFloat(a * 2 + 1) * height;
        var bx = uvs.getFloat(b * 2) * width;
        var by = uvs.getFloat(b * 2 + 1) * height;
        var cx = uvs.getFloat(c * 2) * width;
        var cy = uvs.getFloat(c * 2 + 1) * height;
        mark(map, width, height, ax, ay, type);
        mark(map, width, height, bx, by, type);
        mark(map, width, height, cx, cy, type);
        var area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
        if (Math.abs(area) < 1e-6f) {
            return;
        }
        var minX = Math.max((int)Math.floor(Math.min(ax, Math.min(bx, cx))), 0);
        var maxX = Math.min((int)Math.ceil(Math.max(ax, Math.max(bx, cx))), width - 1);
        var minY = Math.max((int)Math.floor(Math.min(ay, Math.min(by, cy))), 0);
        var maxY = Math.min((int)Math.ceil(Math.max(ay, Math.max(by, cy))), height - 1);
        var sign = Math.signum(area);
        for (var y = minY; y <= maxY; y++) {
            var py = y + 0.5f;
            for (var x = minX; x <= maxX; x++) {
                var px = x + 0.5f;
                var w0 = ((bx - px) * (cy - py) - (by - py) * (cx - px)) * sign;
                var w1 = ((cx - px) * (ay - py) - (cy - py) * (ax - px)) * sign;
                var w2 = ((ax - px) * (by - py) - (ay - py) * (bx - px)) * sign;
                if (w0 >= 0 && w1 >= 0 && w2 >= 0) {
                    map[y * width + x] = type;
                }
            }
        }
    }

    private static void mark(byte[] map, int width, int height, float x, float y, byte type) {
        var px = Math.min(Math.max((int)x, 0), width - 1);
        var py = Math.min(Math.max((int)y, 0), height - 1);
        map[py * width + px] = type;
    }

    /** Light, warm and moderately saturated, like painted skin; white, grey and strongly colored cloth are not. */
    static boolean isSkinTone(int rgba) {
        var r = (rgba & 0xFF) / 255f;
        var g = (rgba >>> 8 & 0xFF) / 255f;
        var b = (rgba >>> 16 & 0xFF) / 255f;
        var max = Math.max(r, Math.max(g, b));
        var min = Math.min(r, Math.min(g, b));
        if (max < 0.55f || max != r) {
            return false;
        }
        var saturation = (max - min) / max;
        if (saturation < 0.06f || saturation > 0.5f) {
            return false;
        }
        // Hue from red toward yellow, in degrees: skin sits between red and orange.
        var hue = 60f * (g - b) / (max - min);
        return hue >= 0f && hue <= 45f;
    }

    private static int rgba(int r, int g, int b, int a) {
        return r | g << 8 | b << 16 | a << 24;
    }
}
