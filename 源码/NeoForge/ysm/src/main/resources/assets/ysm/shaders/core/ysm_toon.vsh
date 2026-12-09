#version 150

#moj_import <fog.glsl>

// Same inputs as the vanilla entity shaders; lighting moves to the fragment stage for cel shading.

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV1;
in ivec2 UV2;
in vec3 Normal;

uniform sampler2D Sampler1;
uniform sampler2D Sampler2;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform int FogShape;

out float vertexDistance;
out vec4 vertexColor;
out vec4 lightMapColor;
out vec4 overlayColor;
out vec2 texCoord0;
// Normal, light, view and up directions all in view space, as 1.20 lit entities. 1.21 draws entities without the
// camera rotation in their pose: normals and Light0/1_Direction arrive in the world's orientation (in the GUI, the
// screen's), and ModelViewMat's rotation carries them into the view.
out vec3 lightNormal;
out vec3 viewPosition;
// World up in the same space, along which hair strands run.
out vec3 viewUp;

void main() {
    vec4 view = ModelViewMat * vec4(Position, 1.0);
    gl_Position = ProjMat * view;

    vertexDistance = fog_distance(Position, FogShape);
    vertexColor = Color;
    lightMapColor = texelFetch(Sampler2, UV2 / 16, 0);
    overlayColor = texelFetch(Sampler1, UV1, 0);
    texCoord0 = UV0;
    mat3 viewRotation = mat3(ModelViewMat);
    lightNormal = viewRotation * Normal;
    viewPosition = view.xyz;
    // An orthographic projection is the GUI's, whose y runs down the screen.
    viewUp = ProjMat[3][3] == 1.0 ? -viewRotation[1] : viewRotation[1];
}
