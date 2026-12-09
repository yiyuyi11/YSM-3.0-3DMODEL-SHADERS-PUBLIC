const saturate = value => Math.min(1, Math.max(0, value));
const mix = (first, second, weight) => first + (second - first) * weight;

export function evaluateSilk(input, material) {
    const {
        wetness, normalDotView, perceptualRoughness, baseTextureAlpha,
        baseTintAlpha, albedo, shadowAlbedo, mask,
    } = input;
    const {
        dryColor, wetColor, color, minAffect, maxAffect, specularIntensity,
        specularFalloff, specularMinAtMinWetness, specularValue,
        advanced, anisoDirection, albedoAffectType,
    } = material;

    const useMask = advanced > 0.5;
    if (useMask && mask == null) {
        throw new Error("The advanced fabric branch requires a linear RGBA mask.");
    }

    const tintedAlpha = baseTextureAlpha * baseTintAlpha;
    const alphaInput = useMask
        ? 1 + mix(tintedAlpha, mask[3], wetness)
        : 1 + tintedAlpha;
    const coverage = saturate(alphaInput - color[3]);
    const viewFactor = Math.min(1, (1.05 - saturate(normalDotView)) ** (2 * coverage));
    const colorWeight = mix(minAffect, maxAffect, viewFactor);
    const fabricTint = dryColor.slice(0, 3).map((dry, channel) =>
        mix(dry, wetColor[channel], wetness));
    const applyFabric = source => source.map((value, channel) =>
        mix(value * fabricTint[channel], color[channel], colorWeight));

    const roughness = useMask
        ? mix(perceptualRoughness, 1 - mask[2], wetness)
        : perceptualRoughness;
    const anisotropy = useMask
        ? Math.min(0.95, Math.max(-0.95, 2 * mask[1] - 1))
        : -mix(anisoDirection, 0.5, saturate(tintedAlpha * 0.5));
    const alpha = Math.max(roughness ** 2, 1 / 128);
    const anisotropyWeight = anisotropy * (1 - saturate(coverage * specularFalloff));
    const silkSpecular = specularIntensity * mix(specularMinAtMinWetness, 1, wetness);

    return {
        albedo: applyFabric(albedo),
        shadowAlbedo: applyFabric(shadowAlbedo),
        coverage,
        roughness,
        anisotropicRoughness: [alpha * (1 - anisotropyWeight), alpha * (1 + anisotropyWeight)],
        silkSpecular: useMask ? silkSpecular * mask[0] : silkSpecular,
        specularValue,
        albedoAffectType,
    };
}
