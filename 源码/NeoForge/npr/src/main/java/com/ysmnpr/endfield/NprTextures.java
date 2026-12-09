package com.ysmnpr.endfield;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Map;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

/**
 * Lookup-texture helpers of the NPR program. A model's ramps come from its package (ModelPackage); a ramp the package
 * lacks, and every ramp of a model without one, is a procedural approximation of the profiles measured in the game's
 * T_actor_common_*_RD/RS textures (a = lit mask, rgb = terminator colour, weighted in the shader by chroma).
 *
 * <p>Ramp atlas rows (256x8): 0 cloth RD, 1 skin RD, 2 face RD, 3 hair RD, 4 eye RD, 5 cloth RS, 6 hair RS
 * ({@link ModelPackageData#RAMPS}).
 */
public final class NprTextures {
    static final int ROWS = 8;

    private NprTextures() {}

    // {u, r, g, b, a} control points, piecewise linear.
    private static final float[][] SKIN_RD = {{0, 0, 0, 0, 0}, {0.25f, .11f, .07f, .06f, .09f},
        {0.375f, .42f, .27f, .21f, .29f}, {0.5f, .72f, .47f, .37f, .49f}, {0.625f, .98f, .68f, .54f, .68f},
        {0.75f, .99f, .89f, .85f, .88f}, {1, 1, 1, 1, 1}};
    private static final float[][] CLOTH_RD = {{0, 0, 0, 0, 0}, {0.55f, 0, 0, 0, 0}, {0.63f, .98f, .58f, .54f, .37f},
        {0.75f, 1, .9f, .88f, .88f}, {1, 1, 1, 1, 1}};
    private static final float[][] HAIR_RD = {{0, 0, 0, 0, 0}, {0.5f, 0, 0, 0, 0}, {0.53f, .27f, .18f, .18f, .06f},
        {0.625f, .8f, .43f, .43f, .25f}, {0.75f, .82f, .74f, .74f, .5f}, {1, 1, 1, 1, 1}};
    private static final float[][] HAIR_RS = {{0, 0, 0, 0, 1}, {0.5f, 0, 0, 0, 1}, {0.625f, .25f, .25f, .33f, 1},
        {0.75f, .47f, .47f, .64f, 1}, {1, .75f, .7f, .9f, 1}};
    private static final float[][] WHITE = {{0, 1, 1, 1, 1}, {1, 1, 1, 1, 1}};
    /** Procedural stand-in per row of {@link ModelPackageData#RAMPS}. */
    private static final float[][][] FALLBACK = {CLOTH_RD, SKIN_RD, SKIN_RD, HAIR_RD, SKIN_RD, WHITE, HAIR_RS};

    /**
     * The 256x8 ramp atlas from a package's ramp images (by row name; missing rows procedural). The images stay owned
     * by the caller. Cloth RS is 2D (u = normalized GGX lobe, Unity v = roughness*(1-metal)); PNG rows are top-down,
     * so the row fraction from the top is 1 - v = smoothness for non-metals (C2 1693-1694, ue5ref Cloth.ush:467-485).
     */
    static NativeImage rampAtlas(Map<String, NativeImage> ramps, float clothSmoothness) {
        var atlas = new NativeImage(256, ROWS, false);
        for (var y = 0; y < ModelPackageData.RAMPS.length; y++) {
            var name = ModelPackageData.RAMPS[y];
            row(atlas, y, ramps.get(name), FALLBACK[y], name.equals("clothRS") ? clothSmoothness : 0.5f);
        }
        row(atlas, ROWS - 1, null, WHITE, 0.5f);
        return atlas;
    }

    private static void row(NativeImage atlas, int y, @Nullable NativeImage image, float[][] fallback, float v) {
        for (var x = 0; x < 256; x++) {
            int abgr;
            if (image != null) {
                // the PNG is stored top-down, the game's GPU rows bottom-up: texture v maps to row (1 - v)
                var sy = Math.min(image.getHeight() - 1, Math.max(0, Math.round((1f - v) * (image.getHeight() - 1))));
                var sx = Math.min(image.getWidth() - 1, x * image.getWidth() / 256);
                abgr = image.getPixelRGBA(sx, sy);
            } else {
                abgr = eval(fallback, x / 255f);
            }
            atlas.setPixelRGBA(x, y, abgr);
        }
    }

    private static int eval(float[][] points, float u) {
        var i = 0;
        while (i < points.length - 2 && u > points[i + 1][0]) {
            i++;
        }
        var a = points[i];
        var b = points[i + 1];
        var t = Math.max(0f, Math.min(1f, (u - a[0]) / Math.max(b[0] - a[0], 1e-6f)));
        var r = (int)(255 * (a[1] + (b[1] - a[1]) * t) + 0.5f);
        var g = (int)(255 * (a[2] + (b[2] - a[2]) * t) + 0.5f);
        var bl = (int)(255 * (a[3] + (b[3] - a[3]) * t) + 0.5f);
        var al = (int)(255 * (a[4] + (b[4] - a[4]) * t) + 0.5f);
        return al << 24 | bl << 16 | g << 8 | r;
    }

    /**
     * A GL texture of the image (render thread), set up as vanilla's DynamicTexture did (RGBA, one level, linear
     * filtering, clamped edges; left bound on the active unit through GlStateManager), without its CPU copy: the image
     * is closed right after the upload.
     */
    static GlTexture upload(NativeImage image) {
        return upload(image, GL11.GL_RGBA8);
    }

    /**
     * {@link #upload(NativeImage)} stored as {@code internalFormat}: GL_RGBA8, or GL_RG8 / GL_R8 for an image whose
     * shader reads only red and green / only red (the GPU keeps just those channels, exactly: a half / a quarter of the
     * memory).
     */
    static GlTexture upload(NativeImage image, int internalFormat) {
        return upload(image, internalFormat, false);
    }

    /**
     * {@link #upload(NativeImage, int)}, with a full mip chain (glGenerateMipmap, trilinear) when {@code mipmapped}:
     * for a texture the shader minifies a lot and samples with explicit gradients (the iris matcap: a 256² sphere drawn
     * over an iris a few pixels wide sparkled when one texel per pixel was picked).
     */
    static GlTexture upload(NativeImage image, int internalFormat, boolean mipmapped) {
        try {
            var w = image.getWidth();
            var h = image.getHeight();
            var levels = mipmapped ? 31 - Integer.numberOfLeadingZeros(Math.max(Math.max(w, h), 1)) : 0;
            var id = TextureUtil.generateTextureId();
            try {
                if (internalFormat == GL11.GL_RGBA8) {
                    TextureUtil.prepareImage(id, levels, w, h); // binds it: storage of levels 0..levels
                } else { // as prepareImage, in another format
                    GlStateManager._bindTexture(id);
                    GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, levels);
                    GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD, 0);
                    GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD, levels);
                    GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_LOD_BIAS, 0.0F);
                    for (var level = 0; level <= levels; level++) {
                        GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, level, internalFormat, Math.max(1, w >> level),
                            Math.max(1, h >> level), 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, null);
                    }
                }
                image.upload(0, 0, 0, false); // RGBA texels; GL keeps the channels of the internal format
                if (levels > 0) {
                    GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                }
                RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                    levels > 0 ? GL11.GL_LINEAR_MIPMAP_LINEAR : GL11.GL_LINEAR);
                RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                RenderSystem.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            } catch (RuntimeException failure) {
                GlObjects.deleteTexture(id);
                throw failure;
            }
            var texelBytes = internalFormat == GL30.GL_R8 ? 1 : internalFormat == GL30.GL_RG8 ? 2 : 4;
            var bytes = 0L;
            for (var level = 0; level <= levels; level++) {
                bytes += (long)Math.max(1, w >> level) * Math.max(1, h >> level) * texelBytes;
            }
            return new GlTexture(id, bytes);
        } finally {
            image.close();
        }
    }
}
