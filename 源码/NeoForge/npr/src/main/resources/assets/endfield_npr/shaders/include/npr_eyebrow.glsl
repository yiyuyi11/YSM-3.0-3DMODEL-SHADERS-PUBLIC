// Endfield NPR: iris parallax and colour terms, the iris rectangles, brows through the bangs, cloth parallax
// (EyeBrow.java). Imported by npr_character.fsh after its uniforms and npr_maps.glsl (PropMaps' per-material maps and
// parameters).
//
// Iris (HGRP/CharacterNPR_Eye; ue5ref Shaders/Stages/Eye.ush):
//   parallax  E 137-184 / Eye.ush 65-80: c = fract(uv) - .5, w = smoothstep(sat((.25 - c.c) * 5)),
//             irisUV = uv - normalize(V_tangent).xy * _ParallaxScale * (1, .25) * w. No texture: the eye programs bind
//             no _ParallaxTex (every _ParallaxTex is on CharacterNPR cloth, see below).
//   colour    E 720-733 / Eye.ush 185-190, H = sat(_EyeHighLight) (1 on irises, 0 on brows):
//             bright = iris * .96 * ((1 - o H) + _EyeHighLightColor o H) * lerp(1, (1 - a) + _EyeScatteringColor a, H)
//             o = c.c >= .25 (outside the iris circle), a = _BaseMap.a * _BaseColor.a (E 620-621: r15.w). The dark
//             base (Grade of the unmultiplied iris, Eye.ush 193) is not multiplied.
//   The eye's tangent frame: YSM has no tangents; it is rebuilt per pixel from the screen derivatives of the view
//   position and the atlas uv (the cotangent frame, as ue5ref EFL_UVBasis does without an authored basis). Pelica's
//   two irises share one uv square mirrored in u (left eye u along +x, right eye along -x), which a fixed head frame
//   gets wrong for one eye.
//
// Brows through the bangs (_HairBrowMask; EndfieldCharacterPass.usf:472-477, Stages/Hair.ush:858): the game clips the
// hair where the brow/iris PreZ wrote its stencil (_PreZStencilRefOption 52) and _HairBrowMask.r < threshold, on
// hair materials with _DrawUnderBrow = 1. Here: the body pass writes a "masked hair" receiver code for such hair texels
// (RECEIVER_MASKED_HAIR, decodes as k = 4 everywhere else); a second pass (BrowReveal.z = 1, FULL tier) redraws the
// eye-material quads pulled toward the camera (npr_character.vsh, BrowRevealPull) with LEQUAL and no depth write, and
// keeps only fragments of eye texels over masked hair.
//
// Cloth parallax (HGRP/CharacterNPR, _UseParallax = 1; ~/ysm/npr/work/Gens2/Gens2_14753404.glsl): a parallax-occlusion
// march of _ParallaxTex.x in its tiled uv (586-636: n = min(_ParallaxMarchNum, 20) layers, per-layer step
// -V_t.xy / max(V_t.z, .001) * _ParallaxScale / n, first hit where layer depth < h, n + 1 tries), the linear
// interpolation between the last two layers and a final sample (1597-1607), then an unlit addition
// c += h * _ParallaxColor.rgb * a * premul (2061-2069; a = _BaseMap.a * _BaseColor.a, premul = 1 - p + a p with
// p = _AlphaPremultiply). The tangent view uses the vertex normal (_ParallaxUseNormal needs a normal map).
#moj_import <endfield_npr:npr_sheer.glsl>

uniform vec4 IrisParams;     // x _ParallaxScale, y sat(_EyeHighLight), z _BaseColor.a, w 1 = the iris has params
uniform vec3 IrisHighlight;  // _EyeHighLightColor.rgb
uniform vec3 IrisScatter;    // _EyeScatteringColor.rgb
uniform vec4 BrowReveal;     // x 1 = mark masked hair, y _HairBrowMaskThreshold, z 1 = reveal pass, w receiver samples
uniform sampler2DMS BrowReceiverMS; // multisampled receiver of the reveal pass; not a json sampler (EyeBrow.java)
uniform vec4 EyeRect0;       // atlas uv rectangles of the Eye-shader materials clear of the face rectangle, brows
uniform vec4 EyeRect1;       // excepted (the irises: iris_01, tangtang's iris_02), zw = 0: none
uniform vec4 EyeSparkle;     // x eyeHighlightMinPx, y eyeHighlightHalo, z eyeHighlightHaloPx, w irisBrightness
uniform vec4 IrisFilter;     // x 1 = the iris colour prefiltered (irisFilter), y its LOD bias (irisLodBias), z mip levels of
                             // the model's atlas texture below its base (NprRenderer: YSM uploads 0-4), w eyeFilter:
                             // 1 = imported eye texels prefiltered too (nprEyeTexel), 2 = and their dithered alpha drawn,
                             // 3 = and layers premultiplied by their alpha drawn as a glow (nprEyeGlow)
// the catchlights of a FULL character (Catchlights.java, raw uniforms; CatchCount 0 elsewhere): view-space centre and
// area-equivalent radius (blocks); atlas uv of the centre, reach (blocks: distance to the far rim of its eye's iris)
const int NPR_MAX_CATCH = 8;
uniform vec4 CatchPos[NPR_MAX_CATCH];
uniform vec4 CatchUv[NPR_MAX_CATCH];
uniform int CatchCount;
// FULL: the view-space iris disc centres, w = disc radius (Catchlights.java), for nprNearEyeball; EyeBallCount 0 else
uniform vec4 EyeBalls[2];
uniform int EyeBallCount;

// receiver value of hair under _HairBrowMask (R8 135/255 = 0.529; round(r * 8) = 4 like plain hair)
const float RECEIVER_MASKED_HAIR = 135.0 / 255.0;

bool nprInRect(vec2 uv, vec4 r) {
    return r.z > 0.0 && all(greaterThanEqual(uv, r.xy)) && all(lessThanEqual(uv, r.xy + r.zw));
}

// Iris texels: the profile's iris rectangle and the Eye-shader material rectangles clear of the face rectangle (brows
// excepted, EyeBrow.java) are EYE class whatever the class map says, and without one (HasClassMap = 0: the colour
// fallback never yields EYE), so eyeBrightness, the glow and the catchlights always reach the iris. The brows use
// face_01's texture in an atlas region of their own (YSM pelica.m7.face1): their table entry is EYE class.
bool nprEyeRectAt(vec2 atlasUv) {
    return nprInRect(atlasUv, EyeRect0) || nprInRect(atlasUv, EyeRect1)
        || (FaceFlags.w > 0.5 && nprInRect(atlasUv, IrisRect));
}

// The eye opening around an iris disc (where the eye whites are): within 2.6 disc radii across and 1.4 up or down of a
// disc centre (head frame). The brows lie above it; lashes inside it are dark. True without the CPU data (below FULL).
bool nprNearEyeball(vec3 pos) {
    if (EyeBallCount == 0) {
        return true;
    }
    for (int k = 0; k < 2; k++) {
        if (k >= EyeBallCount) {
            break;
        }
        vec3 d = pos - EyeBalls[k].xyz;
        float r = max(EyeBalls[k].w, 1e-4);
        float up = dot(d, HeadUp);
        float v = up / (1.4 * r);
        float h = length(d - HeadUp * up) / (2.6 * r);
        if (h * h + v * v < 1.0) {
            return true;
        }
    }
    return false;
}

// dP/du, dP/dv (unit length) of the surface at this pixel around normal n: derivatives in uniform control flow only
void nprUvFrame(vec3 pos, vec2 uv, vec3 n, out vec3 t, out vec3 b) {
    vec3 dp1 = dFdx(pos);
    vec3 dp2 = dFdy(pos);
    vec2 du1 = dFdx(uv);
    vec2 du2 = dFdy(uv);
    vec3 dp2perp = cross(dp2, n);
    vec3 dp1perp = cross(n, dp1);
    t = dp2perp * du1.x + dp1perp * du2.x;
    b = dp2perp * du1.y + dp1perp * du2.y;
    t = dot(t, t) > 1e-20 ? normalize(t) : vec3(0.0);
    b = dot(b, b) > 1e-20 ? normalize(b) : vec3(0.0);
}

// The parallaxed iris uv (0..1 in the iris rectangle), E 137-184, and the eye's frame t = dP/du, b = dP/dv (atlas uv,
// v top-down; E's shadeB is -b), 0 where the derivatives degenerate. Call unconditionally (derivatives).
vec2 nprIrisParallax(vec2 irisUv, vec3 pos, vec2 atlasUv, vec3 n, out vec3 t, out vec3 b) {
    nprUvFrame(pos, atlasUv, n, t, b);
    vec3 v = normalize(-pos);
    vec3 vt = normalize(vec3(dot(v, t), dot(v, b), max(dot(v, n), 1e-4)));
    vec2 c = fract(irisUv) - 0.5;
    float w = clamp((0.25 - dot(c, c)) * 5.0, 0.0, 1.0);
    w = w * w * (3.0 - 2.0 * w);
    return irisUv - vt.xy * IrisParams.x * vec2(1.0, 0.25) * w;
}

// The iris rectangle uv -> atlas uv, kept half an atlas texel inside the rectangle (never samples a neighbour)
vec2 nprIrisAtlasUv(vec2 irisUv, vec4 rect, vec2 atlasSize) {
    vec2 inset = 0.5 / (atlasSize * max(rect.zw, vec2(1e-6)));
    return rect.xy + clamp(irisUv, inset, 1.0 - inset) * rect.zw;
}

// One bilinear sample of the atlas (Sampler0) at mip `level`, by hand from its 4 texels (YSM's atlas is nearest within
// a level), clamped to the texels the atlas-uv rectangle `rect` covers at that level (no neighbouring region).
vec4 nprAtlasBilinear(vec2 uv, int level, vec4 rect) {
    vec2 size = vec2(textureSize(Sampler0, level));
    vec2 lo = floor(rect.xy * size);
    vec2 hi = max(lo, ceil((rect.xy + rect.zw) * size) - 1.0);
    vec2 st = clamp(uv * size - 0.5, lo, hi);
    vec2 i0 = floor(st);
    vec2 f = st - i0;
    ivec2 a = ivec2(i0);
    ivec2 b = ivec2(min(i0 + 1.0, hi));
    return mix(mix(texelFetch(Sampler0, a, level), texelFetch(Sampler0, ivec2(b.x, a.y), level), f.x),
               mix(texelFetch(Sampler0, ivec2(a.x, b.y), level), texelFetch(Sampler0, b, level), f.x), f.y);
}

// The LOD of the iris filter: the pixel's footprint (atlas-uv derivatives dx, dy) by its longer axis in level-0 texels,
// plus the LOD bias IrisFilter.y; 0 at magnification
float nprIrisLod(vec2 dx, vec2 dy) {
    vec2 size = vec2(textureSize(Sampler0, 0));
    float rho = max(length(dx * size), length(dy * size));
    return max(log2(max(rho, 1e-8)) + IrisFilter.y, 0.0);
}

// The atlas at uv prefiltered at LOD `lod` (nprIrisLod): trilinear between its mip levels by hand (nprAtlasBilinear,
// within the atlas-uv rectangle `rect`), and past the last level (IrisFilter.z) blended into the mean of a 4 x 4 grid of
// bilinear taps over the footprint (dx, dy)
vec4 nprAtlasFiltered(vec2 uv, vec2 dx, vec2 dy, vec4 rect, float lod) {
    float top = max(IrisFilter.z, 0.0);
    float l = min(lod, top);
    int l0 = int(floor(l));
    int l1 = min(l0 + 1, int(top));
    vec4 c = mix(nprAtlasBilinear(uv, l0, rect), nprAtlasBilinear(uv, l1, rect), l - float(l0));
    if (lod > top) {
        int lt = int(top);
        vec4 grid = vec4(0.0);
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                vec2 o = (vec2(i, j) + 0.5) * 0.25 - 0.5; // the tap's place in the pixel
                grid += nprAtlasBilinear(uv + dx * o.x + dy * o.y, lt, rect);
            }
        }
        c = mix(c, grid * 0.0625, min(lod - top, 1.0));
    }
    return c;
}

// irisFilter: the iris colour at atlas uv `uv`, prefiltered over the pixel's footprint (atlas-uv derivatives dx, dy):
// trilinear between the atlas's mip levels by the footprint's longer axis (LOD bias IrisFilter.y), and past the last
// level (YSM stops at 4: an iris a few pixels wide still covers several of its texels per pixel there) blended into the
// mean of a 4 x 4 grid of bilinear taps over the footprint. YSM's own sampling is nearest within a mip level, so a
// distant iris showed one texel per pixel, a different one with every sub-pixel move of the head, the camera or the
// parallax (the speckle).
vec4 nprIrisTexel(vec2 uv, vec2 dx, vec2 dy, vec4 rect) {
    return nprAtlasFiltered(uv, dx, dy, rect, nprIrisLod(dx, dy));
}

// eyeFilter (IrisFilter.w): an eye texel no package material describes (EYE class outside the package's material
// table: a PMX's or VRM's iris, eye white, highlight or overlay layer, such as Girls' Frontline 2's Eyes+ glow and
// catchlights over its Eyes) at atlas uv `uv`. rgb (with `colour`, else 0): prefiltered as the iris (no region is
// known: within the whole atlas; YSM pads each region with 2 clamped texels, and its own mip levels mix neighbours
// anyway). a (with `alpha`, else 1): its source alpha over the footprint. YSM's importer bakes partial alpha (every PMX
// material, VRM BLEND) into a 4 x 4 ordered dither (TextureAtlas), so such a layer was a screen door of opaque texels
// over the iris, sampled nearest: a different set of them with every sub-pixel move, and opaque blobs where the mip
// levels averaged the dither past the 0.1 alpha cut. Up to level 1 the alpha is the dither's own mean (npr_sheer.glsl
// nprDitherAlpha); from level 2, the mean of aligned 4 x 4 blocks (each holds every threshold of the pattern once), the
// filtered levels'; blended between 1 and 2.
vec4 nprEyeTexel(vec2 uv, vec2 dx, vec2 dy, bool colour, bool alpha) {
    const vec4 ATLAS = vec4(0.0, 0.0, 1.0, 1.0);
    float lod = nprIrisLod(dx, dy);
    vec4 c = colour ? nprAtlasFiltered(uv, dx, dy, ATLAS, lod) : vec4(0.0);
    if (!alpha) {
        return vec4(c.rgb, 1.0);
    }
    float t = clamp(lod - 1.0, 0.0, 1.0);
    float near = t < 1.0 ? nprDitherAlpha(Sampler0, uv) : 0.0;
    float far = t <= 0.0 ? 0.0 : colour && lod >= 2.0 ? c.a : nprAtlasFiltered(uv, dx, dy, ATLAS, max(lod, 2.0)).a;
    return vec4(c.rgb, mix(near, far, t));
}

// eyeGlowLayers (IrisFilter.w 3): an imported eye layer texel (nprEyeTexel: prefiltered rgb, the dither's source alpha a)
// as it is drawn. Girls' Frontline 2's Eyes+ (eyeblend) is an additive glow converted for MMD: its rgb is premultiplied
// by its alpha and the alpha is the brightest channel (rgb = alpha x a white to warm-white glow colour; black where it is
// transparent). Blended as straight alpha (a x rgb + (1 - a) x iris) it dimmed the iris under it by 1 - a and added only
// a^2 of the glow: the lit lower iris went grey (and black where the pass ran unblended, see npr_character.fsh). A texel
// whose brightest channel matches its alpha (0.8 to 1.25 x, give or take the dither's 1/16) counts as such a glow and is
// drawn with its colour normalised (rgb / brightest) at the brightest channel as its alpha, both from the same filtered
// colour (no speckle from the dither's coarser alpha): the blend gives rgb + (1 - brightest) x iris, the glow over the
// iris. Opaque texels (from alpha 0.85 on: eye whites, irises, catchlights), straight layers (3.1 Rem's glare band: rgb
// about 3 x its alpha) and dark ones (a lid shadow: rgb well below its alpha) are drawn as before.
vec4 nprEyeGlow(vec4 t) {
    float peak = max(t.r, max(t.g, t.b));
    float a = max(t.a, 1.0 / 255.0);
    float slack = 1.0 / 16.0;
    float k = smoothstep(0.6 * a - slack, 0.8 * a - slack, peak)
        * (1.0 - smoothstep(1.25 * a + slack, 1.5 * a + slack, peak)) * (1.0 - smoothstep(0.85, 0.98, a));
    return mix(t, vec4(t.rgb / max(peak, 1.0 / 255.0), peak), k);
}

// The bright-albedo multiplier of an iris texel, E 720-733; outside = 1 - the iris disc coverage (aa'd c.c >= .25)
vec3 nprIrisBright(float outside, vec2 atlasUv) {
    if (IrisParams.w < 0.5) {
        return vec3(1.0);
    }
    float h = IrisParams.y;
    float o = outside * h;
    float a = nprAlignedMap(NPR_BASE_ALPHA, atlasUv).r * IrisParams.z; // 0 without the baseAlpha map
    return (vec3(1.0 - o) + IrisHighlight * o) * mix(vec3(1.0), vec3(1.0 - a) + IrisScatter * a, h);
}

// Visible catchlights (eyeHighlightMinPx). YSM's atlas is nearest-filtered (and its mip levels average a sub-pixel dot
// away): a catchlight polygon (the iris material's quads outside the iris circle, a few mm in front of the iris) smaller
// than a pixel shows whichever texel its pixel centre hits, or nothing when it covers no pixel centre. Its own pixels
// take the brightest texel outside the iris circle within the pixel's footprint (4 x 4 taps, only where the footprint
// spans more than 2 texels); with irisFilter the taps are bilinear, so the brightest one moves smoothly with the dot.
vec4 nprCatchFootprint(vec4 texel, vec2 atlasUv, vec2 dx, vec2 dy) {
    vec2 size = vec2(textureSize(Sampler0, 0));
    if (max(length(dx * size), length(dy * size)) <= 2.0) {
        return texel;
    }
    vec4 best = texel;
    float bestV = max(texel.r, max(texel.g, texel.b));
    vec4 rect = IrisRect;
    for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
            vec2 uv = atlasUv + dx * ((float(i) + 0.5) * 0.25 - 0.5) + dy * ((float(j) + 0.5) * 0.25 - 0.5);
            vec2 c = clamp((uv - rect.xy) / max(rect.zw, vec2(1e-6)), 0.0, 1.0) - 0.5;
            if (dot(c, c) < 0.25) {
                continue; // the iris disc's texels are not the catchlight
            }
            vec2 tuv = nprIrisAtlasUv(c + 0.5, rect, size);
            vec4 t = IrisFilter.x > 0.5 ? nprAtlasBilinear(tuv, 0, rect) : textureLod(Sampler0, tuv, 0.0);
            float v = max(t.r, max(t.g, t.b));
            if (v > bestV) {
                best = t;
                bestV = v;
            }
        }
    }
    return best;
}

// The catchlight dots painted on the iris (FULL tier: CatchPos/CatchUv from the CPU skin, Catchlights.java): x the
// coverage of a dot at least eyeHighlightMinPx wide (the eye's largest catchlight; the others keep their size relative
// to it, CatchUv.w), faded out as the catchlight's own polygon reaches twice that width (it then shows itself); y its
// halo, exp(-(d / radius)^2) beyond the dot's edge, radius eyeHighlightHaloPx but at most 0.15 of the eye's reach on
// screen (a small iris keeps its colour); core = the texel at the catchlight's centre. Only catchlights of this
// pixel's own eye (within CatchUv.z of their centre).
vec2 nprCatchSplat(vec3 pos, out vec3 core) {
    core = vec3(0.0);
    float cover = 0.0;
    float halo = 0.0;
    float best = 0.0;
    for (int k = 0; k < NPR_MAX_CATCH; k++) {
        if (k >= CatchCount) {
            break;
        }
        vec4 p = CatchPos[k];
        vec4 u = CatchUv[k];
        if (distance(pos, p.xyz) > u.z || p.z > -1e-3) {
            continue;
        }
        vec4 clip = ProjMat * vec4(p.xyz, 1.0);
        vec2 px = (clip.xy / clip.w * 0.5 + 0.5) * ScreenSize;
        float scale = ProjMat[1][1] * 0.5 * ScreenSize.y / -p.z; // pixels per block at the catchlight
        float r = p.w * scale; // the polygon's radius in pixels
        float rMin = 0.5 * EyeSparkle.x * u.w;
        float edge = max(r, rMin);
        float d = distance(gl_FragCoord.xy, px);
        float c = rMin > 0.0 ? clamp(edge + 0.5 - d, 0.0, 1.0) * (1.0 - smoothstep(rMin, 2.0 * rMin, r)) : 0.0;
        float e = max(d - edge, 0.0) / max(min(EyeSparkle.z, 0.15 * u.z * scale), 1e-3);
        float h = EyeSparkle.y > 0.0 ? exp(-e * e) : 0.0;
        if (max(c, h) > best) { // the core of the strongest dot or halo here
            best = max(c, h);
            core = textureLod(Sampler0, u.xy, 0.0).rgb;
        }
        cover = max(cover, c);
        halo = max(halo, h);
    }
    return vec2(cover, halo);
}

// eyeHighlightHalo: the bloom of a catchlight's HDR light (eyeHighlightBoost x _EyeHighLightColor, light-following
// like the boost: dark without light), white tinted halfway to _EyeHighLightColor, added in linear after exposure on
// the iris pixels within the halo; light = the light colour reaching the eye (display space)
vec3 nprCatchHalo(vec3 color, float halo, vec3 core, vec3 light) {
    vec3 hc = max(IrisHighlight, vec3(0.0));
    float hMax = max(hc.r, max(hc.g, hc.b));
    vec3 tint = mix(vec3(1.0), hc / max(hMax, 1e-4), 0.5);
    vec3 lit3 = core * light * hc * (0.96 * Globals0.x * Tuning.w);
    float lit = smoothstep(0.02, 0.5, max(lit3.r, max(lit3.g, lit3.b)));
    float hdr = EyeHighlight.x * dot(hc, vec3(0.212673, 0.715152, 0.072175));
    vec3 add = tint * (EyeSparkle.y * hdr * halo * lit);
    return pow(pow(max(color, 0.0), vec3(2.2)) + add, vec3(1.0 / 2.2));
}

// The receiver value of a hair texel: masked hair (_HairBrowMask.r < threshold) for the reveal pass
float nprBrowReceiver(bool hair, float receiver, vec2 atlasUv) {
    if (!hair || BrowReveal.x < 0.5) {
        return receiver;
    }
    int mat = nprMaterialAt(atlasUv);
    if (mat < 0 || !nprMaterialHas(mat, NPR_BROW_MASK)) {
        return receiver;
    }
    return nprAlignedMap(NPR_BROW_MASK, atlasUv).r < BrowReveal.y ? RECEIVER_MASKED_HAIR : receiver;
}

bool nprMaskedHair(float r) {
    return abs(r * 255.0 - 135.0) < 2.5;
}

// eye/brow receiver (k = 6)
bool nprEyeReceiver(float r) {
    return abs(r * 8.0 - 6.0) < 0.5;
}

// Reveal pass: true = discard this fragment. Kept: eye-class texels whose pixel has masked hair as its front surface
// (all samples masked hair or eye, at least one masked hair). The single-sample receiver is bound on Sampler8's unit
// for this pass (the face highlight map is not read in it, see nprBrowRevealPass).
bool nprBrowRevealSkip(bool eye) {
    if (BrowReveal.z < 0.5) {
        return false;
    }
    if (!eye) {
        return true;
    }
    ivec2 px = ivec2(floor(gl_FragCoord.xy));
    if (BrowReveal.w > 0.5) {
        int n = int(BrowReveal.w + 0.5);
        bool any = false;
        for (int s = 0; s < n; s++) {
            float r = texelFetch(BrowReceiverMS, px, s).r;
            if (nprMaskedHair(r)) {
                any = true;
            } else if (!nprEyeReceiver(r)) {
                return true;
            }
        }
        return !any;
    }
    return !nprMaskedHair(texelFetch(Sampler8, px, 0).r);
}

bool nprBrowRevealPass() {
    return BrowReveal.z > 0.5;
}

// Cloth parallax: the unlit colour to add (0 where the material has no _ParallaxTex). Call unconditionally
// (derivatives); `cloth` gates the march.
vec3 nprClothParallax(bool cloth, vec3 pos, vec3 n, vec2 atlasUv) {
    if (!nprHasMap(NPR_PARALLAX)) {
        return vec3(0.0);
    }
    int mat = nprMaterialAt(atlasUv);
    vec2 tuv = nprTiledUv(NPR_PARALLAX, max(mat, 0), atlasUv);
    vec2 dx = dFdx(tuv);
    vec2 dy = dFdy(tuv);
    // Unity uv: u along dP/du, v_unity = 1 - v (glTF), so dP/dv_unity = -dP/dv_atlas
    vec3 t;
    vec3 b;
    nprUvFrame(pos, atlasUv, n, t, b);
    if (!cloth || mat < 0 || !nprMaterialHas(mat, NPR_PARALLAX)) {
        return vec3(0.0);
    }
    vec4 p0 = nprMatParam(mat, 0); // _ParallaxScale, _ParallaxMarchNum, _ParallaxUseNormal, _AlphaPremultiply
    vec4 p1 = nprMatParam(mat, 1); // _ParallaxColor.rgb, _BaseColor.a
    vec3 v = normalize(-pos);
    vec3 vt = normalize(vec3(dot(v, t), -dot(v, b), dot(v, n)));
    float layers = max(min(p0.y, 20.0), 1.0);
    float step1 = 1.0 / layers;
    vec2 delta = vt.xy / max(vt.z, 0.001) * -p0.x * step1;
    vec2 offset = delta;
    vec2 prevOffset = vec2(0.0);
    float depth = 1.0 - step1;
    float prevH = 0.0;
    float prevDepth = 1.0;
    float h = 0.0;
    bool hit = false;
    for (int i = 0; i < 21; i++) {
        if (float(i) >= layers + 1.0) {
            break;
        }
        float s = nprTiledSample(NPR_PARALLAX, mat, tuv + offset, dx, dy).x;
        if (depth < s) {
            h = s;
            hit = true;
            break;
        }
        prevOffset = offset;
        offset += delta;
        prevH = s;
        prevDepth = depth;
        depth -= step1;
    }
    if (!hit) {
        h = prevH;
    }
    float before = prevH - prevDepth;
    float k = before / min(before + depth - h, -1e-6); // both terms <= 0 at a hit (1597-1603, no clamp)
    float hf = nprTiledSample(NPR_PARALLAX, mat, tuv + prevOffset + delta * k, dx, dy).x;
    float a = nprAlignedMap(NPR_BASE_ALPHA, atlasUv).r * p1.w; // 0 without the baseAlpha map: no parallax colour
    float premul = 1.0 - p0.w + a * p0.w;
    return hf * p1.rgb * a * premul;
}
