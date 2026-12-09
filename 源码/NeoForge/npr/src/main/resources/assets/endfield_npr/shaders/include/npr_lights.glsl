// =====================================================================================================
// npr_lights.glsl (imported by npr_character.fsh after its helpers): the main light colour, local block lights and the
// hair depth rim.
//
// Main light colour: S 1377-1399 with the MC adaptation (the lightmap is the ambient). One function, so that the local
// lights can evaluate it twice: with the full lightmap ambient and with the block-light share taken out.
//
// Local lights (LocalLights.java): up to 4 light-emitting blocks near a FULL character, shaded like the game's NPR
// punctual light Type0 "Default" (ue5ref Modules/EndfieldPunctualLighting.ush:138-150 EFL_SourceDefaultColor,
// 300-349 surface / 249-269 hair / 362-384 eye / 208-215 face; added after rim and emission, Stages/Cloth.ush stage 16):
//   color * weight * DefaultDiffuse * lerp(back * BackContrast, 1, sat(N.L + 0.5)), back = 0.25 cloth/hair/eye,
//   0.5 skin/face, limited by 1 / max(1, max3(color * weight) * lerp(0.75, 0.5, 1 - mainShadow)); BackContrast and
//   BrightLimit at their defaults (1, 1); plus the additional GGX on cloth/skin/face (hair and eye: diffuse only here).
// MC has no light entities and its block light is already in the lightmap ambient, so the lights do not add energy:
// the lightmap's block-light share at her eyes, LM(block, sky) - LM(0, sky), times LocalParams.y (re-aimed share) times
// the part of the block level the found lights explain, is taken out of the ambient (through nprMainLight, so its
// non-linear MC adaptation is honoured) and handed to the lights, each with its share of the brightness at her eyes,
// MC's block-light falloff (level = emission - Manhattan distance in world blocks, brightness f / (4 - 3f)) relative to
// her eyes, and divided by the sphere mean of the Type0 profile, 0.5 (1 + back): averaged over all normals, a light
// returns exactly the ambient it took (LocalParams.z = 1).
//
// Hair depth rim (opaque hair; ue5ref
// EndfieldPunctualLighting.ush:600-657, EndfieldOutlineMath.ush:172): the CP8 rim gate is
// smoothstep(0.1, 0.2, depth(screenUV + normalize(N_view.xy) * (h/w, 1) * rimWidth * 0.006) - pixel depth), the scene
// depth at a point offset along the screen normal, against this pixel's view depth (m = blocks). The depth must hold
// her own depth (the pack depth with her gbuffer prepass), so the rim lights the silhouette against what lies behind
// it, not the inside of the hair.
// =====================================================================================================

uniform sampler2D Sampler2;  // vanilla lightmap (also read by the vertex stage): x block level, y sky level
uniform vec4 LocalParams;    // x light count (0 = off), y block-light share re-aimed (localLightShare x the part of
                             // her block level the lights explain, LocalLights.java), z intensity, w specular scale
uniform mat4 LocalPos;       // column i: light i (block centre) in view space, w = its emission level
uniform mat4 LocalTint;      // column i: rgb tint (1,1,1 = the lightmap's own colour), w = its level at her eyes
uniform vec4 RimDepth;       // x 1 = hair rim gated by SceneDepth, yz smoothstep range (blocks)

// litMask: the lit share's receiver (min(ramp, self-shadow Y, prop B)); shadeLit: the receiver of the share the key light
// does not reach, which whitens the ambient hue there (singleShadow: no key-light term, npr_character.fsh shadeMask;
// litMask as up to 0.8.53)
vec3 nprMainLight(vec3 amb, float litMask, float shadeLit, float shadow, float skyX, float mapX, float envAO) {
    float ambLum = max(max3(amb), 1e-4);
    vec3 skyHue = SkyColor / max(max3(SkyColor), 1e-4);
    vec3 ambHue = mix(amb / ambLum, mix(vec3(1.0), skyHue, 0.45), clamp(skyBlock.x, 0.0, 1.0));
    vec3 ambL = mix(ambHue, vec3(1.0), litMask * Globals1.y);
    float kShadow = min(ambLum * 0.35 + 0.65, 1.5);
    // * ambLum: MC adaptation (dark at night/indoors); in the pack's sun shadow under open sky the sky-light lightmap
    // overstates the ambient (it does not see the canopy), so it keeps SceneShadow2.x of it
    vec3 shadowAmb = mix(ambHue, vec3(1.0), shadeLit * Globals1.y) * kShadow * Globals1.x * ambLum * envAO
        * mix(1.0, mix(SceneShadow2.x, 1.0, mapX), skyX);
    vec3 LcDesat = mix(vec3(lum(keyColor())), keyColor(), litMask);
    return mix(shadowAmb, (ambL * clamp(ambLum, 0.0, 1.5) * 0.35 * envAO + LcDesat) * Globals0.z, shadow);
}

// vanilla LightTexture.getBrightness (overworld): f / (4 - 3f), f = level / 15
float mcBrightness(float level) {
    float f = clamp(level / 15.0, 0.0, 1.0);
    return f / (4.0 - 3.0 * f);
}

int localCount() {
    return OutlinePass > 0.5 ? 0 : min(int(LocalParams.x + 0.5), 4);
}

// Takes the local lights' share out of lightCol (computed from the full ambient amb) and returns it: the light colour
// the local lights re-aim. vec3(0) without local lights, so lightCol stays exactly as before.
vec3 localLightSplit(inout vec3 lightCol, vec3 amb, float litMask, float shadeLit, float shadow, float skyX,
                     float mapX, float envAO) {
    int n = localCount();
    if (n == 0) {
        return vec3(0.0);
    }
    vec3 noBlock = texelFetch(Sampler2, ivec2(0, int(skyBlock.x * 15.0 + 0.5)), 0).rgb;
    vec3 blockShare = max(lightMapColor.rgb - noBlock, 0.0) * Globals0.y;
    vec3 rest = nprMainLight(amb - blockShare * clamp(LocalParams.y, 0.0, 1.0), litMask, shadeLit, shadow, skyX, mapX,
        envAO);
    vec3 gain = max(lightCol - rest, 0.0);
    lightCol = rest;
    return gain;
}

// The local lights' colour for this texel (added after rim and emission, before exposure). gain: localLightSplit;
// albedo: the prepared diffuse before the main light (the game's DefaultDiffuse); maskG: the face SDF mask's geometric
// weight (1 off the face).
// The fill light (LocalLights.fill, dark scenes only) is the last slot, marked LocalPos.w < 0: LocalTint.rgb is its
// absolute colour (no ambient taken, no MC falloff, not scaled by LocalParams.z), shaded with the same Type0 profile.
// Broad fiber reflection. The grazing response follows the view and fades
// at the light terminator so folds keep their shape when the camera moves.
vec3 fabricSheen(vec3 dye, vec3 N, vec3 L, vec3 V, float alpha) {
    float nl = max(dot(N,L), 0.0);
    float nv = clamp(dot(N,V), 0.0, 1.0);
    vec3 hv = L + V;
    vec3 h = hv * inversesqrt(max(dot(hv,hv), 1e-6));
    float nh = clamp(dot(N,h), 0.0, 1.0);
    float invR = 1.0 / max(alpha, 0.4);
    float d = (2.0 + invR) * pow(max(1.0 - nh*nh, 0.0), 0.5*invR) / 6.2831853;
    float vis = 0.25 / max(nl + nv - nl*nv, 1e-4);
    vec3 tint = mix(vec3(0.42), sqrt(clamp(dye, 0.0, 1.0)), 0.55);
    return tint * nl * (1.5*d*vis + 0.22*(1.0-nv)*(1.0-nv));
}

vec3 localLights(vec3 gain, vec3 albedo, vec3 N, vec3 V, int cls, vec3 F0, float alpha, float shadow, float maskG,
                 vec3 primary, vec3 secondary, vec2 hairMask, bool woven, float metallic, float detail, float fabricWeight) {
    int n = localCount();
    if (n == 0) {
        return vec3(0.0);
    }
    float back = (cls == SKIN || cls == FACE) ? 0.5 : 0.25;
    float meanF = 0.5 * (1.0 + back); // sphere mean of lerp(back, 1, sat(N.L + 0.5))
    // face: the back-contrast normal is the head's horizontal hemisphere normal blended to N by the mask's G
    // (EndfieldPunctualLighting.ush:211-213)
    vec3 Nb = cls == FACE ? normalize(mix(horiz(viewPos - HeadCenter), N, maskG) + 1e-5) : N;
    bool specOn = cls != HAIR && cls != EYE;
    float total = 0.0;
    for (int i = 0; i < 4; i++) {
        if (i < n && LocalPos[i].w >= 0.0) {
            total += mcBrightness(LocalTint[i].w);
        }
    }
    vec3 sum = vec3(0.0);
    vec3 fillSum = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        if (i >= n) {
            break;
        }
        vec4 P = LocalPos[i];
        vec4 T = LocalTint[i];
        vec3 toL = P.xyz - viewPos;
        bool isFill = P.w < 0.0;
        vec3 c;
        vec3 directFloor = vec3(0.0);
        if (isFill) {
            c = T.rgb;
        } else {
            vec3 w = abs(ViewToPlayer * toL); // world axes: MC light falls off by Manhattan block steps
            float atEyes = mcBrightness(T.w);
            float falloff = min(mcBrightness(P.w - (w.x + w.y + w.z)) / max(atEyes, 1e-4), 2.0);
            float weight = atEyes / max(total, 1e-4);
            c = gain * T.rgb * (weight * falloff / meanF);
            // Daylight or a strong key can hide an emitter in the lightmap difference.
            // Supply the missing direct diffuse only on surfaces facing that emitter.
            vec3 warmBlock = vec3(1.0, 0.82, 0.64);
            directFloor = warmBlock * T.rgb * (0.85 * atEyes * falloff * weight * clamp(LocalParams.y, 0.0, 1.0));
            float facing = clamp(dot(Nb, toL) * inversesqrt(max(dot(toL, toL), 1e-8)), 0.0, 1.0);
            sum += albedo * max(directFloor - c, vec3(0.0)) * facing;
        }
        c /= max(1.0, max3(c) * mix(0.75, 0.5, 1.0 - shadow)); // BrightLimit 1
        float d2 = dot(toL, toL);
        vec3 L = d2 > 1e-8 ? toL * inversesqrt(d2) : vec3(0.0);
        // added term by term into sum as before (the same float order for the block lights), the fill apart
        vec3 diffuse = c * albedo * mix(back, 1.0, clamp(dot(Nb, L) + 0.5, 0.0, 1.0));
        if (isFill) {
            fillSum += diffuse;
        } else {
            sum += c * albedo * mix(back * 0.45, 1.0, max(dot(Nb, L), 0.0)) * (meanF / (0.25 + 0.75 * back * 0.45));
        }
        // Local wrap approximates warm diffuse transport across the skin
        // terminator. Keep its width in normal space, independent of the view.
        if (detail > 0.0 && !isFill && (cls == FACE || cls == SKIN)) {
            float edge = clamp(1.0 - abs(dot(Nb, L)) / 0.42, 0.0, 1.0);
            sum += max(c, directFloor) * albedo * vec3(0.16, 0.055, 0.018)
                 * (detail * edge * edge);
        }
        if (specOn) { // EFL_SourceGGXAdditional, roughness lerp 0, times N.L (mixWeight)
            vec3 H = normalize(L + V + 1e-5);
            float noH = dot(N, H);
            float a2 = alpha * alpha;
            float den = noH * noH * (a2 - 1.0) + 1.0;
            float noV = clamp(dot(N, V), 0.0, 1.0);
            float brdf = clamp(a2 / max(den * den, 1e-7) * (0.5 / (2.0 * noV + alpha + 1e-4)) - 6.1e-5, 0.0, 20.0);
            vec3 spec = c * F0 * (brdf * LocalParams.w * Globals2.x * clamp(dot(N, L), 0.0, 1.0));
            // A finite emitter spans more of the mirror lobe at close range.
            // Broaden the GGX distribution before evaluation to keep a smooth peak.
            if (detail > 0.0 && !isFill && cls == CLOTH && metallic > 0.0) {
                float nl = clamp(dot(N, L), 0.0, 1.0);
                float nh = clamp(noH, 0.0, 1.0);
                float vh = clamp(dot(V, H), 0.0, 1.0);
                const float radius = 0.20; // effective emitting radius, blocks
                float angularVariance = 0.25 * radius * radius / (d2 + radius * radius);
                float width2 = min(a2 + angularVariance, 1.0);
                float divisor = (1.0 - nh * nh) + nh * nh * width2;
                float distribution = width2 / max(divisor * divisor, 1e-9);
                float visibility = 0.5 / max(nl * sqrt(noV * noV * (1.0 - width2) + width2)
                                          + noV * sqrt(nl * nl * (1.0 - width2) + width2), 1e-5);
                vec3 fresnel = F0 + (1.0 - F0) * pow(1.0 - vh, 5.0);
                float response = distribution * visibility * nl;
                float softPeak = response / (1.0 + response / 12.0);
                vec3 metalSpec = max(c, directFloor) * fresnel * (softPeak * LocalParams.w * Globals2.x);
                spec = mix(spec, metalSpec, detail * clamp(metallic, 0.0, 1.0));
            }
            if (woven && !isFill) {
                vec3 fiber = max(c, directFloor) * fabricSheen(albedo, N, L, V, alpha);
                spec = mix(spec, 0.55 * spec + fiber * LocalParams.w * Globals2.x, detail * fabricWeight);
            }
            if (isFill) {
                fillSum += spec;
            } else {
                sum += spec;
            }
        } else if (detail > 0.0 && !isFill && cls == HAIR && HairAnisotropy > 0.5) {
            vec3 hv = L + V;
            float h2 = dot(hv, hv);
            if (h2 > 1e-6) {
                vec3 h = hv * inversesqrt(h2);
                float first = strand(primary, h, 80.0) * hairMask.x;
                float second = strand(secondary, h, max(8.0, 64.0 * (1.0 - HairSpec.z))) * hairMask.y;
                vec3 bands = vec3(0.20 * HairAniso.y * first) + 0.30 * HairSpec2 * second;
                sum += detail * c * bands * (max(dot(N, L), 0.0) * LocalParams.w * Globals2.x);
            }
        }
    }
    return sum * LocalParams.z + fillSum;
}

// Opaque hair's CP8 rim gate from the scene depth (SceneDepth holds her depth prepass when RimDepth.x is set).
float hairRimDepth(vec3 N, float width) {
    float l2 = dot(N.xy, N.xy);
    vec2 dir = l2 > 0.0 ? N.xy * inversesqrt(l2) : vec2(0.0); // view space and GL window space: x right, y up
    vec2 inv = 1.0 / max(ScreenSize, vec2(1.0));
    vec2 uv = clamp(gl_FragCoord.xy * inv + dir * vec2(ScreenSize.y * inv.x, 1.0) * (width * 0.006), inv, 1.0 - inv);
    vec2 size = vec2(textureSize(SceneDepth, 0));
    float d = texelFetch(SceneDepth, ivec2(min(uv * size, size - 1.0)), 0).r;
    float sceneDepth = ProjMat[3][2] / (d * 2.0 - 1.0 + ProjMat[2][2]); // view depth (blocks) of the sampled point
    return smoothstep(RimDepth.y, RimDepth.z, sceneDepth + viewPos.z);
}
