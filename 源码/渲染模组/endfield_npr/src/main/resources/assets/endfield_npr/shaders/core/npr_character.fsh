#version 150
#ifdef GL_ARB_explicit_attrib_location
#extension GL_ARB_explicit_attrib_location : enable
#endif
#ifdef GL_ARB_texture_gather
#extension GL_ARB_texture_gather : enable
#endif
// =====================================================================================================
// Endfield (HGRP/CharacterNPR_Skin / _Hair / _Eye / CharacterNPR) character lighting for YSM humanoid models.
// The 0.2.0 changes follow ~/ysm/npr/compare-ue5-skinface.md and compare-ue5-haircloth.md.
// View space: the camera looks down -Z, so "toward camera" (the game's cb0[6]) is +Z; WorldUp is world +Y in
// view space. Material class per texel from YSM's specular atlas (Sampler3 blue: 5 eye/brow, 10 cloth, 33 stockings,
// 115-135 hair, 150 skin, 160 face; green 255 = metal). OutlinePass = 1 when this program shades the outline
// shell (npr_outline.vsh): the albedo becomes the outline colour and goes through the same lighting.
// =====================================================================================================

uniform sampler2D Sampler0;   // YSM colour atlas
uniform sampler2D Sampler3;   // YSM specular/class atlas
uniform sampler2D Sampler4;   // ramp atlas 256x8 (rows: cloth, skin, face, hair, eye RD, cloth RS, hair RS)
uniform sampler2D Sampler5;   // skin shadow LUT 1024x32 (optional)
uniform sampler2D Sampler6;   // face _SDFLightmap (face texture space, through FaceRect)
uniform sampler2D Sampler7;   // face _SDFMask (cm_M): r edge-tint mask, g geometric weight, b rim-off select
uniform sampler2D Sampler8;   // face _HighlightMap (hl_M)
uniform sampler2D Sampler9;   // iris _MatcapTex
uniform sampler2D Sampler10;  // shader pack sun shadow depth (Iris shadowtex1), see PackBuffers.java
uniform sampler2D SelfShadowMap; // character self-shadow caster depth (R32F, +2 = face caster), see SelfShadow.java
uniform sampler2D SceneDepth;    // the scene depth before translucents (pack depthtex1 with her prepass, or the vanilla
                                 // snapshot); with TranslucentCover the full depth, translucents (water, glass) included
#moj_import <endfield_npr:npr_maps.glsl>
#moj_import <endfield_npr:npr_normal.glsl>
uniform vec4 MapTuning;         // PropMaps: x emissionScale

uniform vec4 ColorModulator;
uniform vec3 LightDirView;
uniform vec3 LightColor;
uniform vec3 WorldUp;
// Distance fade and water (NprRenderer.setFrame): x, y the fade's start and end in blocks (fogFadeStart / fogFadeEnd x
// the game's fog distance; underwaterFadeStart / underwaterFadeEnd x vanilla's underwater fog distance while the camera
// is in water), z 1 = camera in water, w fogStrength
uniform vec4 FogParams;
uniform vec4 FogColor;  // the game's fog colour (rgb) and fogTint (a): her colour leans toward it as she fades
uniform vec4 WaterFade; // her part under water seen from above: x, y its fade's start and end (blocks of water path),
                        // z its least opacity; w 1 = fadeMode dither (else the fades are her opacity: NprRenderer draws
                        // a fading character after every opaque one, over her own depth prepass)
uniform float UnderwaterDepth; // camera in water: the water surface's camera-relative world y (>= 0)
uniform float UnderwaterStrength; // underwaterStrength: scale on every water path (tint and fades; 0 = no water)
// Distance grade (NprRenderer.setFrame, the distanceGrade* keys; nprDistanceGrade): x, y its start and end in blocks of
// view distance (times any zoom: the LOD tiers' distance / zoom), z strength (0 = off), w share of the outline's
// darkening kept at full grade
uniform vec4 DistanceGrade;
uniform vec4 DistanceTone; // at full grade: x saturation kept, y contrast kept, z haze share (rain and thunder
                           // included; 0 with the camera in water), w rim light kept
flat in float RainInWater; // 1 = she is in water now (rain record word.z); RainLine is then her water surface
flat in vec3 WaterScatter; // in water: the light her water body scatters onto her at its surface (the vertex stage)
flat in vec3 HeadRight;   // per character (NprDrawBlock via the vertex stage)
flat in vec3 HeadUp;
flat in vec3 HeadForward;
flat in vec3 HeadCenter;
uniform vec4 MatSkin;    // smoothness, specular, shadowColorBrightness, shadowColorSaturation
uniform vec4 MatFace;
uniform vec4 MatHair;
uniform vec4 MatCloth;
uniform vec4 MatEye;
uniform vec4 HairAniso;  // _AnisotropyValue, _AnisotropyIntensity, _AnisotropyEdgeFade, _AnisotropyDirX
uniform vec4 HairSpec;   // gloss G (primary mask), gloss A (secondary mask), _AnisotropyRange2, _AnisotropyValue2
uniform vec3 HairSpec2;  // _AnisotropyColor2
uniform vec4 SkinRim;    // _SDFRimColor.rgb, _SkinRimOffScale
uniform vec4 Globals0;   // exposure, ambientScale, lightScale(CP0.y), shadowScale(CP0.z)
uniform vec4 Globals1;   // shadowAmbScale(CP0.w), ambToWhite(CP1.y), ndotlBias, backlight(1-CP12.x)
uniform vec4 Globals2;   // specScale(CP13.w), _FaceRimOffScale, sdfBias, useShadowLut
uniform vec4 RimColor;   // CP8
uniform vec4 RimParams;  // CP9: offset xy, albedo tint, width
uniform vec3 SkyColor;   // hue of the ambient where the sky is visible
uniform vec4 OutlineBS0; // outline brightness/saturation: skin, cloth
uniform vec4 OutlineBS1; // hair, eye
uniform vec4 FaceFlags;    // per model (ModelProfiles): x SDF, y highlight map, z iris matcap, w iris rect known
uniform vec4 FaceRect;     // face_01 region in atlas uv: xy origin, zw size
uniform vec4 IrisRect;     // iris_01 region in atlas uv
uniform vec4 HighlightVec; // _HighlightMapVector.xy, highlight intensity, _MatcapNormalScale
uniform vec4 MatcapColor;  // _MatcapColor
uniform float HasClassMap;
uniform float MaterialClasses; // classFromMaterials: classes from the package's material table first (nprMaterialClass)
uniform float OutlinePass;
uniform float SheerPass;   // sheerFabric: -1 off, 0 the body pass (sheer cloth skipped), 1 the sheer pass (only it),
                           // 2 the sheer depth pass (the sheer pass's texels, depth only, before the outline, which
                           // then stays hidden behind the cloth as behind opaque cloth)
uniform float Minimal;     // tier - 1 (NprLod): 1 = MINIMAL crowd tier (the diffuse-only branch at the top of main()), -1 FULL
uniform float HairAnisotropy; // 1 = the hair's anisotropic highlights; 0 = the mid crowd tier without lodMidHairAniso
uniform float DebugView;   // debugView: 1 normal, 2 raw N.L, 3 N.L of the flat triangle normal, 6/7 mapped N / N.L,
                           // 8 surface classes (classDebug)
uniform vec4 DisplayParams; // display transform: x on, z ACES_modified saturation (0.93), w post saturation
flat in float DrawExposure; // per-character exposure after eye adaptation (NprDrawBlock center.w)
#define Display vec4(DisplayParams.x, DrawExposure, DisplayParams.zw) // y = exposure
uniform vec4 Tuning;       // x highlight saturation boost weight (1 = full), y linear colour
                           // mixes, z face_01 _SkinRimOffScale, w eye-class gain (eyeBrightness x eyeNightBrightness
                           // by night; iris and brows, after the matcap/highlight terms, not in the outline pass)
uniform vec4 NprTweak;     // x skinRampTint, y rainGlint, z rainMatcap, w rainDropSpeed (NprConfig, live)
uniform float EyeGlow;     // lerp(day, eyeNightGlow, eyeDayGlow) (NprRenderer): linear iris albedo added as self-light
uniform float EyeShadow;   // eyeShadow: body-pass shading kept on the iris (0 = fully lit, 1 = as 0.8.2)
uniform float ScleraShadow; // scleraShadow: the same for a package's separate eye-white layers (ScleraRect; PMX)
uniform float EyeSceneShadow; // eyeSceneShadow: how much of the pack's sun shadow the eyeball takes (1 = like the game)
uniform vec2 EyeHighlight; // x eyeHighlightBoost, y 1 = eyeHighlightOverShadow (catchlight texels skip the overlays)
uniform float ScleraGain;  // scleraBrightness x scleraNightBrightness by night (NprRenderer): separate eye-white layers
uniform vec4 SceneShadow;   // x strength (0 = no shadow map), y self-shadow distance (blocks), z depth -> blocks, w PCF radius (texels)
uniform vec4 SceneShadow2;  // x ambient left in the pack's sun shadow under open sky; y 1 = sky-less dimension key on
                            // (0 overworld), z its gate at block light 0 (dimGate)
uniform vec4 ShadowDistort; // pack shadow-map distortion: k, a, b, z divisor (Bliss: xy /= log(|xy| b + a) k, z /= 6)
uniform mat4 ShadowMV;      // shadowModelView of this frame (Iris ShadowRenderer.MODELVIEW)
uniform mat4 ShadowProj;    // shadowProjection (Iris ShadowRenderer.PROJECTION)
uniform mat3 ViewToPlayer;  // captured view space -> camera-relative world (Iris player space)
uniform mat4 SelfShadowMat;    // view space -> self-shadow map [0,1]^3
uniform vec4 SelfShadowParams; // x strength (0 = off), y receiver offset toward the light, z along the normal (blocks), w tap spacing (texels)
uniform vec4 SelfShadowFit;    // x her corner of the self-shadow map (used / size), y its texel (blocks), z 1 = filtered shadow
                               // maps (shadowFilter: each texel compared, then bilinear, and a texel-sized self-shadow
                               // receiver offset), w 0
// singleShadow (NprRenderer.setGroup): x 1 = one direct-light shadow (sky gate and pack map by min; the self-shadow Y only
// on the key light's share; the pack map's occluders inside her own box skipped), y sceneShadowSelfMargin (blocks), z 1 =
// face SDF texels take Y by the game's face receiver mask (a forehead OverlayShadow hair card is drawn over her), w 1 = her
// AO ignores her own body (aoSelfOcclusion false)
uniform vec4 ShadowCombine;
uniform vec4 AoParams;         // x strength (0 = off), y exponent (Bliss pow(SSAO, 6) on indirect light)
uniform mat4 ProjMat;
uniform mat4 InvProjMat;
uniform vec2 ScreenSize;
uniform vec4 TranslucentCover; // x on: the passes depth-test the opaque depth (before translucents) and SceneDepth is
                               // the full depth; y her opacity where a translucent surface (water, glass) lies in
                               // front (blended SrcAlpha): her submerged part shows under the water surface
uniform float FaceCrackDebug;  // debugFaceCrack: a synthetic crack of this many pixels through the face (0 = off)
uniform vec4 SilkSpec;     // stockings (_SILK_STOCKINGS): _SilkStockingsSpecularInt, SpecularFalloff, SpecularMinAtMinWetness,
                           // MinAffect
uniform vec4 SilkAffect;   // _SilkStockingsMaxAffect, AnisoDirection, _SilkStockingsColor.a, 1 = stockingShading on
uniform vec3 SilkDryColor; // _SilkStockingsDryColor
uniform vec3 SilkWetColor; // _SilkStockingsWetColor
uniform vec3 StockingSkin; // the skin under the stockings (the package's stocking_skin, display sRGB)

in vec3 viewPos;
in vec3 viewNormal;
in vec2 texCoord0;
in vec4 vertexColor;
in vec4 lightMapColor;
in vec4 overlayColor;
in vec2 skyBlock;
in float eyeVertex; // npr_character.vsh: 1 at a vertex whose own texel the class map codes EYE (eyeTriangle)

// fragReceiver: r the receiver class for the OverlayShadow layers and the face crack fill (ReceiverTarget.java, stands
// in for the game's stencil), k/8: 2 skin/cloth (stencil 36 & 20 = 4), 3 face (also 4; FaceCrackFill), 4 hair (also 4,
// plus the hair marker), 6 iris/brow (bit 16 set), 7 the eyes' catchlights (ours: no overlay layer), 0 nothing;
// g the colour's pre-tonemap luminance (receiverLum), for the layers' game-order multiply (overlayGameOrder)
#ifdef GL_ARB_explicit_attrib_location
layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 fragReceiver;
#else
out vec4 fragColor;
out vec4 fragReceiver;
#endif

#moj_import <endfield_npr:npr_maps.glsl>
#moj_import <endfield_npr:npr_eyebrow.glsl>

// The package's eye-white layers ("sclera"; ModelPackage.scleraUv): atlas uv rectangles of the eye-white materials of a
// model whose eye whites are not painted into an Endfield face_01 (PMX: Wuthering Waves "Eye_+" / "bai", Girls'
// Frontline 2 "EyeWhite"; tools/onboard/make_sclera.py), zw = 0: none. Their texels are the sclera below.
uniform vec4 ScleraRect0;
uniform vec4 ScleraRect1;
uniform vec4 ScleraRect2;
uniform vec4 ScleraRect3;
uniform vec4 ScleraRect4;
uniform vec4 ScleraRect5;

bool nprScleraRectAt(vec2 atlasUv) {
    return nprInRect(atlasUv, ScleraRect0) || nprInRect(atlasUv, ScleraRect1) || nprInRect(atlasUv, ScleraRect2)
        || nprInRect(atlasUv, ScleraRect3) || nprInRect(atlasUv, ScleraRect4) || nprInRect(atlasUv, ScleraRect5);
}

const vec3 LUM = vec3(0.212673, 0.715152, 0.072175);
const int CLOTH = 0;
const int SKIN = 1;
const int FACE = 2;
const int HAIR = 3;
const int EYE = 4;
const int STOCKING = 5; // the class map's stockings (YSM's stocking materials, blue 33)

float lum(vec3 c) { return dot(c, LUM); }
float max3(vec3 c) { return max(c.r, max(c.g, c.b)); }
float min3(vec3 c) { return min(c.r, min(c.g, c.b)); }
float smooth01(float x) { x = clamp(x, 0.0, 1.0); return x * x * (3.0 - 2.0 * x); }

vec4 rampRow(int row, float u) {
    return texture(Sampler4, vec2(clamp(u, 0.0, 1.0) * (255.0 / 256.0) + 0.5 / 256.0, (float(row) + 0.5) / 8.0));
}

// ---- antialiasing of shading thresholds (~1 px; NprMsaa's ssaa shades per sample on top). Derivatives are taken in
// uniform control flow only: callers pass the footprint w of their value, computed outside per-texel class branches.
float footprint(float x) {
    return length(vec2(dFdx(x), dFdy(x)));
}
// smoothstep(lo, hi, x), widened to at least the pixel footprint w of x: a transition already wider than a pixel is
// exactly the original, a hard (narrow) one spans about one pixel instead of stair-stepping
float aaSmoothstep(float lo, float hi, float x, float w) {
    float mid = 0.5 * (lo + hi);
    float halfWidth = max(0.5 * max(hi - lo, w), 1e-6);
    return smoothstep(mid - halfWidth, mid + halfWidth, x);
}
// a ramp row averaged over the pixel footprint w of u (4 taps): a hard step in an authored ramp spans about one pixel;
// below half a ramp texel it is the plain lookup (the bilinear filter already spans a pixel or more there). w is
// capped so the large derivatives at class or SDF seams cannot blur the ramp
vec4 rampRowAA(int row, float u, float w) {
    w = min(w, 0.0625);
    if (w < 0.5 / 256.0) {
        return rampRow(row, u);
    }
    return 0.25 * (rampRow(row, u - 0.375 * w) + rampRow(row, u - 0.125 * w) + rampRow(row, u + 0.125 * w)
        + rampRow(row, u + 0.375 * w));
}

vec3 srgbEncode(vec3 c) {
    c = max(c, 0.0);
    return mix(1.055 * pow(c, vec3(0.416667)) - 0.055, c * 12.92, vec3(lessThanEqual(c, vec3(0.003131))));
}
vec3 srgbDecode(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(pow((c + 0.055) / 1.055, vec3(2.4)), c / 12.92, vec3(lessThanEqual(c, vec3(0.04045))));
}
// EFL_Grade (S 217-220, ue5ref EndfieldLightingGlobals.ush:40-44) in linear space; display in, display out.
vec3 gradeDisplay(vec3 c, float b, float s) {
    vec3 l = srgbDecode(c);
    return srgbEncode(max(mix(vec3(lum(l)), l, s) * b, 0.0));
}

// ---- display transform: the game's post LUT (ue5ref EndfieldPostProcess.ush EFP_LutBuilderModifiedFromLogColor,
// TONEMAPPING_ACES_MODIFIED) with neutral grading (the grade uniforms are not captured): sRGB-linear -> AP1, the
// fitted ACES curve per channel, saturation 0.93 around AP1 luminance, AP1 -> sRGB-linear, highlights pulled toward
// their hue (lerp to c / max(c) by (lum - 0.5) * 2/3). Our pass draws after the shader pack's own tonemap, so
// without this the character skipped the game's highlight compression and desaturation.
// HLSL float3x3(rows) * v == v * mat3(rows) in GLSL.
const mat3 SRGB_TO_AP1 = mat3(0.613191, 0.339511, 0.047368, 0.070208, 0.916335, 0.013450, 0.020616, 0.109566, 0.869612);
const mat3 AP1_TO_SRGB = mat3(1.705052, -0.621791, -0.083259, -0.130257, 1.140803, -0.010548, -0.024003, -0.128969, 1.152972);
const vec3 AP1_LUM = vec3(0.272229, 0.674082, 0.053689);

vec3 acesModifiedCurve(vec3 x) {
    return clamp(x * (x * 2.785085 + 0.107772) / (x * (x * 2.936045 + 0.887122) + 0.806889), 0.0, 1.0);
}

// display-space colour in (our lighting is composed on sRGB-encoded albedo), display-space colour out
vec3 displayTransform(vec3 c) {
    vec3 lin = pow(max(c, 0.0), vec3(2.2)) * Display.y; // unclamped decode: lit colour may exceed 1
    vec3 ap1 = lin * SRGB_TO_AP1;
    vec3 t = acesModifiedCurve(ap1);
    t = mix(vec3(dot(t, AP1_LUM)), t, Display.z);
    vec3 s = t * AP1_TO_SRGB;
    float hl = clamp((dot(ap1, AP1_LUM) - 0.5) * 0.6666667, 0.0, 1.0);
    s = clamp(mix(s, clamp(s / max(max(max(s.r, s.g), s.b), 1e-5), 0.0, 1.0), hl), 0.0, 1.0);
    s = srgbEncode(s);
    return clamp(mix(vec3(lum(s)), s, Display.w), 0.0, 1.0);
}

// fragReceiver.g: the colour's luminance before the display transform (linear, after exposure), log2-encoded over
// 2^-14..2^4 in 8 bits (0.07-stop steps): the overlay layers multiply before the tonemap as the game's do
// (npr_overlay.fsh displayed, overlayGameOrder)
float receiverLum(vec3 c) {
    float y = lum(pow(max(c, 0.0), vec3(2.2)) * Display.y);
    return clamp((log2(max(y, exp2(-14.0))) + 14.0) / 18.0, 0.0, 1.0);
}

// Unity 2D LUT, BRG order (F 184-200): blue picks the 32 slices, red the column, green the row. The PNG rows
// are stored top-down while Unity's GPU rows start at the bottom, hence the V flip (ue5ref SurfaceCommon.ush:56).
vec3 shadowLut(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    float s = c.b * 31.0;
    float sl = floor(s);
    vec2 uv = vec2(sl / 32.0 + c.r * 0.030273 + 0.000488, 1.0 - (c.g * 0.96875 + 0.015625));
    return mix(texture(Sampler5, uv).rgb, texture(Sampler5, uv + vec2(0.03125, 0.0)).rgb, s - sl);
}

float strand(vec3 T, vec3 H, float n) {
    float th = dot(T, H);
    return exp2(log2(max(sqrt(max(1.0 - th * th, 0.0)), 1e-4)) * n);
}

// the game's environment BRDF (ue5ref EndfieldSurfaceCommon.ush:26-40 EFL_OfficialEnvironmentBRDF, Cloth ForwardLit
// _2376/_2381): two rational fits in N.V and roughness^2, with the multiple-scattering term on f0
vec3 nprEnvBRDF(vec3 f0, float noV, float roughness) {
    float n = noV, r = roughness * roughness, n2 = n * n, n3 = n2 * n;
    float a = ((0.0365463011 + 3.327069998 * n) + (9.063199997 - 9.047559738 * n) * r)
        / max((1.0 + 3.596849918 * n2 - 1.367720008 * n3) + (9.044010163 - 16.31739998 * n2 + 9.22949028 * n3) * r
            + (5.565889835 + 19.78860092 * n2 - 20.21229935 * n3) * r * r * r, 1e-8);
    float b = ((0.990440011 - 1.285140038 * n) + (1.29677999 - 0.755907 * n) * r)
        / max((1.0 + 2.923379898 * n + 59.41880035 * n3) + (20.32250023 - 27.03019905 * n + 222.5919952 * n3) * r
            + (121.5630035 + 626.1300049 * n + 316.6270142 * n3) * r * r * r, 1e-8);
    vec3 c = f0 * a + b;
    return c + f0 * ((1.0 - (a + b)) / max(a + b, 1e-8)) * c;
}

// The pack's sun in view space (toward it): the shadow view's z axis, the third row of ShadowMV's rotation.
vec3 packSunView() {
    return normalize(vec3(ShadowMV[0][2], ShadowMV[1][2], ShadowMV[2][2]) * ViewToPlayer);
}

// Map units per block along the self-shadow map's three axes (the rows of SelfShadowMat).
vec3 selfMapScale() {
    return vec3(length(vec3(SelfShadowMat[0][0], SelfShadowMat[1][0], SelfShadowMat[2][0])),
                length(vec3(SelfShadowMat[0][1], SelfShadowMat[1][1], SelfShadowMat[2][1])),
                length(vec3(SelfShadowMat[0][2], SelfShadowMat[1][2], SelfShadowMat[2][2])));
}

// singleShadow: how far (blocks) the ray from this fragment toward the pack's sun stays inside her own box (the
// self-shadow map's fit, widened by sceneShadowSelfMargin on every side). The pack draws her into its shadow map
// (packShadowCast): occluders nearer than that are her own body, which the self-shadow Y shades along her key light;
// anything beyond is the world. -1 without a self-shadow fit this frame (no FULL map, the first-person arms): then
// SceneShadow.y's fixed distance applies, as it did for every fragment up to 0.8.53, which also skipped a wall or roof
// within a block of her (lit in its shadow, with a false shadow edge across her where the distance crossed the limit).
float packSelfReach() {
    if (ShadowCombine.x < 0.5 || SelfShadowParams.x <= 0.0) {
        return -1.0;
    }
    vec3 c = (SelfShadowMat * vec4(viewPos, 1.0)).xyz;
    vec3 margin = ShadowCombine.y * selfMapScale();
    vec3 lo = -margin;
    vec3 hi = vec3(SelfShadowFit.xx, 1.0) + margin;
    if (any(lessThan(c, lo)) || any(greaterThan(c, hi))) {
        return -1.0;
    }
    vec3 dir = mat3(SelfShadowMat) * packSunView(); // map units per block of the sun ray
    vec3 t = abs(mix(lo, hi, step(0.0, dir)) - c) / max(abs(dir), vec3(1e-6));
    return min(t.x, min(t.y, t.z));
}

// One pack-map texel: lit unless its occluder lies more than `own` blocks toward the sun.
float packTexelLit(float occluder, float depth, float own) {
    return (depth - occluder) * SceneShadow.z > own ? 0.0 : 1.0;
}

// shadowFilter: percentage-closer filtering of one tap, the 2 x 2 texels around uv compared, then weighted bilinearly,
// instead of comparing the filtered depth (a pack's shadowtex may filter linearly; across a silhouette the mixed depths
// belong to no surface).
float packPcf(vec2 uv, float depth, float own) {
    vec2 size = vec2(textureSize(Sampler10, 0));
    vec2 st = uv * size - 0.5;
    vec2 i0 = floor(st);
    vec2 f = st - i0;
#ifdef GL_ARB_texture_gather
    vec4 o = textureGather(Sampler10, (i0 + 1.0) / size); // texels (0,1) (1,1) (1,0) (0,0)
#else
    ivec2 m = ivec2(size) - 1;
    ivec2 a = clamp(ivec2(i0), ivec2(0), m);
    ivec2 b = clamp(ivec2(i0) + 1, ivec2(0), m);
    vec4 o = vec4(texelFetch(Sampler10, ivec2(a.x, b.y), 0).r, texelFetch(Sampler10, b, 0).r,
                  texelFetch(Sampler10, ivec2(b.x, a.y), 0).r, texelFetch(Sampler10, a, 0).r);
#endif
    vec4 lit = vec4(packTexelLit(o.x, depth, own), packTexelLit(o.y, depth, own), packTexelLit(o.z, depth, own),
                    packTexelLit(o.w, depth, own));
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}

// Scene shadow X (ue5ref EndfieldSceneShadowMath.ush): 1 lit, 0 in the pack's sun shadow; 3x3 PCF. Occluders that are
// this character herself (she is a caster in the pack's shadow pass) are ignored, since Endfield resolves the
// character's own shadow separately from the scene shadow: within selfReach blocks toward the sun (packSelfReach), or
// SceneShadow.y without it.
float sceneShadowRaw(float selfReach) {
    vec4 c = ShadowProj * (ShadowMV * vec4(ViewToPlayer * viewPos, 1.0));
    vec2 xy = c.xy / (log(length(c.xy) * ShadowDistort.z + ShadowDistort.y) * ShadowDistort.x);
    vec2 uv = xy * 0.5 + 0.5;
    if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) {
        return 1.0;
    }
    float depth = c.z / ShadowDistort.w * 0.5 + 0.5;
    vec2 texel = SceneShadow.w / vec2(textureSize(Sampler10, 0));
    float own = selfReach >= 0.0 ? selfReach : SceneShadow.y;
    bool filtered = SelfShadowFit.z > 0.5;
    float lit = 0.0;
    for (int i = -1; i <= 1; i++) {
        for (int j = -1; j <= 1; j++) {
            vec2 p = uv + vec2(i, j) * texel;
            lit += filtered ? packPcf(p, depth, own) : packTexelLit(texture(Sampler10, p).r, depth, own);
        }
    }
    return lit / 9.0;
}

// Sky-less dimensions (NprRenderer.dimLight): SceneShadow2.y = 1 opens the key gate wherever the sky light would close
// it (0 in the overworld, and with netherLight / endLight 0: the gate stays smoothstep(0.5, 0.93, sky light) exactly).
float dimGate() {
    return SceneShadow2.y;
}

// The key light colour. In a sky-less dimension (SceneShadow2.z = 1) LightColor holds hue x strength and the key
// follows the local light level: times the lightmap ambient max3 (as nprMainLight's ambLum, from the vertex lightmap,
// so the local lights' ambient split does not move it). Elsewhere LightColor itself.
vec3 keyColor() {
    return SceneShadow2.z > 0.5 ? LightColor * max(max3(lightMapColor.rgb * Globals0.y), 1e-4) : LightColor;
}

// shadowFilter: percentage-closer filtering of one caster-map tap: its 2 x 2 texels compared with the receiver depth z,
// then weighted bilinearly, so the edge moves smoothly with sub-texel motion; a face caster is lit for a face receiver.
float selfShadowPcf(vec2 uv, float z, bool faceReceiver) {
    vec2 size = vec2(textureSize(SelfShadowMap, 0));
    vec2 st = uv * size - 0.5;
    vec2 i0 = floor(st);
    vec2 f = st - i0;
#ifdef GL_ARB_texture_gather
    vec4 v = textureGather(SelfShadowMap, (i0 + 1.0) / size); // texels (0,1) (1,1) (1,0) (0,0)
#else
    ivec2 m = ivec2(size) - 1;
    ivec2 a = clamp(ivec2(i0), ivec2(0), m);
    ivec2 b = clamp(ivec2(i0) + 1, ivec2(0), m);
    vec4 v = vec4(texelFetch(SelfShadowMap, ivec2(a.x, b.y), 0).r, texelFetch(SelfShadowMap, b, 0).r,
                  texelFetch(SelfShadowMap, ivec2(b.x, a.y), 0).r, texelFetch(SelfShadowMap, a, 0).r);
#endif
    vec4 face = vec4(greaterThan(v, vec4(1.5)));
    vec4 lit = vec4(greaterThanEqual(v - 2.0 * face, vec4(z)));
    if (faceReceiver) {
        lit = max(lit, face);
    }
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}

// Character self-shadow Y (ue5ref EndfieldMainSelfShadowMask.usf / EndfieldCharacterSelfShadow.ush): the receiver is
// offset toward the light and along its normal by (1 - clamp(N.L, 0, 0.9)) x bias, then 16 taps (4x4 grid) compare
// against the caster depths; face receivers ignore face casters (no nose shadows on the SDF-shaded face).
// shadowFilter: each tap a 2 x 2 PCF, the offset toward the light at least a texel of her map (SelfShadowFit.y), and
// along the normal at least the filter's reach x sin(angle to the light): a receiver plane tilted from the light rises
// reach x tan over the taps, and that offset keeps every tap behind its own plane. Endfield's 6 / 4 mm are 5-7 texels
// of its 4096 atlas; ours are 1-3 texels of the map of a character a few hundred pixels tall, and (1 - N.L) shrank them
// further where a curved surface faces the light, so the far taps reached the receiver's own surface (acne arcs).
float selfShadowY(vec3 N, vec3 L, bool faceReceiver) {
    float nl = clamp(dot(N, L), 0.0, 1.0);
    float w = 1.0 - min(nl, 0.9);
    bool filtered = SelfShadowFit.z > 0.5;
    vec3 p = viewPos + L * (w * SelfShadowParams.y) + N * (w * SelfShadowParams.z);
    if (filtered) {
        float reach = (1.5 * SelfShadowParams.w + 1.0) * SelfShadowFit.y;
        p = viewPos + L * (w * max(SelfShadowParams.y, SelfShadowFit.y))
          + N * max(w * SelfShadowParams.z, reach * sqrt(1.0 - nl * nl));
    }
    vec3 c = (SelfShadowMat * vec4(p, 1.0)).xyz;
    if (any(lessThanEqual(c, vec3(0.0))) || any(greaterThanEqual(c, vec3(1.0)))) {
        return 1.0;
    }
    vec2 texel = SelfShadowParams.w / vec2(textureSize(SelfShadowMap, 0));
    float lit = 0.0;
    for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
            vec2 uv = c.xy + (vec2(i, j) - 1.5) * texel;
            if (filtered) {
                lit += selfShadowPcf(uv, c.z, faceReceiver);
            } else {
                float v = texture(SelfShadowMap, uv).r;
                bool faceCaster = v > 1.5;
                float d = faceCaster ? v - 2.0 : v;
                lit += (d >= c.z || (faceReceiver && faceCaster)) ? 1.0 : 0.0;
            }
        }
    }
    float y = smoothstep(0.2, 0.8, lit / 16.0);
    return mix(1.0, y, SelfShadowParams.x);
}

// aoSelfOcclusion false: a tap on her own body does not occlude her AO. Her own surfaces are in the pack's depth (her
// prepass); the 7 fixed taps on her arms, hair and chin drew shifted copies of their outlines as bands across her,
// strongest where the ambient is all the light (shade, caves), on top of the self-shadow. Her own = inside her
// self-shadow fit box and at or behind her first surface along the key light (the caster map), with
// sceneShadowSelfMargin of slack; the ground and walls around her stay occluders.
bool aoOwnTap(vec3 p) {
    vec3 c = (SelfShadowMat * vec4(p, 1.0)).xyz;
    float m = ShadowCombine.y * selfMapScale().z;
    if (any(lessThan(c, vec3(0.0, 0.0, -m))) || any(greaterThan(c, vec3(SelfShadowFit.xx, 1.0 + m)))) {
        return false;
    }
    float v = textureLod(SelfShadowMap, c.xy, 0.0).r;
    return c.z >= (v > 1.5 ? v - 2.0 : v) - m;
}

// The pack's SSAO evaluated for this pixel (Bliss composite.fsh SSAO(): 7 spiral taps on depthtex1, radius from
// gbufferProjection[1][1] and the view depth, occlusion = N.dir x falloff), so her AO matches the scene's. Her own depth
// is in depthtex1 through the gbuffer prepass (DepthPrepass.java). The 2x2 quad average stands in for Bliss's denoiser.
float sceneAO(vec3 N) {
    vec2 px = gl_FragCoord.xy;
    // fixed spiral phase: Bliss rotates it per pixel and frame and denoises temporally; a single frame of that noise
    // through pow(ao, curve) reads as stipple on her flat toon colours
    float noise = 0.5;
    float z = viewPos.z;
    float dist = 1.0 + clamp(z * z / 50.0, 0.0, 5.0);
    float mulfov2 = ProjMat[1][1] / (3.0 * dist);
    float maxR2 = z * z * mulfov2 * 2.0 * 5.0 / mix(4.0, 50.0, clamp(z * z - 0.1, 0.0, 1.0));
    vec2 size = vec2(textureSize(SceneDepth, 0));
    float aspect = ScreenSize.x / max(ScreenSize.y, 1.0);
    float occlusion = 0.0;
    float n = 0.0;
    bool worldOnly = ShadowCombine.w > 0.5 && SelfShadowParams.x > 0.0; // aoSelfOcclusion false, with her fit
    for (int i = 0; i < 7; i++) {
        float varied = float(i) + noise * 0.897;
        float spiral = varied / (6.0 + noise * 0.897);
        float theta = varied * 3.14159265 * 2.26;
        vec2 offs = vec2(cos(theta), sin(theta)) * spiral * mulfov2 * 0.3;
        vec2 sp = floor(px * size / max(ScreenSize, vec2(1.0)) + offs * vec2(size.x, size.y * aspect)) + 0.5;
        if (any(lessThan(sp, vec2(0.0))) || any(greaterThanEqual(sp, size))) {
            continue;
        }
        float d = texelFetch(SceneDepth, ivec2(sp), 0).r;
        vec4 v = InvProjMat * vec4(sp / size * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
        vec3 t = v.xyz / v.w - viewPos;
        float d2 = dot(t, t);
        if (d2 > 1e-5) {
            if (d2 < maxR2 && !(worldOnly && aoOwnTap(v.xyz / v.w))) {
                occlusion += clamp(dot(t * inversesqrt(d2), N), 0.0, 1.0) * clamp(1.0 - d2 / maxR2, 0.0, 1.0);
            }
            n += 1.0;
        }
    }
    float ao = n > 0.0 ? max(1.0 - occlusion * AoParams.x / n, 0.0) : 1.0;
    ao -= dFdx(ao) * (mod(floor(px.x), 2.0) - 0.5);
    ao -= dFdy(ao) * (mod(floor(px.y), 2.0) - 0.5);
    return pow(clamp(ao, 0.0, 1.0), AoParams.y);
}

vec3 horiz(vec3 v) {
    vec3 h = v - WorldUp * dot(v, WorldUp);
    return dot(h, h) > 1e-8 ? normalize(h) : vec3(0.0);
}

int surfaceClass(vec4 spec, vec3 albedo, out float metal) {
    metal = 0.0;
    if (HasClassMap < 0.5) {
        float l = lum(albedo);
        float sat = max3(albedo) - min3(albedo);
        return (albedo.r > albedo.g && albedo.g > albedo.b && l > 0.45 && sat > 0.06 && sat < 0.45) ? SKIN : CLOTH;
    }
    float blue = spec.b * 255.0;
    metal = spec.g >= 0.995 ? 1.0 : 0.0;
    if (abs(blue - 5.0) < 2.5) return EYE;
    if (blue >= 112.0 && blue <= 138.0) return HAIR;
    if (blue >= 155.0) return FACE;
    if (blue >= 140.0) return SKIN;
    if (blue >= 22.0 && blue <= 44.0) return STOCKING; // 33, BC7 keeps it within 25-41
    return CLOTH;
}

// classFromMaterials: the class of the game shader of a material table entry (npr_maps.glsl flags). face_01's entry
// (the profile's face rectangle without an Eye-shader material in it: YSM gives face_01 an atlas region of its own,
// pelica.m7.face1, so the brows using its texture are an Eye-shader entry of their own) is FACE throughout, the
// painted sclera and lid line included. -1 for a face rectangle an Eye-shader material shares (per texel only the
// class map, or the skin-tone rule, can tell) and for entries without the game material's parameters (PMX maps:
// YSM's class map knows their class)
int nprMaterialClass(int mat) {
    if (nprMaterialHas(mat, NPR_FACE_FLAG) && nprMaterialHas(mat, NPR_CLASS_FLAG)
        && !nprMaterialHas(mat, NPR_EYE_SHADER_FLAG)) return FACE;
    if (nprMaterialHas(mat, NPR_FACE_FLAG) || !nprMaterialHas(mat, NPR_CLASS_FLAG)) {
        return -1;
    }
    return nprMaterialHas(mat, NPR_EYE_SHADER_FLAG) ? EYE : nprMaterialIsHair(mat) ? HAIR
         : nprMaterialHas(mat, NPR_SKIN_SHADER_FLAG) ? SKIN : CLOTH;
}

// debugView 8: the surface class of each texel: eye magenta, face yellow (the sclera included), skin orange, hair green,
// cloth blue, metal cloth grey, stockings pink; eye texels the class map does not call eye (EYE by their iris rectangle,
// nprEyeRectAt) purple; the iris disc (inIris) cyan, light violet when its EYE class came from the rectangle; catchlight
// texels (irisCatch) white. The whole model half red without a class map (HasClassMap = 0: colour fallback, never EYE
// but by rectangle), pale in the MINIMAL tier (diffuse-only body: no glow, catchlights or iris terms; stockings cloth)
vec3 classDebug(int cls, float metal, bool forcedEye, bool iris, bool catchlight) {
    vec3 c = cls == EYE ? vec3(1.0, 0.0, 1.0) : cls == FACE ? vec3(1.0, 1.0, 0.0) : cls == SKIN ? vec3(1.0, 0.5, 0.0)
           : cls == HAIR ? vec3(0.0, 0.8, 0.0) : cls == STOCKING ? vec3(1.0, 0.55, 0.75) : metal > 0.5 ? vec3(0.5)
           : vec3(0.0, 0.3, 1.0);
    if (forcedEye) {
        c = vec3(0.55, 0.0, 1.0);
    }
    if (iris) {
        c = forcedEye ? vec3(0.75, 0.6, 1.0) : vec3(0.0, 1.0, 1.0);
    }
    if (catchlight) {
        c = vec3(1.0);
    }
    if (HasClassMap < 0.5) {
        c = mix(c, vec3(1.0, 0.0, 0.0), 0.5);
    }
    if (Minimal > 0.5) {
        c = mix(c, vec3(1.0), 0.6);
    }
    return c;
}

#moj_import <endfield_npr:npr_lights.glsl>
#moj_import <endfield_npr:npr_rain.glsl>

// sheerFabric: the cloth's alpha from YSM's 4 x 4 dither (nprDitherCoverage) and the opaque threshold, shared with a
// sheer model's gbuffer depth prepass (raw/npr_depth.fsh), which keeps every texel below it out of the pack's depth
#moj_import <endfield_npr:npr_sheer.glsl>
#moj_import <endfield_npr:npr_silk.glsl>

// The view ray's water and the distance fade of this fragment (nprMedia, at the top of main: one result for every
// pass of this fragment shader, body and outline shell alike). Positions are camera-relative world (ViewToPlayer):
// RainLine and UnderwaterDepth are water surfaces as y - camera y in that same space.
float gWaterPath = 0.0; // blocks of water for the tint (nprWaterTint), x underwaterStrength: the ray's with the camera
                        // in water; from above her depth below her surface (a grazing ray's long slant path only fades)
float gFog = 0.0;       // the distance fade of this fragment, 0..1: FogColor's share
float gKeep = 1.0;      // her opacity from the fades (fadeMode alpha); 1 with the dither
vec3 gScatter = vec3(0.0); // the water body's light on this fragment (in-scatter), lighting her albedo (nprWaterTint)

// fadeMode dither: a stable screen-space threshold (interleaved gradient noise of the pixel, not of the sample, so the
// SSAA samples of a pixel agree): the fade discards whole pixels, every pass stays opaque and depth-correct
float nprFadeThreshold() {
    vec2 p = floor(gl_FragCoord.xy);
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

// Fraction of this fragment that stays (1 = opaque, 0 = gone), gWaterPath and gFog. Camera in water: the ray is water
// up to the surface UnderwaterDepth above it, and the whole distance fades over the underwater fade range. Camera in
// air: her part below her water surface RainLine is seen through the water column (from above exactly, through the
// plane; with the surface level with or above the camera, e.g. behind glass, the vertical depth over the slope): that
// slant path fades it to WaterFade.z (0: gone, so a far swimmer seen at a grazing angle does not linger as a figure),
// its vertical depth tints it; the air distance fades her over the fog range.
float nprMedia() {
    float d = length(viewPos);
    float fy = (ViewToPlayer * viewPos).y;
    float uw = max(UnderwaterStrength, 0.0);
    float water = 0.0;
    float veil = 0.0;
    float tint = 0.0;
    if (FogParams.z > 0.5) {
        water = fy > UnderwaterDepth && fy > 1e-4 ? d * clamp(UnderwaterDepth / fy, 0.0, 1.0) : d;
        tint = water;
    } else if (RainInWater > 0.5 && fy < RainLine) {
        float down = abs(fy) / max(d, 1e-4);
        water = min(d, (RainLine - fy) / max(down, RainLine < 0.0 ? 1e-4 : 0.2));
        tint = RainLine - fy;
        veil = WaterFade.y > WaterFade.x
            ? (1.0 - clamp(WaterFade.z, 0.0, 1.0)) * smoothstep(WaterFade.x, WaterFade.y, water * uw) : 0.0;
    }
    gWaterPath = tint * uw;
    // under her water's surface the water body lights her softly: its colour x the light at the surface, dimmer and
    // bluer with her depth below it (the per-channel extinction), from 0 at the waterline; never sky light itself
    float h = RainInWater > 0.5 ? RainLine - fy : 0.0;
    gScatter = h > 0.0 ? WaterScatter * exp(-vec3(0.285, 0.104, 0.067) * 0.28 * h * uw)
        * (0.5 * min(uw, 1.0) * smoothstep(0.0, 0.3, h)) : vec3(0.0);
    gFog = FogParams.y > FogParams.x
        ? smoothstep(FogParams.x, FogParams.y, d - water + water * uw) * clamp(FogParams.w, 0.0, 1.0) : 0.0;
    return (1.0 - gFog) * (1.0 - veil);
}

// The water body's in-scattered light on her albedo (gScatter, as ambient light), then the Bliss-like per-channel water
// extinction (Water_Absorb) over gWaterPath: only the hue moves, her light level is kept. The water's own colour on the
// way to the camera comes from the fade (her opacity, or the dither) toward what the pack composed behind her: a
// synthetic water colour (0.8.37: a dark floor of (0.04, 0.10, 0.135), up to 85 %) turned distant characters black
vec3 nprWaterTint(vec3 color, vec3 albedo) {
    color += albedo * gScatter * Globals0.x;
    if (gWaterPath <= 0.0) {
        return color;
    }
    vec3 absorbed = color * exp(-vec3(0.285, 0.104, 0.067) * 0.28 * gWaterPath);
    return absorbed * (lum(color) / max(lum(absorbed), 0.001));
}

// Distance grade (aerial perspective): mid and far characters blend into the scene like distant scenery instead of
// keeping their close-up punch. Weight gGrade = smoothstep(DistanceGrade.x, .y, view distance) x strength, at the top
// of main for every pass (body, sheer, brows, outline shell; all tiers). On the displayed colour, under the distance
// fade's tint (which stays on top): saturation toward her own luminance, her luminance contrast around the scene level,
// a lean toward the haze; the rim light and the outline's darkening ease off with it where they are made. gGrade = 0
// (near) runs none of it: those characters are exactly as without the grade.
float gGrade = 0.0;

float nprGradeWeight() {
    return DistanceGrade.z > 0.0
        ? smoothstep(DistanceGrade.x, DistanceGrade.y, length(viewPos)) * DistanceGrade.z : 0.0;
}

// The scene level her contrast pivots on: the displayed luminance of a mid grey (sRGB 0.5) lit as her lit texels are
// here (nprMainLight: the key where it reaches her, her lightmap ambient; no AO, local-light split or fill light), at
// her exposure: dark at night and in caves, as the scenery around her. shadow, skyX, mapX as nprMainLight takes them
float nprSceneLevel(float shadow, float skyX, float mapX) {
    vec3 c = 0.5 * nprMainLight(lightMapColor.rgb * Globals0.y, 1.0, 1.0, shadow, skyX, mapX, 1.0) * Globals0.x;
    return lum(Display.x > 0.5 ? displayTransform(c) : c);
}

// The distance grade of her displayed colour c (after the display transform and the hurt/flash overlay)
vec3 nprDistanceGrade(vec3 c, float shadow, float skyX, float mapX) {
    if (gGrade <= 0.0) {
        return c;
    }
    float y = lum(c);
    float level = max(nprSceneLevel(shadow, skyX, mapX), 1e-3);
    // saturation toward her luminance, which stays
    c = mix(vec3(y), c, mix(1.0, DistanceTone.x, gGrade));
    // contrast: her luminance ratios to the scene level shrink to the power DistanceTone.y (a colour grade's contrast
    // around its mid grey: the shading's light/shadow ratio 2 becomes 1.74 at 0.8, dark cloth stays dark), the colour
    // scaled with it, so the saturation stays and distanceGradeSaturation alone sets it
    c *= pow(max(y, 1e-5) / level, mix(1.0, DistanceTone.y, gGrade) - 1.0);
    // haze: the game's fog colour (FogColor.rgb, as the distance fade's tint) where she is under the sky (in a sky-less
    // dimension with its key on, the Nether's or End's fog), the grey of the scene level where she is not: vanilla
    // keeps the daylight fog colour in caves and under roofs, where it would make her glow (shader packs darken their
    // own cave fog likewise)
    vec3 haze = mix(vec3(level), FogColor.rgb, max(skyX, dimGate()));
    return clamp(mix(c, haze, DistanceTone.z * gGrade), 0.0, 1.0);
}

void main() {
    // distance fade (fog, underwater fog, the water column over her submerged part), before any shading: her opacity
    // gKeep, or with fadeMode dither a stable dither of whole pixels
    gKeep = nprMedia();
    if (WaterFade.w > 0.5) {
        if (gKeep <= nprFadeThreshold()) {
            discard;
        }
        gKeep = 1.0;
    } else if (gKeep < 0.004) {
        discard;
    }
    gGrade = nprGradeWeight(); // distance grade weight (0 = near: no grade)
    vec4 base = texture(Sampler0, texCoord0);
    // a model with sheer cloth (SheerPass >= 0) tests alpha once the texel's class is final (sheerFabric below)
    bool sheerModel = SheerPass > -0.5 && OutlinePass < 0.5;
    // eyeFilter: a fragment of a triangle whose three corners the class map codes EYE (npr_character.vsh eyeVertex; YSM
    // marks every triangle's corner texels with its class) lies in an eye triangle. YSM codes the texels of its
    // half-resolution map by their centre, so along an eye triangle's uv edges the texel under a fragment can carry the
    // class beside it (cloth, face): there an imported eye layer kept YSM's screen door, a dotted line of opaque texels
    // along the layer's edge (3.1蕾米埃尔's 目光 glare over the upper iris, Girls' Frontline 2's Eyes+)
    bool eyeTriangle = IrisFilter.w > 0.5 && HasClassMap > 0.5 && eyeVertex > 0.999 && OutlinePass < 0.5
        && Minimal < 0.5;
    // the package's iris (its rectangle) is the eye the imported layers lie on: drawn opaque as up to 0.8.54 (YSM's alpha
    // test at its rim; eyeLayer below leaves it out), so a layer never shows through it what lies behind the eye
    bool irisRectTexel = FaceFlags.w > 0.5 && nprInRect(texCoord0, IrisRect);
    // eyeFilter with eye layers (IrisFilter.w 2): a texel YSM's dither left transparent may belong to an imported eye
    // layer, drawn at the layer's source alpha once its class is final (eyeLayer below); an eye triangle or the class
    // map's eye code (level 0: no derivatives here) keeps it until then
    bool eyeKeep = !sheerModel && base.a < 0.1 && IrisFilter.w > 1.5 && OutlinePass < 0.5 && Minimal < 0.5
        && !irisRectTexel
        && (eyeTriangle || (HasClassMap > 0.5 && abs(textureLod(Sampler3, texCoord0, 0.0).b * 255.0 - 5.0) < 2.5));
    if (!sheerModel && base.a < 0.1 && !eyeKeep) {
        discard;
    }
    // the sheer pass draws no texel of an opaque 4 x 4 block (nprDitherCoverage calls it opaque): most of the model
    // leaves here, before the class and material work
    if (sheerModel && SheerPass > 0.5 && nprDitherBlockOpaque(Sampler0, texCoord0)) {
        discard;
    }
    vec3 A = base.rgb * vertexColor.rgb * ColorModulator.rgb;
    float metalCode;
    int cls = surfaceClass(texture(Sampler3, texCoord0), A, metalCode);
    int propMat = nprMaterialAt(texCoord0); // PropMaps: the texel's material (package table)
    // classFromMaterials (MaterialClasses): the class of the game shader of the texel's material (package table: Eye,
    // hair, skin or cloth shader), so the eyes, face and hair need no class map (YSM makes one only when the model's
    // texture entry names a specular map; the v14 ysm.json files name none). YSM's class map, or the colour fallback
    // without one, only where the table cannot tell: outside every material region, and in the face texture, which
    // face_01 shares with the brows (per texel only the class map tells them apart; without it skin tones are face
    // and the rest takes the sclera repair below, YSM's own FACE_TONE rule)
    if (MaterialClasses > 0.5 && propMat >= 0) {
        int matCls = nprMaterialClass(propMat);
        if (matCls >= 0) {
            cls = matCls;
            metalCode = cls == CLOTH ? metalCode : 0.0;
        } else if (HasClassMap < 0.5 && cls == SKIN) {
            cls = FACE;
        } else if (cls == EYE && lum(A) > 0.5 && nprNearEyeball(viewPos)) {
            // the eye whites: face_01 texels on the eye bones, which YSM's class map calls eye like the brows; the game
            // draws them with face_01 (skin shader): the sclera repair below (dark eye texels, brows and lashes, stay)
            cls = CLOTH;
        }
    }
    // the iris rectangles are EYE whatever the class map says, or without one (npr_eyebrow.glsl nprEyeRectAt)
    bool eyeForced = cls != EYE && nprEyeRectAt(texCoord0); // debugView 8
    if (eyeForced) {
        cls = EYE;
        metalCode = 0.0;
    }
    // Face texels YSM's class map calls cloth: its importer classes face_01 per texel by colour (SpecularAtlas
    // FACE_TONE: skin-toned -> face, anything else -> cloth), so the painted sclera (white) got the cloth ramp and
    // cloth GGX highlight, with the half-resolution class map's stair-stepped borders. In the game the sclera is part
    // of face_01 (skin program). Inside the profile's face rectangle such texels are face.
    vec2 faceRectUV = (texCoord0 - FaceRect.xy) / max(FaceRect.zw, vec2(1e-6));
    bool inFaceRect = FaceRect.z > 0.0 && all(greaterThanEqual(faceRectUV, vec2(0.0)))
        && all(lessThanEqual(faceRectUV, vec2(1.0)));
    rainPrepare(faceRectUV, texCoord0); // npr_rain.glsl: lods and object tangent of the rain blocks, uniform flow
    // The Endfield face atlas contains the painted sclera. Shade it with the
    // rest of the face, including texels classified as cloth by the importer.
    // Separate eye-white materials explicitly declared by other models retain
    // their material controls.
    bool separateSclera = nprScleraRectAt(texCoord0);
    if ((cls == CLOTH && inFaceRect) || separateSclera) {
        cls = FACE;
        metalCode = 0.0;
    }
    // A material the game draws with its hair shader is hair here too: YSM's class map, or the colour fallback without
    // one (HasClassMap = 0 classes hair as cloth), must not send it down the cloth path, which reads
    // _MetallicGlossMap R as metal; hair R is the strand tangent blend, and a "metal" texel without an environment
    // term rendered black (aglina, lastrite, liino: hair R mean 0.8-1.0)
    if ((cls == CLOTH || cls == SKIN) && nprMaterialIsHair(propMat)) {
        cls = HAIR;
        metalCode = 0.0;
    }
    // stockings: Endfield's _SILK_STOCKINGS cloth (below) in FULL and REDUCED; the MINIMAL tier, the outline shell and
    // stockingShading off shade them as the plain cloth they are in the texture
    if (cls == STOCKING && (SilkAffect.w < 0.5 || Minimal > 0.5 || OutlinePass > 0.5)) {
        cls = CLOTH;
    }
    // eyeTriangle (above): the texels along an eye triangle's uv edges are eye texels like the rest of it; not a package's
    // separate eye-white layers (separateSclera: face, as up to 0.8.55)
    if (eyeTriangle && cls != EYE && propMat < 0 && !separateSclera) {
        cls = EYE;
        metalCode = 0.0;
    }
    // eyeFilter (IrisFilter.w; npr_eyebrow.glsl nprEyeTexel): eye texels no package material describes (a PMX's or a
    // VRM's iris, eye white, highlight or overlay layer; a package's own Eye-shader materials keep the iris filter and
    // YSM's sampling) take the prefiltered colour (below; the iris rectangle's filter where that applies), and with w 2
    // their dithered alpha back: drawn at it, blended over what the model drew before them (MMD draws in material order
    // too, so a model puts its layers after the eye they cover: Girls' Frontline 2's Eyes+ glow and catchlights after
    // its Eyes), instead of YSM's screen door of opaque texels. The package's iris stays opaque (irisRectTexel). The
    // blend needs the body program's blending, which NprRenderer.setGroup sets outright since 0.8.57: before, the pass
    // often ran unblended (Minecraft's BlendMode cache) and these texels came out opaque, black for the Eyes+ glow
    bool eyeImported = IrisFilter.w > 0.5 && cls == EYE && propMat < 0 && OutlinePass < 0.5 && Minimal < 0.5;
    bool eyeLayer = eyeImported && IrisFilter.w > 1.5 && !irisRectTexel;
    bool eyeColour = eyeImported && !(irisRectTexel && (IrisParams.w > 0.5 || IrisFilter.x > 0.5));
    vec2 uvDx = dFdx(texCoord0);
    vec2 uvDy = dFdy(texCoord0);
    vec4 eyeTexel = eyeImported ? nprEyeTexel(texCoord0, uvDx, uvDy, eyeColour, eyeLayer) : vec4(1.0);
    // eyeGlowLayers (IrisFilter.w 3): a layer premultiplied by its alpha is drawn as the glow it is (npr_eyebrow.glsl
    // nprEyeGlow: colour and alpha)
    if (eyeLayer && eyeColour && IrisFilter.w > 2.5) {
        eyeTexel = nprEyeGlow(eyeTexel);
    }
    float eyeAlpha = eyeTexel.a;
    if ((eyeKeep && !eyeLayer) || eyeAlpha < 0.02) {
        discard;
    }
    // sheerFabric: cloth and hair take their alpha from the dither block instead of the texel. What the texture leaves
    // partly transparent (sheer fabric, gauze, lace; veils on head spring bones, which are classed hair; soft strand
    // tips) is skipped by the body pass, so what lies under it is drawn, and drawn after it by the sheer pass, blended
    // at its own alpha
    float coverage = base.a;
    if (sheerModel) {
        bool sheerClass = cls == CLOTH || cls == HAIR || cls == STOCKING; // partly transparent stockings: sheer pass
        coverage = sheerClass ? nprDitherCoverage(Sampler0, texCoord0) : eyeLayer ? 1.0 : base.a;
        if (coverage < 0.1 || (sheerClass && coverage < NPR_SHEER_OPAQUE) != (SheerPass > 0.5)) {
            discard;
        }
        if (SheerPass > 1.5) { // the sheer depth pass: the texels the sheer pass drew, colour writes off
            fragColor = vec4(0.0);
            fragReceiver = vec4(0.0);
            return;
        }
    }
    vec4 mat = cls == SKIN ? MatSkin : cls == FACE ? MatFace : cls == HAIR ? MatHair : cls == EYE ? MatEye : MatCloth;
    int rdRow = cls == SKIN ? 1 : cls == FACE ? 2 : cls == HAIR ? 3 : cls == EYE ? 4 : 0;
    bool skinLike = cls == SKIN || cls == FACE || cls == EYE;
    float receiverClass = cls == EYE ? 0.75 : cls == HAIR ? 0.5 : cls == FACE ? 0.375 : 0.25;
    // ---- PropMaps (npr_maps.glsl): this texel's material and its _MetallicGlossMap texel (prop B = the property
    // shadow weight of EFL_OfficialDiffuse: receiver x B, lit = min(.., B); H2 1601-1602, Gens2_11058832 1631-1632) ----
    bool hasProp = nprMaterialHas(propMat, NPR_PROP);
    vec4 prop = nprAlignedMap(NPR_PROP, texCoord0);
    // MapTuning.z = propShadowWeight (1 = the game's receiver x B / lit = min(.., B); 0 = B ignored)
    float propB = hasProp && (cls == HAIR || cls == CLOTH || cls == STOCKING) ? mix(1.0, prop.b, MapTuning.z) : 1.0;
    // hair _LineMap / procedural stripes (H2 1155-1159, 1711-1718): tiled uv and its derivatives in uniform flow
    vec2 lineT = nprTiledUv(NPR_LINE, propMat, texCoord0);
    vec2 lineDx = dFdx(lineT);
    vec2 lineDy = dFdy(lineT);
    float lineX = nprMaterialUv(propMat, texCoord0).x * nprMatParam(propMat, 0).x; // u x _LineAmount
    float lineW = footprint(lineX);
    receiverClass = nprBrowReceiver(cls == HAIR, receiverClass, texCoord0); // EyeBrow: hair under _HairBrowMask
    if (nprBrowRevealSkip(cls == EYE)) { // EyeBrow: the brows-through-bangs pass keeps eye texels over masked hair
        discard;
    }
    // debugFaceCrack: a vertical cut of FaceCrackDebug pixels through the head's screen centre, on face texels only,
    // showing what lies behind the face like an unwelded seam would (test input of FaceCrackFill)
    if (FaceCrackDebug > 0.0 && cls == FACE && OutlinePass < 0.5) {
        vec4 hc = ProjMat * vec4(HeadCenter, 1.0);
        float cx = (hc.x / max(hc.w, 1e-4) * 0.5 + 0.5) * ScreenSize.x;
        if (abs(gl_FragCoord.x - cx) < 0.5 * FaceCrackDebug) {
            discard;
        }
    }

    // MINIMAL crowd tier (NprLod): the lit/shadow split of the full path below with its light colour, ambient,
    // exposure, display transform and translucent cover, but only the RD ramp on the mesh N.L (no SDF, scene-shadow
    // map, self-shadow, AO, specular, rim, back light, highlight boost or ramp chroma tint), so distant and capped
    // characters keep the same colours.
    if (Minimal > 0.5 && OutlinePass < 0.5) {
        vec3 Nm = normalize(viewNormal) * (gl_FrontFacing ? 1.0 : -1.0);
        vec3 Lm = normalize(LightDirView);
        float shadowM = max(smoothstep(0.5, 0.93, skyBlock.x), dimGate());
        float uM = clamp(dot(Nm, Lm) + Globals1.z, -1.0, 1.0) * 0.5 + 0.5;
        float litM = rampRowAA(rdRow, uM, footprint(uM)).a;
        float oneMinusRM = 0.96 - 0.96 * metalCode;
        vec3 diffM = A * oneMinusRM;
        vec3 SM = (skinLike && Globals2.w > 0.5 ? shadowLut(A) : gradeDisplay(A, mat.z, mat.w)) * oneMinusRM
                * Globals0.w;
        vec3 ambM = lightMapColor.rgb * Globals0.y;
        float ambLumM = max(max3(ambM), 1e-4);
        vec3 skyHueM = SkyColor / max(max3(SkyColor), 1e-4);
        vec3 ambHueM = mix(ambM / ambLumM, mix(vec3(1.0), skyHueM, 0.45), clamp(skyBlock.x, 0.0, 1.0));
        vec3 ambLM = mix(ambHueM, vec3(1.0), litM * Globals1.y);
        // singleShadow: the shade share's ambient hue takes no toon terminator of the key light (receiver 1, as this
        // tier's shade albedo), see shadeMask in the full path
        vec3 ambSM = ShadowCombine.x > 0.5 ? mix(ambHueM, vec3(1.0), Globals1.y) : ambLM;
        vec3 shadowAmbM = ambSM * min(ambLumM * 0.35 + 0.65, 1.5) * Globals1.x * ambLumM;
        vec3 LcM = mix(vec3(lum(keyColor())), keyColor(), litM);
        vec3 lightM = mix(shadowAmbM, (ambLM * clamp(ambLumM, 0.0, 1.5) * 0.35 + LcM) * Globals0.z, shadowM);
        vec3 albedoM = mix(gradeDisplay(diffM, 1.0, 1.2), mix(SM, diffM, litM), shadowM);
        vec3 colorM = lightM * albedoM * Globals0.x;
        // the fill light of a dark scene (LocalLights' last slot, LocalPos.w < 0), diffuse as the other tiers shade it
        int nM = localCount();
        if (nM > 0 && LocalPos[nM - 1].w < 0.0) {
            vec3 cF = LocalTint[nM - 1].rgb;
            cF /= max(1.0, max3(cF) * mix(0.75, 0.5, 1.0 - shadowM));
            vec3 LF = normalize(LocalPos[nM - 1].xyz - viewPos);
            colorM += cF * diffM * mix(skinLike ? 0.5 : 0.25, 1.0, clamp(dot(Nm, LF) + 0.5, 0.0, 1.0)) * Globals0.x;
        }
        if (cls == EYE) {
            colorM *= Tuning.w;
        }
        colorM = nprWaterTint(colorM, diffM);
        float preM = receiverLum(colorM); // before the display transform (overlay game order)
        if (Display.x > 0.5) {
            colorM = displayTransform(colorM);
        }
        float opacityM = 1.0;
        if (TranslucentCover.x > 0.5) {
            vec2 sizeM = vec2(textureSize(SceneDepth, 0));
            float frontM = texelFetch(SceneDepth, ivec2(floor(gl_FragCoord.xy * sizeM / max(ScreenSize, vec2(1.0)))),
                0).r;
            opacityM = frontM < gl_FragCoord.z - 2e-5 ? TranslucentCover.y : 1.0;
        }
        opacityM *= (SheerPass > 0.5 ? coverage : 1.0) * gKeep;
        colorM = nprDistanceGrade(mix(overlayColor.rgb, colorM, overlayColor.a), shadowM,
            smoothstep(0.5, 0.93, skyBlock.x), 1.0);
        colorM = mix(colorM, FogColor.rgb, FogColor.a * gFog);
        fragColor = vec4(colorM, opacityM);
        fragReceiver = vec4(receiverClass, preM, 0.0, 1.0);
        if (DebugView > 7.5 && DebugView < 8.5) {
            fragColor = vec4(classDebug(cls, metalCode, eyeForced, false, false), 1.0);
        }
        return;
    }

    if (OutlinePass > 0.5) { // 8: outline colour = Grade(BaseMap, brightness, saturation) * 0.96 (EndfieldOutlineMath.ush:66-93)
        vec2 bs = cls == HAIR ? OutlineBS1.xy : cls == EYE ? OutlineBS1.zw : cls == CLOTH ? OutlineBS0.zw : OutlineBS0.xy;
        if (gGrade > 0.0) { // distance grade: the outline's darkening and saturation ease toward neutral (1, 1)
            bs = mix(vec2(1.0), bs, mix(1.0, DistanceGrade.w, gGrade));
        }
        A = gradeDisplay(A, bs.x, bs.y) * 0.96;
    }

    vec3 N = normalize(viewNormal) * (gl_FrontFacing ? 1.0 : -1.0);
    if (OutlinePass > 0.5) N = normalize(viewNormal);
    // Iris (texels inside the profile's iris rectangle): the authored iris normals all point along the head's forward
    // axis (pelica.vrm iris_01: (0,0,1) at every vertex), but YSM's import bends face-part normals, the iris
    // included, 85% toward an ellipsoid around the face (HumanoidImport.smoothFaces), which fans them out by up to
    // 35 deg and darkens/dulls the eyes. As in the Eye stage (ue5ref Stages/Eye.ush 06-08: shadeN = authored
    // normal; diffuseN = shadeN tilted by the iris sphere, -0.125 x the matcap sphere, inside the circle only), the
    // iris is shaded from HeadForward instead of the mesh normal. FaceFlags.w = the profile has an iris rectangle.
    vec2 irisUV = (texCoord0 - IrisRect.xy) / max(IrisRect.zw, vec2(1e-6));
    bool inIris = cls == EYE && FaceFlags.w > 0.5 && OutlinePass < 0.5 && all(greaterThanEqual(irisUV, vec2(0.0)))
        && all(lessThanEqual(irisUV, vec2(1.0)));
    // eyeShadow: the eyeball (iris inside the profile's iris rectangle + a package's separate eye-white layers; not the
    // brows, which are EYE class outside the iris rectangle, nor Endfield's sclera, painted in face_01 and shaded as
    // face) keeps only the eyelid shadow, which the OverlayShadow eye-white card
    // (M_eyewhiteshadow_common_01, stencil 4) multiplies on after the body pass: the body's own ramp, self-shadow and
    // AO move toward lit by eyeLit = 1 - eyeShadow. The pack's sun shadow is eyeSceneShadow's: the game's Eye program
    // takes the scene shadow (EFL_SourceEyeSceneDiffuse with SceneShadowX), so 1 shades the eyeball under a tree like
    // the face; 0 = lit by eyeLit as in 0.8.12
    // ScleraShadow (scleraShadow) is the separate eye-white layers' own share, so they can darken with the face
    // without dulling the iris.
    float eyeLit = OutlinePass > 0.5 ? 0.0 : inIris ? 1.0 - clamp(EyeShadow, 0.0, 1.0)
        : separateSclera ? 1.0 - clamp(ScleraShadow, 0.0, 1.0) : 0.0;
    float eyeSceneLit = OutlinePass > 0.5 ? 0.0 : inIris ? 1.0 - clamp(EyeSceneShadow, 0.0, 1.0)
        : separateSclera ? 1.0 - clamp(EyeSceneShadow, 0.0, 1.0) : 0.0;
    vec2 irisP = fract(irisUV) * 2.0 - 1.0;
    vec2 irisSxy = irisP * -HighlightVec.w;
    float irisSz = sqrt(clamp(1.0 - dot(irisP, irisP), 0.0, 1.0));
    // iris disc coverage, ~1 px soft edge (was a hard r < 1 cut for the sphere normal and the matcap)
    float irisR2 = dot(irisP, irisP);
    float irisIn = 1.0 - aaSmoothstep(1.0, 1.0, irisR2, min(footprint(irisR2), 0.5));
    // Catchlight texels (the white highlight dots): the iris texture OUTSIDE the iris circle is the game's highlight
    // part (E 720-733, ue5ref Eye.ush:185-190: outside = step(.25, c.c) x _EyeHighLight, bright = iris x
    // _EyeHighLightColor, an HDR colour, e.g. (2.24, 1.53, 1.74)). In the game that headroom survives the eyelid
    // shadow over the iris (OverlayShadow stencil 20, x (0.60, 0.67, 0.71)) because it multiplies before the tonemap;
    // ours multiplies the finished display colour, which turned the white dots grey. eyeHighlightOverShadow gives
    // them their own receiver class (7), which no overlay layer draws over (npr_overlay.fsh passes).
    float irisOutside = inIris && IrisParams.w > 0.5 ? (1.0 - irisIn) * clamp(IrisParams.y, 0.0, 1.0) : 0.0;
    // EyeBrow: iris parallax (E 137-184) with the albedo it moves; irisAtlasUv also addresses the iris baseAlpha. With
    // the iris params the sphere (matcap, diffuse tilt) uses the eye's own uv frame like E's shadeT/shadeB: the irises
    // share one uv square mirrored in u, so HeadRight/HeadUp mirrored one of them (and flipped both vertically)
    vec3 irisT;
    vec3 irisB;
    vec2 irisPUV = nprIrisParallax(irisUV, viewPos, texCoord0, HeadForward, irisT, irisB);
    vec3 irisSphereR = IrisParams.w > 0.5 && dot(irisT, irisT) > 0.5 ? irisT : HeadRight;
    vec3 irisSphereU = IrisParams.w > 0.5 && dot(irisB, irisB) > 0.5 ? irisB : HeadUp;
    vec2 irisAtlasUv = texCoord0;
    if (inIris && IrisParams.w > 0.5) {
        irisAtlasUv = nprIrisAtlasUv(irisPUV, IrisRect, vec2(textureSize(Sampler0, 0)));
    }
    // irisFilter: the iris colour prefiltered over the pixel's footprint (npr_eyebrow.glsl nprIrisTexel); else the
    // atlas as YSM filters it (nearest within a mip level), as up to 0.8.53. eyeFilter: an imported eye texel's own
    // prefiltered colour (nprEyeTexel, above), where the iris rectangle's does not apply
    if (inIris && (IrisParams.w > 0.5 || IrisFilter.x > 0.5)) {
        base = IrisFilter.x > 0.5 ? nprIrisTexel(irisAtlasUv, uvDx, uvDy, IrisRect)
                                  : textureGrad(Sampler0, irisAtlasUv, uvDx, uvDy);
        A = base.rgb * vertexColor.rgb * ColorModulator.rgb;
    } else if (eyeColour) {
        base.rgb = eyeTexel.rgb;
        A = base.rgb * vertexColor.rgb * ColorModulator.rgb;
    }
    // visible catchlights (eyeHighlightMinPx, eyeHighlightHalo; npr_eyebrow.glsl): a catchlight polygon's pixel takes
    // the brightest catchlight texel of its footprint, and each catchlight is painted onto the iris at least
    // eyeHighlightMinPx wide (FULL tier: centres from the CPU skin, Catchlights.java), then lit as a catchlight texel
    vec3 catchCore = vec3(0.0);
    vec2 catchSplat = vec2(0.0); // x dot coverage, y halo
    if (inIris && IrisParams.w > 0.5 && (EyeSparkle.x > 0.0 || EyeSparkle.y > 0.0)) {
        if (irisR2 > 1.08 && EyeSparkle.x > 0.0) { // the catchlight polygons (uv clear of the disc's own rim)
            base = nprCatchFootprint(base, irisAtlasUv, uvDx, uvDy);
            A = base.rgb * vertexColor.rgb * ColorModulator.rgb;
        }
        catchSplat = nprCatchSplat(viewPos, catchCore);
        A = mix(A, catchCore * vertexColor.rgb * ColorModulator.rgb, catchSplat.x);
    }
    // bright texels only: the iris disc's polygon rim also pokes outside the circle (dark slivers), and the dot's
    // coloured halo counts by its brightest channel
    float irisCatch = max(irisOutside, catchSplat.x * clamp(IrisParams.y, 0.0, 1.0)) * smoothstep(0.35, 0.6, max3(A));
    if (irisCatch > 0.5 && EyeHighlight.y > 0.5) {
        receiverClass = 0.875;
    }
    vec3 shadeN = inIris ? HeadForward : N; // sphere basis for the matcap
    if (inIris) {
        N = normalize(mix(HeadForward,
            normalize(irisSphereR * (irisSxy.x * -0.125) + irisSphereU * (irisSxy.y * -0.125) + HeadForward * irisSz),
            irisIn));
    }
    // ---- NormalOutline (npr_normal.glsl): _BumpMap (cloth, body, face) / _SplitNormalMap RG (hair) on a per-pixel
    // cotangent frame. Ng keeps the mesh normal for the self-shadow receiver offset, the AO and debugView 1-2. Frame
    // and fetches in uniform control flow; not on the outline shell or the eyes (no maps; the iris normal above) ----
    vec3 Ng = N;
    mat3 nprFrame = nprCotangentFrame(N, viewPos, texCoord0);
    vec4 nprNormalTexel = nprAlignedMap(NPR_NORMAL, texCoord0);
    vec4 nprSplitTexel = nprAlignedMap(NPR_SPLIT_NORMAL, texCoord0);
    if (OutlinePass < 0.5 && cls != EYE) {
        N = nprMappedNormal(nprFrame, propMat, cls == HAIR, nprNormalTexel, nprSplitTexel);
    }
    vec3 V = normalize(-viewPos);
    vec3 L = normalize(LightDirView);
    vec3 cam = vec3(0.0, 0.0, 1.0);
    float NoV = clamp(dot(N, V), 0.0, 1.0);

    // Face texture space: YSM packs face_01 affinely into the atlas (ModelProfiles), so the SDF set is addressed
    // through FaceRect; only FACE-class texels inside the rect use it (the brows share the region).
    vec2 faceUV = (texCoord0 - FaceRect.xy) / max(FaceRect.zw, vec2(1e-6));
    bool inFace = cls == FACE && FaceFlags.x > 0.5 && all(greaterThanEqual(faceUV, vec2(0.0)))
               && all(lessThanEqual(faceUV, vec2(1.0)));
    vec4 sdfMask = inFace ? texture(Sampler7, faceUV) : vec4(1.0, 1.0, 0.0, 1.0); // g = 1: geometric N.L

    // sky exposure (MC adaptation for indirect-only places) and the pack's sun shadow map, at SceneShadow.x strength:
    // X = lerp(1, raw, strength) (EFL_SourceSceneShadowX); X drives the lit / indirect split like the game's
    float skyX = smoothstep(0.5, 0.93, skyBlock.x);
    float mapX = SceneShadow.x > 0.0 ? mix(1.0, sceneShadowRaw(packSelfReach()), SceneShadow.x) : 1.0;
    mapX = mix(mapX, 1.0, eyeSceneLit); // the sky term (skyX: under open sky or not) stays
    // sky-less dimensions: the key is gated by dimGate instead (0 in the overworld: max leaves skyX exactly); the
    // ambient terms keep skyX (nprMainLight). singleShadow: the sky gate and the pack's map are two estimates of one
    // thing, the sun reaching her, so the darker one counts (min), as a pack uses its lightmap mask only where its
    // shadow map ends (Bliss composite1 LM_shadowMapFallback); their product (0.8.53) darkened the map's shade under a
    // partly covered sky a second time
    float gate = max(skyX, dimGate());
    float shadow = ShadowCombine.x > 0.5 ? min(gate, mapX) : gate * mapX;
    // character self-shadow Y: the property shadow of EFL_OfficialDiffuse (receiver = Y x ao, lit = min(Y, ramp.a));
    // the iris takes none (ue5ref EndfieldSceneShadowMath.ush: its AO and receiver base are literal 1). Face texels
    // (the profile's face rectangle, whatever the class map says) ignore face casters: the face shading is the SDF's.
    // With the forehead's OverlayShadow hair card drawn over her (ShadowCombine.z) the SDF face takes Y as the game's
    // face receiver does (ue5ref Stages/Face.ush stage 15: where the SDF mask's g, the geometric part toward ears, jaw
    // and neck, or b as the head turns from the camera asks for it): the forward-looking face gets the bangs' shadow
    // from the card alone, where 0.8.53 laid Y's bangs shadow under the card's. Otherwise (no card, no SDF) faces take
    // Y only while the light is in front of the face (bangs on the forehead): with a sideways or back light the SDF
    // already shades the face, and the hair shell behind the head (the only caster left on the light ray once the face
    // itself is skipped) drew rings around the cheeks at low sun (seen in game, gone with Y off).
    bool faceReceiver = cls == FACE || inFaceRect;
    float occ = SelfShadowParams.x > 0.0 && OutlinePass < 0.5 && !inIris ? selfShadowY(Ng, L, faceReceiver) : 1.0;
    if (faceReceiver) {
        if (inFace && ShadowCombine.z > 0.5) {
            float headFront = normalize(vec2(dot(cam, HeadRight), dot(cam, HeadForward)) + 1e-5).y;
            occ = mix(1.0, occ, clamp(max(sdfMask.g, sdfMask.b * smoothstep(0.75, 0.25, headFront)), 0.0, 1.0));
        } else {
            occ = mix(1.0, occ, smoothstep(0.0, 0.35, dot(L, HeadForward)));
        }
    }
    occ = mix(occ, 1.0, eyeLit);
    // the scene's ambient occlusion: like the pack, it only scales the ambient (indirect) light
    float envAO = AoParams.x > 0.0 && OutlinePass < 0.5 ? sceneAO(Ng) : 1.0;
    envAO = mix(envAO, 1.0, eyeLit);

    // face SDF in the head's horizontal light frame, mirrored for the other side; read here, outside the per-texel
    // class branch, so its pixel footprint (threshold AA below) is defined
    vec2 faceL = normalize(vec2(dot(L, HeadRight), dot(L, HeadForward)) + 1e-5);
    float sdfValue = 0.0;
    float sdfWidth = 0.0;
    if (FaceFlags.x > 0.5) {
        vec4 sdf = texture(Sampler6, vec2(faceL.x > 0.0 ? faceUV.x : 1.0 - faceUV.x, faceUV.y));
        sdfValue = 0.5 * (sdf.r + sdf.g);
        sdfWidth = min(footprint(sdfValue), 0.25);
    }

    // skin edge tint (_SkinRimOff / _SDFRimColor), S 478-485 / F 473-486, ue5ref EndfieldFaceMath.ush:225-233:
    // face weight = grazing * mask.r * lerp(sat(headFront + .5), 1, mask.g) * lerp(FaceScale, SkinScale, mask.b)
    if ((cls == SKIN || cls == FACE) && OutlinePass < 0.5) {
        float edge = 1.0 - (NoV * 0.85 + 0.15);
        float scale = SkinRim.w;
        if (cls == FACE) {
            vec2 vh = normalize(vec2(dot(cam, HeadRight), dot(cam, HeadForward)) + 1e-5);
            float m = inFace ? sdfMask.g : 0.0;
            scale = (inFace ? sdfMask.r : 1.0) * mix(clamp(vh.y + 0.5, 0.0, 1.0), 1.0, m)
                  * mix(Globals2.y, Tuning.z, inFace ? sdfMask.b : 0.0);
        }
        // the game mixes linear albedo with the linear _SDFRimColor (a gamma-stored Unity colour); mixing the
        // display values instead doubles the red shift at grazing angles (Tuning.y = 0 keeps that 0.3.x path)
        float w = clamp(edge * scale, 0.0, 1.0);
        A *= Tuning.y > 0.5 ? pow(mix(vec3(1.0), srgbDecode(SkinRim.rgb), w), vec3(1.0 / 2.2))
                            : mix(vec3(1.0), SkinRim.rgb, w);
    }

    float smoothness = mat.x;
    float specLevel = mat.y;
    float metal = metalCode;
    // PropMaps: per-texel metal, specular, smoothness (Gens2_11058832 122-123, 1527-1531; the knit's own map on
    // stockings); MapTuning.y = propMetal
    if ((cls == CLOTH || cls == STOCKING) && hasProp && !nprMaterialIsHair(propMat)) {
        metal = clamp(prop.r * MapTuning.y, 0.0, 1.0);
        specLevel = prop.g;
        smoothness = prop.a;
    }
    // 1/2: shadow base colour = skin LUT (V flipped) or the brightness/saturation grade, in linear space
    vec3 shadowBase = skinLike && Globals2.w > 0.5 ? shadowLut(A) : gradeDisplay(A, mat.z, mat.w);
    // rain and wetness (npr_rain.glsl): the game's wet/drop blocks on albedo, shadow colour, normal, smoothness and
    // specular, per program family (face = face_01 region, else skin; cloth; hair); not on the eyes or the outline
    if (rainActive() && OutlinePass < 0.5 && cls != EYE && !inIris) {
        int rainFam = cls == FACE ? (inFaceRect ? RAIN_FACE : RAIN_SKIN) : cls == SKIN ? RAIN_SKIN
                    : cls == HAIR ? RAIN_HAIR : RAIN_CLOTH;
        float rainReceiver = rainFam == RAIN_FACE ? 1.0 : hasProp ? prop.b : 1.0;
        rainSurface(rainFam, viewPos, viewNormal, nprFrame, gl_FrontFacing, V, faceRectUV,
            nprMaterialUv(propMat, texCoord0).x, nprMatRainDisable(propMat), A, shadowBase, N, smoothness, specLevel,
            metal, rainReceiver);
        if (rainFam == RAIN_FACE) {
            propB *= rainReceiver; // the drips' share of the face's receiver weight (_BaseMap.a, lit = min(ramp, a))
        }
        NoV = clamp(dot(N, V), 0.0, 1.0);
    }
    // ---- stockings: Endfield's _SILK_STOCKINGS cloth (npr_silk.glsl), its normal branch (a PMX has no
    // _SilkStockingsMask). Endfield paints the leg's skin into the texture and gives the stocking colour as C; a PMX
    // paints the stocking. So the input albedo is the skin under it (the package's stocking_skin, shadowed like skin)
    // and C.rgb the stocking texel: K = mix(MinAffect, MaxAffect, F) then shows the skin where the leg faces the view
    // and MaxAffect of the stocking colour at grazing angles, as the game's stockings look. W: the pixel's rain wetness ----
    NprSilk silk;
    if (cls == STOCKING) {
        vec3 skinA = StockingSkin * vertexColor.rgb * ColorModulator.rgb;
        vec3 skinShadow = Globals2.w > 0.5 ? shadowLut(skinA) : gradeDisplay(skinA, MatSkin.z, MatSkin.w);
        silk = nprSilk(rainActive() ? clamp(rainWet, 0.0, 1.0) : 0.0, NoV, 1.0 - smoothness, coverage * vertexColor.a,
            skinA, skinShadow, SilkDryColor, SilkWetColor, A, SilkAffect.z, SilkSpec, SilkAffect.x, SilkAffect.y, false,
            vec4(0.0));
        A = silk.albedo;
        shadowBase = silk.shadowAlbedo;
    }
    float oneMinusR = 0.96 - 0.96 * metal;
    vec3 diff = A * oneMinusR;
    if (inIris) { // EyeBrow: _EyeHighLightColor outside the iris circle, _EyeScatteringColor by alpha (E 720-733)
        diff *= nprIrisBright(max(1.0 - irisIn, catchSplat.x), irisAtlasUv);
    }
    vec3 F0 = mix(vec3(0.04 * specLevel), A, metal);
    vec3 S = shadowBase * oneMinusR * Globals0.w;
    float rough = 1.0 - smoothness;
    float a = max(rough * rough, 0.0078125);

    // ---- 3: world-up horizontal frame, back-light wrap with the camera-tilt fade (H 1630-1649, C2 1548-1557) ----
    vec3 Lh = horiz(L);
    vec3 camH = horiz(cam);
    float backLit = clamp(-dot(Lh, camH), 0.0, 1.0);
    float pitchGate = smoothstep(0.25, 0.75, 1.0 - abs(dot(cam, WorldUp)));
    float NdotL = clamp(dot(N, L) + Globals1.z, -1.0, 1.0);
    if (cls == HAIR || cls == CLOTH || cls == STOCKING) {
        float nl = dot(N, L);
        NdotL = clamp(nl + backLit * pitchGate * Globals1.w * (0.5 - 0.5 * nl * nl) + Globals1.z, -1.0, 1.0);
    }
    if (inFace) { // F 715-806, ue5ref Face.ush:217-239 + 445-457
        // light in the head's horizontal frame; the SDF is authored for one side and mirrored for the other
        vec2 f = faceL;
        // light behind the face and opposite the camera pushes the threshold toward lit (F 758-774)
        float wrapF = backLit * clamp(-f.y, 0.0, 1.0) * Globals1.w;
        float halfLight = 0.5 * clamp(mix(f.y, -0.5 * f.y * f.y + f.y + 0.5, wrapF) + Globals2.z, -1.0, 1.0);
        float t = clamp(0.5 - halfLight, 0.001, 0.999);
        float lo = max(2.0 * t - 1.0, 0.0);
        float hi = min(2.0 * t, 1.0);
        float response = abs(-aaSmoothstep(lo, hi, sdfValue, sdfWidth) - halfLight * ceil(halfLight));
        float geometric = clamp(dot(N, L) + Globals1.z, -1.0, 1.0) * 0.5 + 0.5;
        NdotL = mix(response, geometric, sdfMask.g) * 2.0 - 1.0; // rampU = lerp(response, geometric, mask.g)
    } else if (cls == FACE) { // 7: no SDF map -> head-horizontal sphere normal (EndfieldFaceMath.ush:37-42)
        vec3 hs = horiz(viewPos - HeadCenter);
        NdotL = clamp(dot(hs, L) + Globals1.z, -1.0, 1.0);
    }
    vec3 Ne = N;
    if (cls == EYE) { // 7: eyes/brows see the light projected onto the head's horizontal plane (Brow 136-183)
        vec3 Lp = normalize(HeadRight * dot(L, HeadRight) + HeadForward * dot(L, HeadForward) + 1e-5);
        NdotL = clamp(dot(N, Lp) + Globals1.z, -1.0, 1.0);
    }
    NdotL = mix(NdotL, 1.0, eyeLit); // the toon ramp's lit end (SDF / projected light on the eyeball)

    float rampU = NdotL * 0.5 + 0.5;
    vec4 ramp = rampRowAA(rdRow, rampU, footprint(rampU));
    // ramp chroma weight from the linear ramp texel, as the game samples it (sRGB texture)
    vec3 rampLin = srgbDecode(ramp.rgb);
    float rampSat = Tuning.y > 0.5 ? max3(rampLin) - min3(rampLin) : max3(ramp.rgb) - min3(ramp.rgb);
    if (cls == SKIN || cls == FACE) {
        rampSat *= NprTweak.x; // skinRampTint: the red band at the skin's light/shadow edge (1 = the game's ramp)
    }
    // view alpha: RD alpha at N.cam for hair, cloth and eyes (H 1657-1663, C2 1570-1574, Brow 180-183)
    float viewU = dot(Ne, cam) * 0.5 + 0.5;
    float viewW = footprint(viewU);
    float viewAlpha = (cls == HAIR || cls == CLOTH || cls == EYE || cls == STOCKING) ? rampRowAA(rdRow, viewU, viewW).a
                    : 1.0;
    viewAlpha = mix(viewAlpha, 1.0, eyeLit);
    float aoMask = occ * propB * viewAlpha;
    float litMask = min(ramp.a, min(occ, propB));
    // singleShadow: the receiver of the share the key light does not reach (the pack's shade, caves, indoors) holds no
    // key-light term: no self-shadow Y (there is no light there for her hair or arms to block) and no toon terminator
    // in the ambient's hue. 0.8.53, like the game's EFL_OfficialDiffuse, kept Y and the ramp there, which drew the key
    // light's shadows a second time inside the scene's shade and in caves, where that light does not exist.
    float shadeMask = ShadowCombine.x > 0.5 ? propB * viewAlpha : aoMask;
    float shadeLit = ShadowCombine.x > 0.5 ? shadeMask : litMask; // the ambient hue's receiver in that share

    // ---- light colour (S 1377-1399); the lightmap is the ambient (MC adaptation) ----
    vec3 amb = lightMapColor.rgb * Globals0.y;
    float ambLum = max(max3(amb), 1e-4);
    vec3 Lc = keyColor();
    vec3 lightCol = nprMainLight(amb, litMask, shadeLit, shadow, skyX, mapX, envAO); // npr_lights.glsl
    // local block lights (npr_lights.glsl): their share of the lightmap's block light leaves the ambient here
    vec3 localGain = localLightSplit(lightCol, amb, litMask, shadeLit, shadow, skyX, mapX, envAO);

    // ---- albedo selection + ramp tint (S 1400-1424); deep shadow graded in linear space (R:SC:133) ----
    vec3 deep = gradeDisplay(S * 0.65, 1.0, 1.2);
    vec3 baseCol = mix(deep, S, clamp(aoMask + ramp.a, 0.0, 1.0));
    baseCol = mix(baseCol, diff, litMask);
    vec3 aoAlb = S + shadeMask * (gradeDisplay(diff, 1.0, 1.2) - S);
    vec3 ramped;
    if (Tuning.y > 0.5) { // tint and luminance restore in linear (a product, so only the tint needs converting)
        vec3 tintLin = mix(vec3(1.0), rampLin, rampSat);
        vec3 baseLin = pow(max(baseCol, 0.0), vec3(2.2));
        float restore = clamp(lum(baseLin) / max(lum(baseLin * tintLin), 1e-4), 0.0, 2.44);
        ramped = baseCol * pow(tintLin * restore, vec3(1.0 / 2.2));
    } else {
        ramped = baseCol * mix(vec3(1.0), ramp.rgb, rampSat);
        ramped *= clamp(lum(baseCol) / max(lum(ramped), 1e-3), 0.0, 1.5);
    }
    vec3 albedoF = mix(aoAlb, ramped, shadow);
    vec3 diffuse = lightCol * albedoF;

    // ---- specular ----
    float lit = mix(shadeMask, litMask, shadow);
    vec3 specLight = lightCol * mix(Globals0.w, 1.0, lit) * (lit * 0.5 + 0.5);
    vec3 spec = vec3(0.0);
    // PropMaps: hair prop texel (H2 150: t20 = _MetallicGlossMap) or, without one, the gloss stand-ins (G = HairSpec.x:
    // the package's hairSpecMask.x or the hairGlossFallback config; A = hairSpecMask.y)
    vec4 hairProp = hasProp ? prop : vec4(0.0, HairSpec.x, 1.0, HairSpec.y);
    // NormalOutline: split-map BA specular normal (H2 1142-1151), the mesh normal without one
    vec3 specN = OutlinePass < 0.5 ? nprHairSpecNormal(nprFrame, propMat, nprSplitTexel) : N; // NPR_HAIR_SPECN
    vec3 localPrimary = vec3(0.0), localSecondary = vec3(0.0);
    if (cls == HAIR) { // 5: H2 1667-1752 (gloss G scales the primary F0 and the RS u, H2 1200/1689; A the secondary)
        vec3 D = normalize(HeadUp + HairAniso.w * HeadRight);
        vec3 Tb = -normalize(D - specN * dot(specN, D) + 1e-5); // N x (N x D) // NPR_HAIR_TB
        Tb = nprHairStrandBase(Tb, specN, D, hairProp.r, nprFrame); // NormalOutline: prop R blends in the uv tangent
        vec3 W = HeadRight * dot(V, HeadRight) + HeadForward * dot(V, HeadForward)
               + HeadUp * mix(0.5, dot(L, WorldUp), shadow);
        vec3 Hh = normalize(normalize(2.0 * W + shadow * L) + V);
        float peak = 0.0; // no highlight (HairAnisotropy 0): the hair line below darkens everywhere in its band
        if (HairAnisotropy > 0.5) {
            vec2 nh = normalize(vec2(dot(specN, HeadRight), dot(specN, HeadForward)) + 1e-5);
            vec2 vv = normalize(vec2(dot(V, HeadRight), dot(V, HeadForward)) + 1e-5);
            float vh = exp2(log2(max(clamp(dot(nh, vv), 0.0, 1.0), 1e-5)) * HairAniso.z);
            vec3 T1 = normalize(Tb + specN * (2.0 * HairAniso.x - 1.0));
            float lutU = clamp(strand(T1, Hh, 200.0) * hairProp.g, 0.0, 1.0);
            vec3 rawSpec = rampRow(6, lutU).rgb * lutU * vh; // facing multiplies (H2 1695-1696), not in u
            peak = max3(rawSpec);
            vec3 T2 = normalize(Tb + specN * (2.0 * HairSpec.w - 1.0));
            localPrimary = T1;
            localSecondary = T2;
            float sec = strand(T2, Hh, floor(200.0 * max(1.0 - HairSpec.z, 0.0))) * vh;
            spec = specLight * (rawSpec * (0.04 * hairProp.g) * HairAniso.y * 5.0 * rainHairSpec() // rain: H 1258
                 + sec * HairSpec2 * hairProp.a * (1.0 - clamp(peak, 0.0, 1.0))) * Globals2.x;
        }
        // PropMaps: hair line (H2 1711-1756, ue5ref Hair.ush:632-638/657-658): stripes from the _LineMap (or u x
        // _LineAmount square wave, box-filtered over the pixel) darken the diffuse by _LineIntensity inside the
        // _LineValue/_LineRange Kajiya band, except under the primary highlight, weighted by gloss G; then
        // desaturate toward _LineSaturation. Rows: (amount, value, range, intensity), (saturation, useLineMap).
        if (nprMaterialHas(propMat, NPR_LINE)) {
            vec4 lp0 = nprMatParam(propMat, 0);
            vec4 lp1 = nprMatParam(propMat, 1);
            float w = max(lineW, 1e-4);
            vec2 xe = vec2(lineX - 0.5 * w, lineX + 0.5 * w);
            vec2 F = floor(xe) * 0.5 + max(fract(xe) - 0.5, 0.0); // integral of ceil(sat(frac(x) - .5))
            float stripe = clamp((F.y - F.x) / w, 0.0, 1.0);
            if (lp1.y > 0.5 && nprMaterialHasTiled(NPR_LINE, propMat)) {
                stripe = 1.0 - nprTiledSample(NPR_LINE, propMat, lineT, lineDx, lineDy).r;
            }
            vec3 Tl = normalize(Tb + specN * (2.0 * lp0.y - 1.0));
            float band = strand(Tl, Hh, floor(200.0 * max(1.0 - lp0.z, 0.0)));
            float lf = mix(mix(1.0 - lp0.w, 1.0, stripe), 1.0, clamp(peak, 0.0, 1.0));
            float lineFactor = 1.0 + hairProp.g * band * (lf - 1.0);
            vec3 dl = diffuse * lineFactor;
            diffuse = mix(vec3(lum(dl)), dl, mix(lp1.x, 1.0, lineFactor));
        }
    } else if (cls != EYE) { // S 1432-1462, C2 1681-1716, world-up fill (R:SS:39-43)
        vec3 fill = camH + WorldUp * mix(0.5, dot(L, WorldUp), shadow);
        vec3 Hs = normalize(L * shadow + 2.0 * normalize(fill + 1e-5) + V * (2.0 + shadow));
        float NoH = dot(N, Hs);
        float a2 = a * a;
        float d = NoH * NoH * (a2 - 1.0) + 1.0;
        float Dg = a2 / max(d * d, 1e-7);
        if (cls == STOCKING) { // _SILK_STOCKINGS: GGX with its two-axis alpha along the uv tangent and bitangent
            vec3 Ts = normalize(nprFrame[0] - N * dot(N, nprFrame[0]) + 1e-5);
            float tx = dot(Ts, Hs) / silk.anisoAlpha.x;
            float by = dot(cross(N, Ts), Hs) / silk.anisoAlpha.y;
            float ds = tx * tx + by * by + NoH * NoH;
            Dg = 1.0 / max(silk.anisoAlpha.x * silk.anisoAlpha.y * ds * ds, 1e-7);
        }
        float Vis = 0.5 / (2.0 * NoV + a + 1e-4);
        vec3 F = F0;
        if (cls == CLOTH || cls == STOCKING) { // 6: F0 * SpecRamp.rgb (C2 1695-1697); the row is picked on load
            F *= rampRow(5, clamp(Dg * (a2 + 1e-4), 0.0, 1.0)).rgb;
        }
        spec = clamp(Dg * Vis - 6.1e-5, 0.0, 20.0) * F * specLight * Globals2.x;
        if (cls == STOCKING) { // the additional specular: SpecularInt x mix(SpecularMinAtMinWetness, 1, W)
            spec += silk.specular * clamp(Dg * Vis - 6.1e-5, 0.0, 20.0) * specLight * Globals2.x;
        }
        if ((cls == CLOTH || cls == STOCKING) && MapTuning.w > 0.0 && (hasProp || metal > 0.0)) {
            // PropMaps: the cloth environment reflection (Gens2_11058832 1895-1927: cube sample at reflect(-V, N), mip
            // 1.2 log2(rough) + 5, x EnvBRDF(F0); ue5ref Cloth.ush:594-604: x lerp(DarkAlbedoScale, 1, receiver)).
            // Without it a metal texel (diffuse 0.96 (1 - metal)) is black but for its GGX highlight. MC has no
            // reflection probe: the radiance is the light reaching the surface (lightCol: lightmap/sky ambient + sun),
            // dimmer toward the ground. Only cloth with prop data or metal: other models keep their look.
            // MapTuning.w = envReflection
            vec3 Rv = reflect(-V, N);
            vec3 envRad = lightCol * mix(0.45, 1.0, smoothstep(-0.6, 0.6, dot(Rv, WorldUp)));
            spec += envRad * nprEnvBRDF(F0, NoV, rainEnvRough(rough))
                * mix(Globals0.w, 1.0, ShadowCombine.x > 0.5 ? mix(propB, occ * propB, shadow) : occ * propB)
                * MapTuning.w; // rain: the wet roughness (C 1782-1783)
        }
    }
    vec3 color = diffuse + spec;
    // rain: drop glint and the spec/brightness weights of the skin and hair drops, the face's wet matcap
    color = rainColor(color, diffuse, spec, specLight, L, V, camH + WorldUp * mix(0.5, dot(L, WorldUp), shadow),
        shadow);
    color += rainWetFilm(N, V, lightCol); // ours: wet water-film reflection on skin and hair (rainWetReflection)
    vec3 clothParallax = nprClothParallax(cls == CLOTH && OutlinePass < 0.5, viewPos, N, texCoord0); // EyeBrow
    if (max3(clothParallax) > 0.0) { // cloth _ParallaxTex: linear and unlit, composed on the decoded colour
        color = pow(pow(max(color, 0.0), vec3(2.2)) + clothParallax, vec3(1.0 / 2.2));
    }

    // face _HighlightMap, sliding with the view in the head frame (F 903-906, ue5ref Face.ush:632-634)
    if (inFace && FaceFlags.y > 0.5 && OutlinePass < 0.5 && !nprBrowRevealPass()) { // reveal pass: Sampler8 = receiver
        vec2 hlUV = faceUV + vec2(dot(V, HeadRight), dot(V, HeadUp)) * HighlightVec.xy;
        color += texture(Sampler8, hlUV).rgb * HighlightVec.z * specLight;
    }
    // iris matcap on a sphere normal built from the iris texture uv (E 189-213, 834-872; ue5ref Eye.ush:140-191).
    // The frame: the eye's uv frame from screen derivatives with the iris params (EyeBrow), else the head's right/up.
    // Its uv and footprint here, in uniform control flow: the package's matcap has mipmaps (ModelPackage) and irisFilter
    // samples them by the footprint; an iris a few pixels wide minifies the 256 x 256 sphere so far that one texel per
    // pixel (0.8.53: the base level) made its bright streaks sparkle with every sub-pixel move
    vec3 matN = normalize(irisSphereR * irisSxy.x + irisSphereU * irisSxy.y + shadeN * irisSz);
    vec2 capUv = vec2(matN.x * 0.5 + 0.5, 0.5 - matN.y * 0.5); // EFL_MatcapUV, view space
    vec2 capDx = dFdx(capUv);
    vec2 capDy = dFdy(capUv);
    if (inIris && FaceFlags.z > 0.5) {
        float inside = irisIn;
        vec4 cap = IrisFilter.x > 0.5 ? textureGrad(Sampler9, capUv, capDx, capDy) : textureLod(Sampler9, capUv, 0.0);
        color += (cap.rgb * MatcapColor.a + MatcapColor.rgb * cap.a) * inside * specLight;
    }

    // highlight saturation boost (S 1495-1522)
    if (Tuning.y > 0.5) { // on linear colour, as in the game (before its tonemap)
        vec3 lc = pow(max(color, 0.0), vec3(2.2));
        float cl = lum(lc);
        float kk = clamp(cl - 0.5, 0.0, 0.5);
        color = pow(max(mix(vec3(cl), lc, 1.0 + kk * kk * Tuning.x), 0.0), vec3(1.0 / 2.2));
    } else {
        float cl = lum(color);
        float kk = clamp(cl - 0.5, 0.0, 0.5);
        color = mix(vec3(cl), color, 1.0 + kk * kk * Tuning.x);
    }

    // ---- 4: rim (S 1499-1541): axis = cross(camBack, offset) (S 1505-1513, R:LG:185); none on the face or the eyes:
    // the Eye/Brow programs have no rim term, only the thin back light (ue5ref EndfieldEyeMath.ush) ----
    vec3 rimDir = normalize(cross(cam, vec3(RimParams.x, RimParams.y, 0.0)) + 1e-5);
    float rimX = 1.0 - abs(dot(V, N));
    float rimMask = aaSmoothstep(0.8 - 0.6 * RimParams.w, 0.9 - 0.4 * RimParams.w, rimX, footprint(rimX));
    if (cls == HAIR && RimDepth.x > 0.5) { // opaque hair: depth-offset gate instead (npr_lights.glsl, H 1353-1377)
        rimMask = hairRimDepth(N, RimParams.w);
    }
    float rimOcc = min(clamp(dot(horiz(viewPos - HeadCenter), rimDir) + 1.0, 0.0, 1.0), propB); // PropMaps: x prop B
    vec3 rim = rimMask * RimColor.rgb * RimColor.a * rimOcc * clamp(dot(rimDir, N), 0.0, 1.0)
             * mix(vec3(0.25), diff, RimParams.z) * (0.35 + 0.65 * max(ambLum, lum(Lc)));
    if (cls == FACE || cls == EYE || OutlinePass > 0.5) rim = vec3(0.0);
    if (gGrade > 0.0) {
        rim *= mix(1.0, DistanceTone.w, gGrade); // distance grade: the rim light eases off
    }

    // ---- back-light / dark silhouette lift (S 1542-1579); radiance normalised, light colour not ----
    float x = dot(Lh, N);
    float wrap = 0.5 + x - 0.5 * x * x;
    vec3 blCol = mix(amb * envAO / max(max3(amb) * 0.5, 1.0), Lc, shadow);
    float bl = clamp(mix(dot(N, WorldUp) * 0.5 + 0.5, wrap, shadow), 0.0, 1.0) * Globals1.w * mix(1.0, backLit, shadow)
             * smooth01((0.4 - abs(dot(V, N))) * 5.0) * mix(1.0, smooth01((lum(diff) - 0.1) * -16.666666), shadow);
    if (OutlinePass > 0.5) bl = 0.0;
    color += rim + blCol * bl * max(diff, vec3(0.15));
    // PropMaps: emission (ue5ref Cloth.ush:655-683: added after the rim, unlit; Gens2_11058832 2907: the final
    // cb1[27].y multiplier comes after it), linear, so composed on the decoded colour
    vec3 emission = OutlinePass < 0.5 ? nprEmission(texCoord0) * MapTuning.x : vec3(0.0);
    if (max3(emission) > 0.0) {
        color = pow(pow(max(color, 0.0), vec3(2.2)) + emission, vec3(1.0 / 2.2));
    }
    // local block lights, NPR Type0 Default (npr_lights.glsl; after rim and emission as in the game's stage order)
    // Optional woven tag: blue byte 81 in the classification atlas (YSM SpecularAtlas.WOVEN). Read the
    // base texel so filtering between hair and cloth cannot invent a tag.
    // The fill occupies the last slot. A real emitter in slot zero means
    // the CPU selected local block lights for this character (FULL tier).
    float materialDetail = 0.0;
    if (localCount() > 0 && LocalPos[0].w > 0.0) {
        materialDetail = 1.0 - smoothstep(6.0, 12.0, length(HeadCenter));
    }
    float clothDetail = Minimal < -0.5 ? 1.0 - smoothstep(6.0, 12.0, length(HeadCenter)) : 0.0;
    bool inspectCloth = DebugView > 7.5 && DebugView < 8.5;
    bool tag = false;
    if ((clothDetail > 0.0 || inspectCloth) && cls == CLOTH && HasClassMap > 0.5 && OutlinePass < 0.5) {
        ivec2 size = textureSize(Sampler3, 0);
        ivec2 pixel = clamp(ivec2(texCoord0 * vec2(size)), ivec2(0), size - 1);
        tag = abs(texelFetch(Sampler3, pixel, 0).b * 255.0 - 81.0) < 8.51;
    }
    float fabricWeight = tag ? 1.0 - smoothstep(0.05, 0.40, metal) : 0.0;
    bool woven = fabricWeight > 0.0 && clothDetail > 0.0;
    if (woven) {
        color += clothDetail * fabricWeight * shadow * keyColor() * Globals0.z * Globals2.x
               * fabricSheen(A, N, L, V, a);
    }
    color += localLights(localGain, albedoF, N, V, cls, F0, a, shadow, sdfMask.g,
                         localPrimary, localSecondary, hairProp.ga, woven, metal, materialDetail, fabricWeight);

    color *= Globals0.x;
    if (cls == EYE && OutlinePass < 0.5) {
        color *= Tuning.w;
        if (inIris) { // irisBrightness: the iris disc only (not the brows, nor the catchlight texels around it)
            color *= mix(1.0, EyeSparkle.w, irisIn);
        }
        // eyeNightGlow: a little self-lit iris by night (iris disc only, not the brows), linear, after exposure, so a
        // dark night or cave adaptation does not swallow the eyes
        if (EyeGlow > 0.0 && inIris) {
            vec3 glow = pow(max(A, 0.0), vec3(2.2)) * (EyeGlow * irisIn);
            color = pow(pow(max(color, 0.0), vec3(2.2)) + glow, vec3(1.0 / 2.2));
        }
        // eyeHighlightBoost: the catchlight's HDR headroom and bloom, which the display colour cannot hold: texel x
        // _EyeHighLightColor x this, linear, added after exposure, scaled by how lit the catchlight already is
        // (its own lit colour, local and fill lights included). So the white dots are near white wherever the eye
        // gets some light, and go dark with it: it is not a self-glow. Weighted by the texel's whiteness (min
        // channel squared): the white core is boosted, its coloured halo barely
        if (EyeHighlight.x > 0.0 && irisCatch > 0.0) {
            float white = min3(A);
            float lit = smoothstep(0.02, 0.5, max3(color));
            vec3 hl = pow(max(A, 0.0), vec3(2.2)) * IrisHighlight
                * (EyeHighlight.x * irisCatch * white * white * lit);
            color = pow(pow(max(color, 0.0), vec3(2.2)) + hl, vec3(1.0 / 2.2));
        }
        if (catchSplat.y > 0.0) { // eyeHighlightHalo: the catchlights' bloom (npr_eyebrow.glsl nprCatchHalo)
            color = nprCatchHalo(color, catchSplat.y, catchCore, lightCol);
        }
    }
    color = nprWaterTint(color, albedoF);
    float preLum = receiverLum(color); // before the display transform (overlay game order)
    if (Display.x > 0.5) {
        color = displayTransform(color);
    }
    // scleraBrightness / scleraNightBrightness: a package's separate eye-white layers (displayed colour, 0.8 = 80 %)
    if (separateSclera && OutlinePass < 0.5) {
        color *= ScleraGain;
    }
    color = mix(overlayColor.rgb, color, overlayColor.a);
    color = nprDistanceGrade(color, shadow, skyX, mapX); // distance grade (aerial perspective), under the fade's tint
    color = mix(color, FogColor.rgb, FogColor.a * gFog); // aerial perspective as she fades
    // glass/water in front of her (full scene depth nearer than this fragment, which passed the opaque-depth test):
    // she shows through at TranslucentCover.y over the pack's translucent image instead of leaving a prepass ghost
    float opacity = 1.0;
    if (TranslucentCover.x > 0.5) {
        vec2 size = vec2(textureSize(SceneDepth, 0));
        float front = texelFetch(SceneDepth, ivec2(floor(gl_FragCoord.xy * size / max(ScreenSize, vec2(1.0)))), 0).r;
        opacity = front < gl_FragCoord.z - 2e-5 ? TranslucentCover.y : 1.0;
    }
    opacity *= (SheerPass > 0.5 ? coverage : 1.0) * gKeep * eyeAlpha; // eyeAlpha: eyeFilter's eye layers
    fragColor = vec4(color, opacity);
    fragReceiver = vec4(receiverClass, preLum, 0.0, 1.0);
    if (DebugView > 0.5 && OutlinePass < 0.5) {
        vec3 flatN = normalize(cross(dFdx(viewPos), dFdy(viewPos)));
        fragColor = DebugView < 1.5 ? vec4(Ng * 0.5 + 0.5, 1.0)
                  : DebugView < 3.5 ? vec4(vec3(dot(DebugView < 2.5 ? Ng : flatN, L) * 0.5 + 0.5), 1.0)
                  : DebugView < 4.5 ? vec4(ramp.a, viewAlpha, lum(rim + blCol * bl * max(diff, vec3(0.15))), 1.0)
                  : DebugView < 5.5 ? vec4(occ, envAO, mapX, 1.0)
                  : DebugView < 6.5 ? vec4(N * 0.5 + 0.5, 1.0) // NormalOutline: the normal-mapped N
                  : DebugView < 7.5 ? vec4(vec3(dot(N, L) * 0.5 + 0.5), 1.0) // and its raw N.L
                  : inspectCloth && tag ? vec4(0.78 * fabricWeight, 1.0, 0.05, 1.0)
                  : vec4(classDebug(cls, metalCode, eyeForced, inIris, irisCatch > 0.5), 1.0);
    }
}
