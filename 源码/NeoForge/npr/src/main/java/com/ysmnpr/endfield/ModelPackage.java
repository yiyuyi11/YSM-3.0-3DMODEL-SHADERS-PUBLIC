package com.ysmnpr.endfield;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * One model's NPR package on the GPU: its lookup textures, the face/iris/overlay-card rectangles in YSM's atlas (atlas
 * uv) and its material parameters. YSM packs every material texture affinely into one atlas (atlasUV = (region.xy +
 * uv * region.wh) / atlasSize, no rotation), so the face SDF/mask/highlight, the iris matcap and the OverlayShadow
 * cards are addressed through those rectangles, which the importer computed (ModelPackageData). {@link #generic} is
 * the look of a model without a package: procedural ramps, generic material values, no LUT/SDF/highlight/matcap or
 * overlay layers.
 */
final class ModelPackage {
    /**
     * One OverlayShadow material on a card (HGRP/CharacterNPR_OverlayShadow), drawn in package order.
     *
     * @param cardUv the card's own 0..1 uv rectangle in atlas uv (x, y, w, h)
     * @param texture _BaseMap GL texture
     * @param baseColor _BaseColor rgba
     * @param useGrayAsAlpha _UseGrayAsAlpha (alpha = lerp(texture alpha, texture red, this))
     * @param stencilRef _ShadowOverIris, the stencil reference compared under read mask 20 (4: skin/face/hair
     *     receivers, 20: iris/brow receivers)
     * @param disableDrawUnderHair _DisableDrawUnderHair; 0 suppresses the layer where hair is the receiver
     * @param angleRange _ShadowAngleRange (Unity metres, applied as blocks)
     */
    record Overlay(String card, float[] cardUv, int texture, float[] baseColor, float useGrayAsAlpha, int stencilRef,
        boolean disableDrawUnderHair, float angleRange) {
    }

    /**
     * Generic material values for parameters a package does not set (HGRP CharacterNPR-style defaults; a package
     * carries the model's own): per surface class [smoothness, specular, shadowColorBrightness,
     * shadowColorSaturation], edge tint, hair anisotropy, outline per class (skin, face, hair, cloth).
     */
    private static final Map<String, float[]> GENERIC = new LinkedHashMap<>();

    static {
        GENERIC.put("skin", new float[] {0.25f, 0.5f, 0.55f, 1.4f});
        GENERIC.put("face", new float[] {1f, 0f, 0.55f, 1.4f});
        GENERIC.put("hair", new float[] {0.7f, 0f, 0.6f, 1f});
        GENERIC.put("cloth", new float[] {0.4f, 0.5f, 0.5f, 1f});
        GENERIC.put("eye", new float[] {0f, 0f, 0.55f, 1.4f});
        GENERIC.put("skinRimOffScale", new float[] {1f});
        GENERIC.put("faceSkinRimOffScale", new float[] {1f});
        GENERIC.put("faceRimOffScale", new float[] {1f});
        GENERIC.put("sdfRimColor", new float[] {0.65f, 0.4f, 0.42f});
        GENERIC.put("hairAniso", new float[] {0.5f, 3f, 1f, 0f});
        GENERIC.put("hairSpecMask", new float[] {0.5f, 1f});
        GENERIC.put("hairAniso2", new float[] {-0.02f, 0.5f});
        GENERIC.put("hairAnisoColor2", new float[] {0.2f, 0.2f, 0.1f});
        GENERIC.put("outlineWidth", new float[] {0.6f, 0.5f, 0.5f, 0.6f});
        GENERIC.put("outlineOffsetZ", new float[] {0f, 0.75f, 0.01f, 0.02f});
        GENERIC.put("outlineColorSkinCloth", new float[] {0.5f, 1.5f, 0.35f, 1.5f});
        GENERIC.put("outlineColorHairEye", new float[] {0.8f, 1f, 0.5f, 1.5f});
    }

    /** Decoded off the render thread; {@link #upload} turns it into a package on the render thread. */
    record Decoded(ModelPackageData.Parsed parsed, NativeImage ramps, Map<String, NativeImage> images,
        @Nullable NprMaps.Composite maps) {
        void close() {
            ramps.close();
            images.values().forEach(NativeImage::close);
            if (maps != null) {
                maps.close();
            }
        }
    }

    final String label;
    @Nullable
    final float[] faceUv;
    @Nullable
    final float[] irisUv;
    /**
     * Atlas uv rectangles of the package's eye-white layers ({@code sclera}), at most {@link #SCLERA_SLOTS}: shaded as
     * a package's separate eye-white layers (npr_character.fsh separateSclera; Endfield's painted sclera is face).
     */
    final List<float[]> scleraUv;
    /** The shader's ScleraRect0..5. */
    static final int SCLERA_SLOTS = 6;
    final float[] highlightVector;
    final float[] matcapColor;
    final float matcapNormalScale;
    final List<Overlay> overlays;
    // shading (uniform order as NprRenderer sets them)
    final float[] skin, face, hair, cloth, eye, sdfRimColor, hairAniso, hairSpecMask, hairAniso2, hairAnisoColor2,
        outlineWidth, outlineOffsetZ, outlineColorSkinCloth, outlineColorHairEye;
    final float skinRimOffScale, faceSkinRimOffScale, faceRimOffScale;
    // GL textures, 0 = absent
    final int ramps, lut, sdf, sdfMask, highlight, matcap;
    /** The per-material maps and table (NprMaps), null without {@code materials}. */
    @Nullable
    final NprMaps maps;
    /** The package sets hairSpecMask: its x is the gloss stand-in instead of the hairGlossFallback config. */
    final boolean hairGlossSet;
    /** NormalOutline: the largest per-material _OutlineWidth of {@code materials} (0 without), for the scissor margin. */
    final float maxMaterialOutlineWidth;
    /** The model has sheer cloth (the importer's {@code sheer}): it gets the sheerFabric pass. */
    final boolean sheer;
    /**
     * Stockings (the class map's stocking class, Endfield's _SILK_STOCKINGS normal branch, npr_silk.glsl): the
     * package's {@code silkStockings} values over {@link #SILK} (rows: SilkSpec, SilkAffect without its switch,
     * SilkDryColor, SilkWetColor) and the skin under them ({@code stocking_skin}, sRGB; {@link #STOCKING_SKIN}).
     */
    final float[] silkSpec, silkAffect, silkDry, silkWet, stockingSkin;
    /** The package's own silkStockings values, for the log. */
    final int silkOverrides;
    /**
     * Endfield's own stockings (m_actor_pelica_cloth_04, normal branch: black, MaxAffect 0.9; ardelia cloth_04 and
     * seraph cloth_03 differ in colour, SpecularInt and AnisoDirection only), the defaults of every model.
     */
    static final Map<String, float[]> SILK = Map.of("_SilkStockingsDryColor", new float[] {1f, 1f, 1f},
        "_SilkStockingsWetColor", new float[] {1f, 1f, 1f}, "_SilkStockingsColor", new float[] {0f, 0f, 0f, 1f},
        "_SilkStockingsSpecularInt", new float[] {0.0528f}, "_SilkStockingsSpecularFalloff", new float[] {0f},
        "_SilkStockingsSpecularMinAtMinWetness", new float[] {1f}, "_SilkStockingsMinAffect", new float[] {0.55f},
        "_SilkStockingsMaxAffect", new float[] {0.9f}, "_SilkStockingsAnisoDirection", new float[] {-1f});
    /** A light anime skin tone (sRGB), the skin under stockings of a package that measured none. */
    static final float[] STOCKING_SKIN = {0.98f, 0.87f, 0.8f};
    private final Map<String, ModelPackageData.Material> materials;
    private final float[] atlas;
    private final List<GlTexture> owned;
    /**
     * GPU memory: lookup textures, ramp atlas, per-material map layers (every mipmap level) and tiled sheet; less once
     * the layers' BC7 copy replaced their RGBA8 upload ({@link #takeMapsUpgrade}).
     */
    long gpuBytes;

    private ModelPackage(String label, ModelPackageData.Parsed p, Map<String, Integer> files, int ramps,
        List<GlTexture> owned, @Nullable NprMaps maps) {
        this.label = label;
        this.owned = owned;
        this.ramps = ramps;
        this.maps = maps;
        gpuBytes = owned.stream().mapToLong(t -> t.bytes).sum() + (maps != null ? maps.gpuBytes : 0L);
        hairGlossSet = p.shading().containsKey("hairSpecMask");
        materials = p.materials();
        atlas = p.atlas();
        sheer = p.sheer();
        var silk = p.silkStockings();
        silkSpec = new float[] {silk(silk, "_SilkStockingsSpecularInt", 0), silk(silk, "_SilkStockingsSpecularFalloff",
            0), silk(silk, "_SilkStockingsSpecularMinAtMinWetness", 0), silk(silk, "_SilkStockingsMinAffect", 0)};
        silkAffect = new float[] {silk(silk, "_SilkStockingsMaxAffect", 0), silk(silk, "_SilkStockingsAnisoDirection", 0),
            silk(silk, "_SilkStockingsColor", 3)};
        silkDry = new float[] {silk(silk, "_SilkStockingsDryColor", 0), silk(silk, "_SilkStockingsDryColor", 1),
            silk(silk, "_SilkStockingsDryColor", 2)};
        silkWet = new float[] {silk(silk, "_SilkStockingsWetColor", 0), silk(silk, "_SilkStockingsWetColor", 1),
            silk(silk, "_SilkStockingsWetColor", 2)};
        silkOverrides = silk.size();
        stockingSkin = p.stockingSkin() != null ? p.stockingSkin() : STOCKING_SKIN;
        maxMaterialOutlineWidth = (float)materials.values().stream().map(m -> m.params().get("_OutlineWidth"))
            .filter(v -> v != null && v.length > 0).mapToDouble(v -> v[0]).max().orElse(0.0);

        lut = texture(p, files, "skinLut");
        sdf = texture(p, files, "face.sdf");
        sdfMask = texture(p, files, "face.sdfMask");
        highlight = texture(p, files, "face.highlight");
        matcap = texture(p, files, "iris.matcap");
        faceUv = p.faceRect() != null ? uv(p.faceRect(), p.atlas()) : null;
        irisUv = p.irisRect() != null ? uv(p.irisRect(), p.atlas()) : null;
        var sclera = new ArrayList<float[]>();
        for (var r : p.sclera()) {
            if (sclera.size() == SCLERA_SLOTS) {
                EndfieldNpr.LOG.warn("Endfield NPR: {} lists {} eye-white rectangles; the shader takes the first {}",
                    label, p.sclera().size(), SCLERA_SLOTS);
                break;
            }
            sclera.add(uv(r, p.atlas()));
        }
        scleraUv = List.copyOf(sclera);
        highlightVector = p.highlightVector() != null ? p.highlightVector() : new float[] {0f, 0f, 1f};
        matcapColor = p.matcapColor() != null ? p.matcapColor() : new float[] {1f, 1f, 1f, 1f};
        matcapNormalScale = p.matcapNormalScale();
        var layers = new ArrayList<Overlay>();
        for (var o : p.overlays()) {
            layers.add(new Overlay(o.card(), uv(o.cardRect(), p.atlas()), files.getOrDefault(o.texture(), 0),
                o.baseColor(), o.useGrayAsAlpha(), o.stencilRef(), o.disableDrawUnderHair(), o.angleRange()));
        }
        overlays = List.copyOf(layers);
        skin = shading(p, "skin", 4);
        face = shading(p, "face", 4);
        hair = shading(p, "hair", 4);
        cloth = shading(p, "cloth", 4);
        eye = shading(p, "eye", 4);
        sdfRimColor = shading(p, "sdfRimColor", 3);
        hairAniso = shading(p, "hairAniso", 4);
        hairSpecMask = shading(p, "hairSpecMask", 2);
        hairAniso2 = shading(p, "hairAniso2", 2);
        hairAnisoColor2 = shading(p, "hairAnisoColor2", 3);
        outlineWidth = shading(p, "outlineWidth", 4);
        outlineOffsetZ = shading(p, "outlineOffsetZ", 4);
        outlineColorSkinCloth = shading(p, "outlineColorSkinCloth", 4);
        outlineColorHairEye = shading(p, "outlineColorHairEye", 4);
        skinRimOffScale = shading(p, "skinRimOffScale", 1)[0];
        faceSkinRimOffScale = shading(p, "faceSkinRimOffScale", 1)[0];
        faceRimOffScale = shading(p, "faceRimOffScale", 1)[0];
    }

    /**
     * Render thread, every frame: the per-material layers' BC7 copy in place of their RGBA8 upload once it is encoded
     * ({@link NprMaps#takeUpgrade}); true when that happened (the GPU bytes changed).
     */
    boolean takeMapsUpgrade() {
        if (maps == null || !maps.takeUpgrade()) {
            return false;
        }
        gpuBytes = owned.stream().mapToLong(t -> t.bytes).sum() + maps.gpuBytes;
        return true;
    }

    /** Component {@code i} of a _SilkStockings value: the package's when it has that many, else Endfield's. */
    private static float silk(Map<String, float[]> values, String name, int i) {
        var value = values.get(name);
        return value != null && value.length > i ? value[i] : SILK.get(name)[i];
    }

    boolean hasSdf() {
        return faceUv != null && sdf != 0 && sdfMask != 0;
    }

    boolean hasHighlight() {
        return faceUv != null && highlight != 0;
    }

    boolean hasMatcap() {
        return irisUv != null && matcap != 0;
    }

    /**
     * Images of a parsed package decoded, and its ramp atlas built (any thread). {@code packageZip} (the package as
     * stored) keys the per-material map cache ({@link NprMapCache}), built with {@code settings}; {@code label} names
     * the model in the log.
     */
    static Decoded decode(ModelPackageData.Parsed parsed, byte[] packageZip, String label,
        NprMapCache.Settings settings) throws IOException {
        var images = new HashMap<String, NativeImage>();
        try {
            for (var file : new java.util.TreeSet<>(parsed.textures().values())) {
                images.put(file, image(parsed.files().get(file)));
            }
            for (var overlay : parsed.overlays()) {
                if (!images.containsKey(overlay.texture())) {
                    images.put(overlay.texture(), image(parsed.files().get(overlay.texture())));
                }
            }
            var ramps = new HashMap<String, NativeImage>();
            for (var name : ModelPackageData.RAMPS) {
                var file = parsed.textures().get("ramp." + name);
                if (file != null) {
                    ramps.put(name, images.get(file));
                }
            }
            var cloth = parsed.shading().getOrDefault("cloth", GENERIC.get("cloth"));
            var rampAtlas = NprTextures.rampAtlas(ramps, cloth[0]);
            NprMaps.Composite maps = null;
            if (!parsed.materials().isEmpty()) {
                try {
                    maps = NprMapCache.build(parsed, packageZip, settings, NprMapCache.directory(), label);
                } catch (IOException | RuntimeException failure) {
                    rampAtlas.close();
                    throw failure;
                }
            }
            return new Decoded(parsed, rampAtlas, images, maps);
        } catch (IOException | RuntimeException failure) {
            images.values().forEach(NativeImage::close);
            throw failure;
        }
    }

    /**
     * Decodes a PNG from a malloc'd buffer. NativeImage.read(byte[]) copies into LWJGL's thread stack (64 KB), which a
     * face SDF (~270 KB) overflows ("Out of stack space").
     */
    static NativeImage image(byte[] png) throws IOException {
        var buffer = org.lwjgl.system.MemoryUtil.memAlloc(png.length);
        try {
            buffer.put(png).flip();
            return NativeImage.read(buffer);
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(buffer);
        }
    }

    /**
     * GL textures of a decoded package (render thread). Every image of it is closed here (uploaded ones right after
     * their upload, the ramp sources with the rest): no CPU copy stays.
     */
    static ModelPackage upload(String label, Decoded decoded) {
        var owned = new ArrayList<GlTexture>();
        try {
            var ramps = NprTextures.upload(decoded.ramps());
            owned.add(ramps);
            var files = new HashMap<String, Integer>();
            // ramp images were read into the atlas; textures are made of the files other roles and the overlays use
            var roles = new HashMap<String, java.util.Set<String>>();
            decoded.parsed().textures().forEach((role, file) -> {
                if (!role.startsWith("ramp.")) {
                    roles.computeIfAbsent(file, f -> new java.util.HashSet<>()).add(role);
                }
            });
            decoded.parsed().overlays().forEach(o -> roles.computeIfAbsent(o.texture(),
                f -> new java.util.HashSet<>()).add("overlay"));
            for (var e : decoded.images().entrySet()) {
                var used = roles.get(e.getKey());
                if (used != null) {
                    // npr_character.fsh reads the face SDF's red and green only: RG8, half the memory, same values; the
                    // iris matcap with mipmaps (sampled with explicit gradients: an iris a few pixels wide minifies it)
                    var texture = NprTextures.upload(e.getValue(), used.equals(java.util.Set.of("face.sdf"))
                        ? org.lwjgl.opengl.GL30.GL_RG8 : org.lwjgl.opengl.GL11.GL_RGBA8,
                        used.equals(java.util.Set.of("iris.matcap")));
                    owned.add(texture);
                    files.put(e.getKey(), texture.id);
                }
            }
            var maps = decoded.maps() != null ? NprMaps.upload(decoded.maps()) : null;
            return new ModelPackage(label, decoded.parsed(), files, ramps.id, List.copyOf(owned), maps);
        } catch (RuntimeException failure) {
            owned.forEach(GlTexture::close);
            throw failure;
        } finally {
            decoded.close(); // the ramp sources, and whatever a failure left (closing twice is harmless)
        }
    }

    /** The look of a model without a package (render thread). */
    static ModelPackage generic() {
        var atlas = NprTextures.upload(NprTextures.rampAtlas(Map.of(), GENERIC.get("cloth")[0]));
        return new ModelPackage("generic", ModelPackageData.EMPTY, Map.of(), atlas.id, List.of(atlas), null);
    }

    /** Hands every texture to the delete queue (GlTexture: deleted one frame later). */
    void close() {
        owned.forEach(GlTexture::close);
        if (maps != null) {
            maps.close();
        }
    }

    /** Every {@code materials} entry by glTF material name, in profile order. */
    Map<String, ModelPackageData.Material> materials() {
        return materials;
    }

    /** A {@code materials} entry by glTF material name, or null. */
    @Nullable
    ModelPackageData.Material material(String name) {
        return materials.get(name);
    }

    /** A number of a material's Unity parameters (first component), or {@code fallback}. */
    float param(String material, String name, float fallback) {
        var m = materials.get(material);
        var v = m != null ? m.params().get(name) : null;
        return v != null && v.length > 0 ? v[0] : fallback;
    }

    /** A colour of a material's Unity parameters ([r, g, b, a] as stored, gamma space), or {@code fallback}. */
    float[] color(String material, String name, float[] fallback) {
        var m = materials.get(material);
        var v = m != null ? m.params().get(name) : null;
        return v != null && v.length >= 4 ? v : fallback;
    }

    /** A material's atlas rectangle in atlas uv (x, y, w, h), or null. */
    @Nullable
    float[] materialUv(String material) {
        var m = materials.get(material);
        return m != null ? uv(m.rect(), atlas) : null;
    }

    private static int texture(ModelPackageData.Parsed p, Map<String, Integer> files, String role) {
        var file = p.textures().get(role);
        return file != null ? files.getOrDefault(file, 0) : 0;
    }

    private static float[] shading(ModelPackageData.Parsed p, String name, int n) {
        var value = p.shading().get(name);
        var fallback = GENERIC.get(name);
        var out = new float[Math.max(n, 4)];
        for (var i = 0; i < n; i++) {
            out[i] = value != null && i < value.length ? value[i] : fallback[i];
        }
        return out;
    }

    private static float[] uv(float[] r, float[] atlas) {
        return new float[] {r[0] / atlas[0], r[1] / atlas[1], r[2] / atlas[0], r[3] / atlas[1]};
    }
}
