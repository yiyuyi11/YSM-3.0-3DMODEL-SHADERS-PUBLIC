// sheerFabric: the coverage rule shared by the body and sheer passes (npr_character.fsh) and a sheer model's gbuffer depth
// prepass (raw/npr_depth.fsh, Mode 2; RawGl inlines this file there). Import with
//   #moj_import <endfield_npr:npr_sheer.glsl>
//
// YSM's TextureAtlas bakes partial alpha into binary coverage with a 4 x 4 ordered dither (a screen door of the same
// density); any 4 x 4 window of the pattern holds each threshold once, so the mean alpha of the window around the texel
// gives the cloth's own alpha back to 1/16. The window slides with the texel, so alpha that varies over the cloth varies
// smoothly instead of in 4-texel steps. Mip level 2 (YSM uploads model textures with mipmaps) is the mean of the texel's
// aligned 4 x 4 block: where that block is opaque, the 16 fetches are skipped.

// from this coverage a cloth or hair texel of a sheer model is opaque (the body pass draws it); below it the sheer pass
// blends it at its coverage
const float NPR_SHEER_OPAQUE = 0.9;

// the texel's aligned 4 x 4 block is opaque at mip level 2 (nprDitherCoverage is 1 there)
bool nprDitherBlockOpaque(sampler2D atlas, vec2 uv) {
    return textureLod(atlas, uv, 2.0).a > 0.999;
}

// the source alpha of the dithered texel: the mean alpha of the 4 x 4 window around it
float nprDitherCoverage(sampler2D atlas, vec2 uv) {
    if (nprDitherBlockOpaque(atlas, uv)) {
        return 1.0;
    }
    ivec2 size = textureSize(atlas, 0);
    ivec2 o = clamp(ivec2(uv * vec2(size)) - ivec2(2), ivec2(0), size - ivec2(4));
    float sum = 0.0;
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            sum += texelFetch(atlas, o + ivec2(x, y), 0).a;
        }
    }
    return sum / 16.0;
}

// the dither's source alpha at uv, to 1/16, smooth across texels: the 4 x 4 window means of the texel corners around uv,
// bilinear. A window over texels k - 2 .. k + 1 is centred on the corner k (nprDitherCoverage's window, the texel's
// own, sits half a texel off its centre); one 5 x 5 fetch (eyeFilter's eye layers, npr_eyebrow.glsl nprEyeTexel)
float nprDitherAlpha(sampler2D atlas, vec2 uv) {
    ivec2 size = textureSize(atlas, 0);
    vec2 st = uv * vec2(size);
    ivec2 k = ivec2(floor(st));
    vec2 f = st - vec2(k);
    float w00 = 0.0;
    float w10 = 0.0;
    float w01 = 0.0;
    float w11 = 0.0;
    for (int y = 0; y < 5; y++) {
        float r0 = 0.0; // texels k.x - 2 .. k.x + 1 of this row
        float r1 = 0.0; // texels k.x - 1 .. k.x + 2
        for (int x = 0; x < 5; x++) {
            float a = texelFetch(atlas, clamp(k + ivec2(x - 2, y - 2), ivec2(0), size - ivec2(1)), 0).a;
            r0 += x < 4 ? a : 0.0;
            r1 += x > 0 ? a : 0.0;
        }
        w00 += y < 4 ? r0 : 0.0;
        w10 += y < 4 ? r1 : 0.0;
        w01 += y > 0 ? r0 : 0.0;
        w11 += y > 0 ? r1 : 0.0;
    }
    return mix(mix(w00, w10, f.x), mix(w01, w11, f.x), f.y) / 16.0;
}
