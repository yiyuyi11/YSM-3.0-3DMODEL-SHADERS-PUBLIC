package com.elfmcys.ysm.format.parser;

import java.util.regex.Pattern;

/**
 * Opacity of see-through materials that MMD-family files leave nearly opaque. Wuthering Waves draws its veils and
 * gauze ({@code MI_Alpha*}, {@code MI_Transparent*}) with a translucent shader; the PMX rips keep only the diffuse
 * texture, whose alpha the modders often set close to opaque (莉莉's veil, MI_Alpha1: 235 of 255 over 93% of its
 * texels). TextureAtlas dithers alpha below 230 into partial coverage and endfield_npr's sheerFabric draws that
 * blended, but at 92% the veil counted as opaque and looked solid. Such materials get {@link #SHEER_OPACITY} times their
 * file opacity (TextureAtlas multiplies the texture's alpha by it), so the veil comes out at about half.
 * humanoid.json "material_alpha" sets a material's opacity outright (0..1, by material name) and wins over the rule.
 */
final class MaterialOpacity {
    /** Wuthering Waves material names drawn with the game's translucent shader. */
    static final Pattern SHEER_NAME = Pattern.compile("(?i)^MI_(?:Alpha|Transparent)[0-9]*\\+?$");
    /** Factor on the file opacity of a {@link #SHEER_NAME} material. */
    static final float SHEER_OPACITY = 0.55f;

    private MaterialOpacity() {}

    /** Applies the rule and the overrides to the source's materials; returns how many changed. */
    static int apply(HumanoidSource source) {
        var changed = 0;
        var log = new StringBuilder();
        for (var i = 0; i < source.materials.size(); i++) {
            var material = source.materials.get(i);
            var override = source.materialAlpha.get(material.name());
            var alpha = override != null ? override.floatValue()
                : SHEER_NAME.matcher(material.name()).matches() ? material.a() * SHEER_OPACITY : material.a();
            if (alpha == material.a()) {
                continue;
            }
            source.materials.set(i, new HumanoidSource.Material(material.name(), material.texture(), material.r(),
                material.g(), material.b(), alpha, material.alphaMode(), material.cutoff(), material.outline()));
            log.append(changed == 0 ? "" : ", ").append(material.name()).append(' ').append(material.a())
                .append(" -> ").append(alpha).append(override != null ? " (humanoid.json)" : "");
            changed++;
        }
        if (changed > 0) {
            System.out.println("[YSM] material opacity: " + log);
        }
        return changed;
    }
}
