#version 150
// Depth-only pass of the captured character (RawGl): the gbuffer depth prepass (ProjMat = the camera projection) and
// the self-shadow caster map (ProjMat = the light's orthographic projection). The position math is the same as
// npr_character.vsh and both declare gl_Position invariant, so the prepass depth equals the NPR body's depth exactly
// and its LEQUAL test passes on her own prepass.
in vec3 Position;
in vec2 UV0;

uniform mat4 ModelViewMat;
uniform mat4 Model; // pose_now * pose_at_skin^-1 of a reused skin (identity otherwise), as NprDrawBlock.model
uniform mat4 ProjMat;
uniform sampler2D ClassMap; // npr_depth.fsh
uniform float HasClassMap;

out vec2 texCoord0;
out float eyeVertex; // 1 where the class map codes the vertex's own texel EYE, as npr_character.vsh (npr_depth.fsh)

invariant gl_Position;

void main() {
    vec4 view = ModelViewMat * (Model * vec4(Position, 1.0));
    gl_Position = ProjMat * view;
    texCoord0 = UV0;
    eyeVertex = 0.0;
    if (HasClassMap > 0.5) {
        ivec2 size = textureSize(ClassMap, 0);
        float blue = texelFetch(ClassMap, clamp(ivec2(UV0 * vec2(size)), ivec2(0), size - ivec2(1)), 0).b * 255.0;
        eyeVertex = abs(blue - 5.0) < 2.5 ? 1.0 : 0.0;
    }
}
