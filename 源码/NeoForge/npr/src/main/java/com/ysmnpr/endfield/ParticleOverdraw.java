package com.ysmnpr.endfield;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.ysmnpr.endfield.mixin.ParticleEngineAccessor;
import java.util.Map;
import java.util.Queue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * World particles in front of the NPR characters where the characters are drawn after the particles: with Fabulous
 * graphics (blended over the transparency chain's composite) and under a shader pack (drawn after its composite and
 * final passes, which must not relight them). With Fancy or Fast graphics and no pack NprRenderer draws them before
 * the particles instead ({@link NprRenderer#beforeParticles}), and vanilla blends every particle, cloud and raindrop
 * over them by depth.
 *
 * <p>There the scene already holds the particles, lit, fogged and tonemapped by the pack (or composed by the chain),
 * over what lay behind her; only how much of her they cover is missing. Her pixels take the scene's colour by the
 * particles' coverage (0.8.43; 0.8.42 drew the particles again with vanilla's program, cooler and darker than Bliss's
 * smoke, so her silhouette stayed visible inside the cloud).
 *
 * <p>Per frame, at Forge's AFTER_TRIPWIRE_BLOCKS stage (translucent terrain drawn, the level's translucent particles not
 * yet: with Oculus, pack or not, the other sheets were drawn before the entities and are in the opaque depth the
 * characters test): the union of the characters' screen rectangles ({@link #RECT}, their reach boxes), a frustum
 * cropped to it, and whether a particle of a vanilla sheet lies in it. Without one nothing else happens that frame.
 * Under a pack the scene depth is copied at that point: the translucent cover test's depth without the particles (with
 * them she was blended at translucentSeeThrough under every smoke texel that wrote depth). Fabulous keeps its
 * particles out of the translucent target's depth.
 *
 * <p>Before the first character ({@link #keepBefore}): the main colour inside RECT, the scene without her. After the
 * last one ({@link #draw}): (1) the coverage, those particles drawn into an alpha-only target over the final NPR depth
 * with LEQUAL and no depth writes, accumulated with the over operator (a = a_src + a_dst (1 - a_src); the opaque sheets
 * count fully where vanilla keeps their texels, alpha >= 0.1); (2) every pixel of RECT = mix(main, scene copy,
 * coverage). Where no character drew, main is the scene copy and the mix changes nothing, so every pixel any NPR pass
 * wrote is covered by the particles in front of what it wrote: body, sheer cloth, the outline shell (by its own
 * depth), the antialiased edges, crack fill, the water layer's ripple (0.8.43 limited this to the pixels whose NPR
 * depth changed: the antialiased silhouette, whose resolved depth is one sample, left a thin outline inside the smoke).
 * Behind her a particle fails her depth. Dense smoke shows exactly the scene's smoke, thin smoke mostly her. Residual:
 * at partial coverage the scene copy's share also carries what the scene had behind the smoke at her pixels (the
 * background; under a pack its shading of her depth prepass) instead of her, and an antialiased edge pixel whose
 * resolved depth is the background's also takes smoke from between her and the background. Only the vanilla sheets: a
 * modded render type may bind a pack's program and framebuffers (Superb Warfare's soft flare does) and is left alone.
 * Render thread only.
 */
final class ParticleOverdraw {
    private static final String VERTEX = """
        #version 150
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;
    /** The scene copy at the particles' coverage, blended over main (SRC_ALPHA, ONE_MINUS_SRC_ALPHA). */
    private static final String COMPOSITE = """
        #version 150
        uniform sampler2D Scene;
        uniform sampler2D Coverage;
        out vec4 fragColor;
        void main() {
            ivec2 p = ivec2(gl_FragCoord.xy);
            float c = texelFetch(Coverage, p, 0).a;
            if (c <= 0.0) {
                discard;
            }
            fragColor = vec4(texelFetch(Scene, p, 0).rgb, c);
        }
        """;
    /** Vanilla's sheets in vanilla's order (opaque before translucent). */
    private static final ParticleRenderType[] TYPES = {ParticleRenderType.TERRAIN_SHEET,
        ParticleRenderType.PARTICLE_SHEET_OPAQUE, ParticleRenderType.PARTICLE_SHEET_LIT,
        ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT};
    /**
     * ColorModulator alpha of the opaque sheets in the coverage pass: vanilla draws their texels of alpha >= 0.1 opaque,
     * so their alpha x 10 (clamped to 1 by the target) covers fully there.
     */
    private static final float OPAQUE_COVERAGE = 10f;
    private static final float[] ZERO = {0f, 0f, 0f, 0f};
    /** Union of this frame's characters on screen (x, y, width, height in pixels of the main target). */
    static final int[] RECT = new int[4];
    private static final Matrix4f POSE = new Matrix4f();
    private static final Matrix4f PROJECTION = new Matrix4f();
    private static final Matrix4f CROP = new Matrix4f();
    private static final int[] SCISSOR = new int[4];
    private static final float[] SHADER_COLOR = new float[4];
    private static Frustum frustum;
    private static long activeFrame = -1L; // a vanilla-sheet particle lies in RECT this frame
    private static long coverFrame = -1L; // coverTexture holds this frame's scene depth before the particles
    private static int width;
    private static int height;
    private static int coverTexture;
    private static int coverFbo;
    private static int sceneTexture; // RGBA8: the main colour before the characters
    private static int sceneFbo;
    private static int coverageTexture; // RGBA8, alpha = the particles' coverage
    private static int coverageFbo; // coverage over the final NPR depth (attached per draw)
    private static int coverageDepth = -1; // the NPR depth texture attached to coverageFbo
    private static boolean complete; // the framebuffers at the current size
    private static boolean coverageComplete;
    private static int compositeProgram = -1; // -1 not built, 0 failed (permanent: the sources are fixed)
    private static int uScene;
    private static int uCoverage;
    private static int vao;

    private ParticleOverdraw() {}

    /**
     * AFTER_TRIPWIRE_BLOCKS under a pack or Fabulous, with {@link #RECT} already holding the characters' rectangle:
     * the level's view rotation and projection, the cropped frustum, the particle check and, under a pack, the cover
     * depth copy.
     */
    static void stage(long frame, Matrix4f pose, Matrix4f projection, boolean pack, RenderTarget main, Camera camera) {
        activeFrame = -1L;
        coverFrame = -1L;
        var w = main.width;
        var h = main.height;
        if (compositeProgram == 0 || RECT[2] <= 0 || RECT[3] <= 0 || w <= 0 || h <= 0) {
            return;
        }
        POSE.set(pose);
        PROJECTION.set(projection);
        // NDC x' = (x - c) / half over the rectangle, as clip-space rows: the frustum of the rectangle alone
        var x0 = RECT[0] * 2f / w - 1f;
        var x1 = (RECT[0] + RECT[2]) * 2f / w - 1f;
        var y0 = RECT[1] * 2f / h - 1f;
        var y1 = (RECT[1] + RECT[3]) * 2f / h - 1f;
        var hx = (x1 - x0) * 0.5f;
        var hy = (y1 - y0) * 0.5f;
        CROP.identity().m00(1f / hx).m11(1f / hy).m30(-(x0 + x1) * 0.5f / hx).m31(-(y0 + y1) * 0.5f / hy)
            .mul(PROJECTION);
        frustum = new Frustum(POSE, CROP);
        var cam = camera.getPosition();
        frustum.prepare(cam.x, cam.y, cam.z);
        if (!any() || !ready() || !ensure(w, h)) {
            return;
        }
        if (pack && !NprDepth.copy(coverFbo, w, h, main.getDepthTextureId(), GL11.GL_ALWAYS, false)) {
            return; // without the cover copy the smoke would also blend her as cover: nothing done this frame
        }
        activeFrame = frame;
        coverFrame = pack ? frame : -1L;
    }

    /** Whether the characters of {@code frame} get covered by the particles in front of them. */
    static boolean active(long frame) {
        return activeFrame == frame;
    }

    /** Under a pack: the scene depth before the translucent particles of {@code frame}, else 0. */
    static int coverDepth(long frame) {
        return coverFrame == frame ? coverTexture : 0;
    }

    /** A vanilla-sheet particle inside the cropped frustum (or one that is never culled). */
    private static boolean any() {
        float pt = Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        var particles = particles();
        for (var type : TYPES) {
            var queue = particles.get(type);
            if (queue == null) {
                continue;
            }
            for (var p : queue) {
                if (frustum.isVisible(p.getRenderBoundingBox(pt))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<ParticleRenderType, Queue<Particle>> particles() {
        return ((ParticleEngineAccessor)Minecraft.getInstance().particleEngine).endfieldNpr$particles();
    }

    /**
     * Before the first character draws: {@code main}'s colour, the scene without her, inside {@link #RECT}; false when
     * it cannot be kept (nothing is done over her this frame).
     */
    static boolean keepBefore(RenderTarget main) {
        if (main.width != width || main.height != height || !complete) {
            return false;
        }
        RawGl.save(false);
        try {
            GL11.glDisable(GL11.GL_SCISSOR_TEST); // blits are scissor-tested
            int x0 = RECT[0], y0 = RECT[1], x1 = RECT[0] + RECT[2], y1 = RECT[1] + RECT[3];
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.frameBufferId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneFbo);
            GL30.glBlitFramebuffer(x0, y0, x1, y1, x0, y0, x1, y1, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            return true;
        } finally {
            RawGl.restore();
        }
    }

    /**
     * After the characters: the coverage of the vanilla-sheet particles inside the frustum over {@code nprDepth} (their
     * final depth, single-sample, antialiased depth resolved into it), then RECT mixed toward the kept scene colour by
     * it. Leaves the main target bound.
     */
    static void draw(RenderTarget main, int nprDepth) {
        var w = main.width;
        var h = main.height;
        if (nprDepth == 0 || w != width || h != height || !complete) {
            return;
        }
        var scissorWasOn = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (scissorWasOn) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SCISSOR);
        }
        // 1. the coverage target over the NPR depth, cleared inside RECT: raw GL, every value put back
        RawGl.save(true);
        try {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, coverageFbo);
            if (nprDepth != coverageDepth) { // NprDepth makes a new texture on a resize
                coverageDepth = nprDepth;
                GlObjects.attach(coverageFbo, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, nprDepth);
                var status = GlObjects.incomplete(coverageFbo);
                coverageComplete = status.isEmpty();
                if (!coverageComplete) {
                    EndfieldNpr.LOG.warn("Endfield NPR: particle coverage framebuffer incomplete ({}); particles in "
                        + "front of the characters do not cover them", status);
                }
            }
            if (coverageComplete) {
                GL11.glViewport(0, 0, w, h);
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
                GL11.glScissor(RECT[0], RECT[1], RECT[2], RECT[3]);
                RawGl.colourOn(true);
                GL30.glClearBufferfv(GL11.GL_COLOR, 0, ZERO); // scissored to RECT
            }
        } finally {
            RawGl.restore();
            if (scissorWasOn) {
                GL11.glScissor(SCISSOR[0], SCISSOR[1], SCISSOR[2], SCISSOR[3]);
            }
        }
        if (!coverageComplete) {
            return;
        }
        // 2. the coverage: the particles as ParticleEngine#render sets them up (GlStateManager / RenderSystem), alpha only
        coverage(main);
        // 3. RECT toward the scene copy by the coverage
        if (scissorWasOn) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SCISSOR);
        }
        var srcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        var dstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        var srcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        var dstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        var equationRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        var equationAlpha = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        RawGl.save(true);
        try {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, main.frameBufferId);
            GL11.glViewport(0, 0, w, h);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(RECT[0], RECT[1], RECT[2], RECT[3]);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            RawGl.colourOn(true);
            GL30.glEnablei(GL11.GL_BLEND, 0);
            GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
            GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);
            GL20.glUseProgram(compositeProgram);
            GL20.glUniform1i(uScene, 0);
            GL20.glUniform1i(uCoverage, 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE0); // RawGl restores units 0 and 1
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneTexture);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, coverageTexture);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } finally {
            GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
            GL20.glBlendEquationSeparate(equationRgb, equationAlpha);
            RawGl.restore();
            if (scissorWasOn) {
                GL11.glScissor(SCISSOR[0], SCISSOR[1], SCISSOR[2], SCISSOR[3]);
            }
        }
    }

    /**
     * The particles of the vanilla sheets inside the frustum into the coverage target: depth LEQUAL against the NPR
     * depth without writing it, alpha only, over-accumulated; the opaque sheets at {@link #OPAQUE_COVERAGE}. The
     * level's projection and view rotation, the light map on (the program samples it); colour and depth masks, blend,
     * shader colour and projection put back, the main target bound at the end.
     */
    private static void coverage(RenderTarget main) {
        var mc = Minecraft.getInstance();
        var camera = mc.gameRenderer.getMainCamera();
        var pt = mc.getTimer().getGameTimeDeltaPartialTick(false);
        var light = mc.gameRenderer.lightTexture();
        System.arraycopy(RenderSystem.getShaderColor(), 0, SHADER_COLOR, 0, 4);
        GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, coverageFbo);
        GlStateManager._viewport(0, 0, width, height);
        RenderSystem.enableScissor(RECT[0], RECT[1], RECT[2], RECT[3]);
        RenderSystem.backupProjectionMatrix();
        RenderSystem.setProjectionMatrix(PROJECTION, VertexSorting.DISTANCE_TO_ORIGIN);
        light.turnOnLightLayer();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.colorMask(false, false, false, true);
        var modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.mul(POSE);
        RenderSystem.applyModelViewMatrix();
        try {
            var particles = particles();
            var textures = mc.getTextureManager();
            for (var type : TYPES) {
                var queue = particles.get(type);
                if (queue == null || queue.isEmpty()) {
                    continue;
                }
                RenderSystem.setShader(GameRenderer::getParticleShader);
                var tesselator = Tesselator.getInstance();
                
                var builder = type.begin(tesselator, textures);
                if (builder == null) continue; // texture, depth mask and blend, which the coverage replaces:
                RenderSystem.depthMask(false); // the NPR depth stays the characters' (every particle tests it)
                RenderSystem.enableBlend();
                RenderSystem.blendFuncSeparate(GlStateManager.SourceFactor.ZERO, GlStateManager.DestFactor.ONE,
                    GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
                RenderSystem.setShaderColor(1f, 1f, 1f,
                    type == ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT ? 1f : OPAQUE_COVERAGE);
                for (var p : queue) {
                    if (!frustum.isVisible(p.getRenderBoundingBox(pt))) {
                        continue;
                    }
                    p.render(builder, camera, pt);
                }
                var mesh = builder.build();
                if (mesh != null) com.mojang.blaze3d.vertex.BufferUploader.drawWithShader(mesh);
            }
        } finally {
            modelView.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setShaderColor(SHADER_COLOR[0], SHADER_COLOR[1], SHADER_COLOR[2], SHADER_COLOR[3]);
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(true);
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
            light.turnOffLightLayer();
            RenderSystem.restoreProjectionMatrix();
            RenderSystem.disableScissor();
            main.bindWrite(true);
        }
    }

    /** The composite program; false when it failed (logged once, nothing is done over her). */
    private static boolean ready() {
        if (compositeProgram < 0) {
            compositeProgram = program(COMPOSITE, "composite");
            if (compositeProgram != 0) {
                uScene = GL20.glGetUniformLocation(compositeProgram, "Scene");
                uCoverage = GL20.glGetUniformLocation(compositeProgram, "Coverage");
            }
        }
        return compositeProgram > 0;
    }

    /** The textures and framebuffers at {@code w} x {@code h}; a size change makes new textures. */
    private static boolean ensure(int w, int h) {
        if (coverTexture != 0 && w == width && h == height) {
            return complete;
        }
        if (coverFbo == 0) {
            coverFbo = GlObjects.framebuffer();
            sceneFbo = GlObjects.framebuffer();
            coverageFbo = GlObjects.framebuffer();
            vao = GlObjects.vertexArray();
        }
        GlObjects.deleteTexture(coverTexture);
        GlObjects.deleteTexture(sceneTexture);
        GlObjects.deleteTexture(coverageTexture);
        width = w;
        height = h;
        coverTexture = GlObjects.texture(GL30.GL_DEPTH_COMPONENT32F, w, h);
        sceneTexture = GlObjects.texture(GL11.GL_RGBA8, w, h);
        coverageTexture = GlObjects.texture(GL11.GL_RGBA8, w, h);
        coverageDepth = -1; // the NPR depth is attached (and the framebuffer checked) on the next draw
        RawGl.save(false);
        try {
            complete = attach(coverFbo, 0, coverTexture) & attach(sceneFbo, sceneTexture, 0);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, coverageFbo);
            GlObjects.attach(coverageFbo, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, coverageTexture);
            GlObjects.drawBuffers(coverageFbo, 1);
        } finally {
            RawGl.restore();
        }
        if (!complete) {
            EndfieldNpr.LOG.warn("Endfield NPR: particle coverage framebuffers incomplete at {}x{}; particles in front of "
                + "the characters do not cover them until the size changes", w, h);
        }
        return complete;
    }

    /** {@code colour} (0 = none) at colour attachment 0 and {@code depth} (0 = none); inside ensure's RawGl bracket. */
    private static boolean attach(int fbo, int colour, int depth) {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        if (colour != 0) {
            GlObjects.attach(fbo, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colour);
        }
        if (depth != 0) {
            GlObjects.attach(fbo, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depth);
        }
        GlObjects.drawBuffers(fbo, colour != 0 ? 1 : 0);
        return GlObjects.incomplete(fbo).isEmpty();
    }

    private static int program(String fragment, String name) {
        var vs = shader(GL20.GL_VERTEX_SHADER, VERTEX, name);
        var fs = shader(GL20.GL_FRAGMENT_SHADER, fragment, name);
        if (vs == 0 || fs == 0) {
            GL20.glDeleteShader(vs); // 0 is ignored: the one that compiled is not left behind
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
            EndfieldNpr.LOG.error("Endfield NPR: particle {} program link failed: {}", name,
                GL20.glGetProgramInfoLog(p));
            GL20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int shader(int type, String text, String name) {
        var s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, text);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            EndfieldNpr.LOG.error("Endfield NPR: particle {} shader failed: {}", name, GL20.glGetShaderInfoLog(s));
            GL20.glDeleteShader(s);
            return 0;
        }
        return s;
    }
}
