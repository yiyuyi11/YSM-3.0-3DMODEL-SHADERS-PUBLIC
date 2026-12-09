package com.ysmnpr.endfield;

import com.mojang.blaze3d.pipeline.RenderTarget;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

/**
 * Screen-space refraction of a character seen through water ({@code waterRefraction}, fadeMode alpha). A fading
 * character whose view rays may cross water (she is in water, or the camera is) is drawn, after her own depth prepass
 * (NprRenderer), into this layer instead of the main colour: her colour and opacity per pixel, depth-tested against the
 * NPR depth with her in it, no blending (her front-most surface only). The layer is then blended over the main colour
 * inside her screen rectangle (padded by the ripple): a pixel whose ray crosses water (its water path from the NPR
 * depth and the water surface, as npr_character.fsh nprMedia) takes the layer at a rippled offset (two animated sine
 * octaves of the screen position, about 5 waves per screen height; as real refraction, the offset grows with the
 * depth below the surface: 0 at the waterline, soft over 0.1 block, all of it at 2 blocks deep). Her under-water
 * outline moves with it: a pixel next to her takes her colour
 * when its offset lands on her under-water part (not over anything nearer than her), and a pixel of hers whose offset
 * lands off her shows what lies behind her. Seen from above, a thin brighter wavy line marks where the surface cuts her.
 * Single-sample (fading characters are). Failure is non-fatal: {@link #begin} returns false and she is drawn straight
 * into the main colour. Render thread only.
 */
final class NprWaterLayer {
    private static final String VERTEX = """
        #version 150
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D Layer;  // her colour and opacity, 0 where she is not
        uniform sampler2D Depth;  // the NPR depth: hers where she is, what lies behind her elsewhere
        uniform mat4 InvProj;
        uniform mat3 ToPlayer;    // view -> camera-relative world
        uniform vec4 Water;       // x the water surface (camera-relative world y), y 1 = camera in water,
                                  // z ripple amplitude in pixels, w ripple time
        uniform float Scale;      // ripple frequency (waterRippleScale)
        out vec4 fragColor;

        // camera-relative world position of pixel p's NPR depth
        vec3 worldAt(ivec2 p, vec2 size) {
            float z = texelFetch(Depth, p, 0).r;
            vec4 v = InvProj * vec4((vec2(p) + 0.5) / size * 2.0 - 1.0, z * 2.0 - 1.0, 1.0);
            return ToPlayer * (v.xyz / v.w);
        }

        // the water on the view ray to camera-relative point w, as npr_character.fsh nprMedia (0: none)
        float waterPath(vec3 w) {
            float d = length(w);
            if (Water.y > 0.5) {
                return w.y > Water.x && w.y > 1e-4 ? d * clamp(Water.x / w.y, 0.0, 1.0) : d;
            }
            return w.y < Water.x
                ? min(d, (Water.x - w.y) / max(abs(w.y) / max(d, 1e-4), Water.x < 0.0 ? 1e-4 : 0.2)) : 0.0;
        }

        // pixel px moved by the ripple n for a point depth blocks below the surface: the shift grows linearly with the
        // depth (offset ~ depth x the bend of the ray), soft over the first 0.1 block, the whole reach at 2 blocks
        ivec2 rippled(ivec2 px, vec2 n, float depth, vec2 size) {
            float reach = Water.z * clamp(depth * 0.5, 0.0, 1.0) * smoothstep(0.0, 0.1, depth);
            return clamp(px + ivec2(floor(n * reach + 0.5)), ivec2(0), ivec2(size) - 1);
        }

        void main() {
            ivec2 px = ivec2(gl_FragCoord.xy);
            vec2 size = vec2(textureSize(Layer, 0));
            vec4 her = texelFetch(Layer, px, 0);
            vec3 at = worldAt(px, size);
            float lineWidth = max(0.035, 1.5 * fwidth(at.y)); // before any discard: derivatives in uniform flow
            vec4 result = her;
            float w = waterPath(at);
            if (w > 0.0) {
                vec2 p = gl_FragCoord.xy / size.y * Scale;
                float t = Water.w;
                vec2 n = vec2(sin(p.y * 31.0 + p.x * 7.0 + t * 2.4) + 0.35 * sin(p.y * 71.0 - p.x * 23.0 - t * 3.4),
                              0.5 * cos(p.x * 29.0 - p.y * 9.0 - t * 2.0) + 0.25 * cos(p.x * 67.0 + p.y * 27.0 + t * 3.0));
                float depth = Water.x - at.y;
                ivec2 q = rippled(px, n, depth, size);
                vec4 moved = texelFetch(Layer, q, 0);
                if (her.a <= 0.0 && moved.a > 0.0) { // next to her: her depth where it lands bounds the reach
                    q = rippled(px, n, min(depth, Water.x - worldAt(q, size).y), size);
                    moved = texelFetch(Layer, q, 0);
                }
                if (moved.a > 0.0 && waterPath(worldAt(q, size)) > 0.0) {
                    // her refracted under-water colour; next to her only over what lies behind her
                    if (her.a > 0.0 || texelFetch(Depth, q, 0).r <= texelFetch(Depth, px, 0).r) {
                        result = moved;
                    }
                } else if (moved.a <= 0.0) {
                    result = vec4(0.0); // the ray bends off her: what lies behind her shows
                }
            }
            if (result.a <= 0.0) {
                discard;
            }
            if (Water.y < 0.5 && her.a > 0.0) { // the waterline on her, seen from above: a thin brighter wavy line
                float wave = 0.02 * sin(at.x * 3.7 + at.z * 2.9 + Water.w * 2.1)
                    + 0.012 * sin(at.z * 7.3 - at.x * 5.1 - Water.w * 3.3);
                float band = 1.0 - smoothstep(0.0, lineWidth, abs(at.y - (Water.x + wave)));
                result.rgb = mix(result.rgb, vec3(1.0), 0.3 * band);
            }
            fragColor = result; // blended SrcAlpha, 1 - SrcAlpha over the main colour, as she would have been
        }
        """;
    private static final float[] ZERO = {0f, 0f, 0f, 0f};
    private static int program = -1; // -1 not built, 0 failed (permanent: the sources are fixed)
    private static int uLayer;
    private static int uDepth;
    private static int uInvProj;
    private static int uToPlayer;
    private static int uWater;
    private static int uScale;
    private static int vao;
    private static int texture;
    private static int fbo;
    private static int width;
    private static int height;
    private static int attachedDepth = -1;
    private static boolean complete;

    private NprWaterLayer() {}

    /**
     * Binds the layer over {@code depth} (the NPR depth with her prepass) and clears it inside {@code rect} (x, y, w,
     * h in main-target pixels); the caller draws her colour passes without blending, then {@link #composite}s.
     *
     * @return false: no layer (program or framebuffer failed, nothing to clear); draw her into the main colour
     */
    static boolean begin(RenderTarget main, int depth, int[] rect) {
        if (depth == 0 || rect[2] <= 0 || rect[3] <= 0 || main.width <= 0 || main.height <= 0) {
            return false;
        }
        if (program < 0) {
            program = build();
        }
        if (program == 0) {
            return false;
        }
        if (texture == 0 || width != main.width || height != main.height) {
            GlObjects.deleteTexture(texture);
            width = main.width;
            height = main.height;
            texture = GlObjects.texture(GL11.GL_RGBA8, width, height);
            attachedDepth = -1;
        }
        if (fbo == 0) {
            fbo = GlObjects.framebuffer();
        }
        // attach() / drawBuffers() edit the bound framebuffer without DSA: bind it first. Attached on every use: the
        // NPR depth is recreated on a resize, possibly under the same name
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlObjects.attach(fbo, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture);
        GlObjects.attach(fbo, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depth);
        if (attachedDepth != depth) {
            attachedDepth = depth;
            GlObjects.drawBuffers(fbo, 1);
            var status = GlObjects.incomplete(fbo);
            complete = status.isEmpty();
            if (!complete) {
                EndfieldNpr.LOG.warn("Endfield NPR: water refraction layer incomplete ({}); drawn without it", status);
            }
        }
        if (!complete) {
            main.bindWrite(true);
            return false;
        }
        GL11.glViewport(0, 0, width, height);
        var scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(rect[0], rect[1], rect[2], rect[3]);
        GL30.glClearBufferfv(GL11.GL_COLOR, 0, ZERO);
        if (!scissor) {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
        return true;
    }

    /**
     * Blends the layer over {@code main}'s colour inside {@code rect}, rippling the pixels whose view ray crosses water:
     * {@code surface} is the water surface (camera-relative world y: hers, or the camera's with {@code cameraInWater}),
     * {@code amplitude} the ripple's pixels at 2+ blocks of water on the ray, {@code time} the ripple clock. Main bound
     * after.
     */
    static void composite(RenderTarget main, int depth, int[] rect, Matrix4f invProj, Matrix3f toPlayer, float surface,
        boolean cameraInWater, float amplitude, float time, float scale) {
        if (vao == 0) {
            vao = GlObjects.vertexArray();
        }
        RawGl.save(true);
        try {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, main.frameBufferId);
            GL11.glViewport(0, 0, main.width, main.height);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(false);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(rect[0], rect[1], rect[2], rect[3]);
            GL30.glEnablei(GL11.GL_BLEND, 0);
            GL30.glColorMaski(0, true, true, true, true);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA); // the character program's (cached) func
            GL20.glUseProgram(program);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depth);
            GL20.glUniform1i(uLayer, 0);
            GL20.glUniform1i(uDepth, 1);
            try (var stack = MemoryStack.stackPush()) {
                GL20.glUniformMatrix4fv(uInvProj, false, invProj.get(stack.mallocFloat(16)));
                GL20.glUniformMatrix3fv(uToPlayer, false, toPlayer.get(stack.mallocFloat(9)));
            }
            GL20.glUniform4f(uWater, surface, cameraInWater ? 1f : 0f, amplitude, time);
            GL20.glUniform1f(uScale, scale);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } finally {
            RawGl.restore();
        }
        main.bindWrite(true);
    }

    private static int build() {
        var vs = shader(GL20.GL_VERTEX_SHADER, VERTEX);
        var fs = shader(GL20.GL_FRAGMENT_SHADER, FRAGMENT);
        if (vs == 0 || fs == 0) {
            GL20.glDeleteShader(vs);
            GL20.glDeleteShader(fs);
            return 0;
        }
        var p = GL20.glCreateProgram();
        GL20.glAttachShader(p, vs);
        GL20.glAttachShader(p, fs);
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            EndfieldNpr.LOG.error("Endfield NPR: water refraction program link failed: {}", GL20.glGetProgramInfoLog(p));
            GL20.glDeleteProgram(p);
            return 0;
        }
        uLayer = GL20.glGetUniformLocation(p, "Layer");
        uDepth = GL20.glGetUniformLocation(p, "Depth");
        uInvProj = GL20.glGetUniformLocation(p, "InvProj");
        uToPlayer = GL20.glGetUniformLocation(p, "ToPlayer");
        uWater = GL20.glGetUniformLocation(p, "Water");
        uScale = GL20.glGetUniformLocation(p, "Scale");
        return p;
    }

    private static int shader(int type, String text) {
        var s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, text);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            EndfieldNpr.LOG.error("Endfield NPR: water refraction shader failed: {}", GL20.glGetShaderInfoLog(s));
            GL20.glDeleteShader(s);
            return 0;
        }
        return s;
    }
}
