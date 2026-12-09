// Endfield's _SILK_STOCKINGS cloth material (HGRP/CharacterNPR pixel programs 562, 695-697, 887, 1020-1022, 1212,
// 1345-1347; parameters in cb6[15..20]): the material intermediates as the reference
// evaluate-silk.mjs gives them (tools/silk/; tools/silk_check.mjs checks a line-by-line CPU mirror of nprSilk against
// that reference). Import with
//   #moj_import <endfield_npr:npr_silk.glsl>
//
// W wetness, A base texture alpha x tint alpha, P perceptual roughness, C _SilkStockingsColor:
//   S = saturate(1 + A - C.a)                      (advanced: 1 + mix(A, mask.a, W))
//   F = min(1, (1.05 - saturate(N.V))^(2 S)),  K = mix(MinAffect, MaxAffect, F),  T = mix(DryColor, WetColor, W)
//   albedo = mix(albedo x T, C.rgb, K), shadow albedo the same
//   D = -mix(AnisoDirection, 0.5, saturate(A / 2))   (advanced: clamp(2 mask.g - 1, -0.95, 0.95))
//   alpha = max(P^2, 1/128) x (1 -/+ D (1 - saturate(S x SpecularFalloff)))   (advanced: P = mix(P, 1 - mask.b, W))
//   additional specular = SpecularInt x mix(SpecularMinAtMinWetness, 1, W)    (advanced: x mask.r)
// The record leaves SpecularValue's place in the specular direction and the rain composition (RainWetMaskScale,
// AlbedoAffectType) unresolved; they are not used.

struct NprSilk {
    vec3 albedo;
    vec3 shadowAlbedo;
    float coverage;
    float roughness;
    vec2 anisoAlpha;   // GGX alpha along the tangent and along the bitangent
    float specular;    // the additional specular intensity
};

// spec: _SilkStockingsSpecularInt, _SilkStockingsSpecularFalloff, _SilkStockingsSpecularMinAtMinWetness,
// _SilkStockingsMinAffect; advanced (_SilkStockingsAdvance > 0.5) reads the _SilkStockingsMask texel
NprSilk nprSilk(float wetness, float NoV, float perceptualRoughness, float tintedAlpha, vec3 albedo,
                vec3 shadowAlbedo, vec3 dryColor, vec3 wetColor, vec3 color, float colorAlpha, vec4 spec,
                float maxAffect, float anisoDirection, bool advanced, vec4 mask) {
    float alphaInput = advanced ? 1.0 + mix(tintedAlpha, mask.a, wetness) : 1.0 + tintedAlpha;
    float coverage = clamp(alphaInput - colorAlpha, 0.0, 1.0);
    float viewFactor = min(1.0, pow(1.05 - clamp(NoV, 0.0, 1.0), 2.0 * coverage));
    float colorWeight = mix(spec.w, maxAffect, viewFactor);
    vec3 fabricTint = mix(dryColor, wetColor, wetness);
    NprSilk s;
    s.albedo = mix(albedo * fabricTint, color, colorWeight);
    s.shadowAlbedo = mix(shadowAlbedo * fabricTint, color, colorWeight);
    s.coverage = coverage;
    s.roughness = advanced ? mix(perceptualRoughness, 1.0 - mask.b, wetness) : perceptualRoughness;
    float anisotropy = advanced ? clamp(2.0 * mask.g - 1.0, -0.95, 0.95)
                                : -mix(anisoDirection, 0.5, clamp(tintedAlpha * 0.5, 0.0, 1.0));
    float alpha = max(s.roughness * s.roughness, 1.0 / 128.0);
    float weight = anisotropy * (1.0 - clamp(coverage * spec.y, 0.0, 1.0));
    s.anisoAlpha = vec2(alpha * (1.0 - weight), alpha * (1.0 + weight));
    float silk = spec.x * mix(spec.z, 1.0, wetness);
    s.specular = advanced ? silk * mask.r : silk;
    return s;
}
