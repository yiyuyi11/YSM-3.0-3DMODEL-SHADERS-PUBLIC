#version 150
// Mode 0 (gbuffer prepass): depth only. Mode 1 (self-shadow caster): R32F caster depth, +2 when the caster is a face
// texel (a face receiver ignores those: no nose, cheek or lid shadows across the SDF-shaded face, while hair still
// shades the face and the chin the neck); iris and brow texels do not cast. A texel is a face caster when it lies in
// the profile's face rectangle (FaceRect, atlas uv): YSM's class map is not reliable there (it classes face texels
// by colour, the white sclera as cloth), and face texels it misses cast onto the face. Transparent texels (the
// OverlayShadow cards' stand-in texture among them) never write depth.
//
// Mode 2 (gbuffer prepass of a sheer model, sheerFabric): as mode 0, and no depth for a texel whose dither coverage
// (npr_sheer.glsl, computed as in npr_character.fsh) is below NPR_SHEER_OPAQUE: the body pass may leave such a texel to
// the blended sheer pass, so the pack's depth holds what lies under it and the pack shades that. npr_character.fsh
// leaves them to the sheer pass for cloth and hair only, a class it settles at the draw (YSM's class map, resolved then,
// the package's material table, its eye and sclera rectangles); this pass runs before, in the pack's gbuffer phase,
// without any of that, so it leaves them out whatever their class. Skin, face and eye texels below the threshold, which
// the body draws opaque, then only miss the pack's AO (the body covers what the pack shaded there); a texel the body
// pass skips is never in the depth. RawGl inlines the #moj_import (shaders/include).
//
// Mode 0 and 2 with a class map (eyeFilter, DepthPrepass): no depth for an eye texel (blue 5, or any texel of a triangle
// whose three corners are eye texels: npr_depth.vsh eyeVertex, as npr_character.fsh eyeTriangle) the dither left partly
// covered (nprDitherCoverage < 1): the body pass blends imported eye layers at their source alpha over the eye drawn
// before them (npr_character.fsh eyeLayer), which must pass the depth test under them. Opaque eye texels stay.
#moj_import <endfield_npr:npr_sheer.glsl>

uniform sampler2D Atlas;
uniform sampler2D ClassMap; // YSM's specular/class atlas (blue: 5 eye/brow, 155+ face)
uniform float HasClassMap;
uniform vec4 FaceRect;      // face_01 region in atlas uv (zero without a profile)
uniform int Mode;

in vec2 texCoord0;
in float eyeVertex; // npr_depth.vsh: 1 at a vertex whose own texel the class map codes EYE

out vec4 casterOut;

void main() {
    if (texture(Atlas, texCoord0).a < 0.1) {
        discard;
    }
    if (Mode == 2 && nprDitherCoverage(Atlas, texCoord0) < NPR_SHEER_OPAQUE) {
        discard;
    }
    if (Mode != 1 && HasClassMap > 0.5
        && (eyeVertex > 0.999 || abs(textureLod(ClassMap, texCoord0, 0.0).b * 255.0 - 5.0) < 2.5)
        && nprDitherCoverage(Atlas, texCoord0) < 1.0) {
        discard;
    }
    float face = 0.0;
    if (Mode == 1) {
        if (HasClassMap > 0.5) {
            float blue = texture(ClassMap, texCoord0).b * 255.0;
            if (abs(blue - 5.0) < 2.5) {
                discard;
            }
            face = blue >= 155.0 ? 2.0 : 0.0;
        }
        vec2 f = (texCoord0 - FaceRect.xy) / max(FaceRect.zw, vec2(1e-6));
        if (FaceRect.z > 0.0 && all(greaterThanEqual(f, vec2(0.0))) && all(lessThanEqual(f, vec2(1.0)))) {
            face = 2.0;
        }
    }
    casterOut = vec4(gl_FragCoord.z + face);
}
