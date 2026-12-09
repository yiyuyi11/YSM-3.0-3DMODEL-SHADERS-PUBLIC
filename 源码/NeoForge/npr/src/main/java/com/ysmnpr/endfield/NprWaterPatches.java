package com.ysmnpr.endfield;

import com.elfmcys.ysm.client.compat.IrisCompat;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.Boat;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Boat water patches after the characters' opaque depth. Vanilla keeps the water surface out of a hull with a
 * depth-only box (BoatRenderer: the boat model's water patch in RenderType.waterMask(), its top face at the rim, 0.375
 * block above the seat), flushed after the late entity batches, right before the translucent terrain. Without a shader
 * pack the characters test a copy of the depth taken just after that (NprRenderer.snapshotBeforeTranslucent, since
 * 0.8.44): everything of a rider inside the hull below the rim failed against the box, and drawn after it she showed
 * the bare boat floor from the hips down. A boat with a passenger now leaves its patch here (BoatRendererMixin): it
 * goes into the main depth right after the copy, still before the water (and into the Fabulous translucent target's
 * depth, copied from the main one just before), and into a depth of the patches alone, which takes them out of the
 * translucent cover test's depth ({@link #coverDepth}): where nothing but the box lies in front of her she is not
 * blended at translucentSeeThrough over the floor either. On 1.21 with Fancy graphics NeoForge draws the opaque
 * particles between vanilla's flush and this point: a rain splash on the water inside an occupied hull is no longer
 * hidden by its patch. Under a pack (its depthtex1 is tested, not the copy), before the snapshot point has ever fired,
 * or with boatWaterPatch=false the patch stays in vanilla's batch. Render thread only.
 */
public final class NprWaterPatches {
    private static final String VERTEX = """
        #version 150
        void main() {
            vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;
    /**
     * The cover depth: the full depth where something lies in front of the nearest patch (water, glass, an opaque
     * surface), the far plane where the patch itself is the nearest surface. The patches went into both depths through
     * the same program and vertices; the formats differ by one 24-bit step at most.
     */
    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D Full;
        uniform sampler2D Patches;
        uniform vec2 Scale;
        void main() {
            float d = texelFetch(Full, ivec2(gl_FragCoord.xy * Scale), 0).r;
            float box = texelFetch(Patches, ivec2(gl_FragCoord.xy), 0).r;
            gl_FragDepth = d < box - 2e-5 ? d : 1.0;
        }
        """;

    private record Patch(ModelPart part, Matrix4f pose, Matrix3f normal, int light) {}

    private static final List<Patch> PATCHES = new ArrayList<>();
    private static final PoseStack STACK = new PoseStack();
    private static final int[] SIZE = new int[2];
    private static ByteBufferBuilder bytes;
    private static boolean inLevel; // LevelRenderer#renderLevel, up to the snapshot point
    private static boolean deferring; // the boat BoatRenderer is drawing leaves its patch here
    private static boolean skipping; // ... or draws none (skips)
    private static long patchFrame = -1; // the patch-only depth holds this frame's patches
    private static int program = -1; // -1 not built, 0 failed
    private static int uFull;
    private static int uPatches;
    private static int uScale;
    private static int vao;
    private static int patchFbo;
    private static int patchTexture;
    private static int coverFbo;
    private static int coverTexture;
    private static int width;
    private static int height;
    private static boolean complete;

    private NprWaterPatches() {}

    /** LevelRenderer#renderLevel starts (LevelRendererMixin): the entity pass to come may defer patches. */
    public static void beginLevel() {
        inLevel = true;
        deferring = false;
        PATCHES.clear();
    }

    /**
     * BoatRenderer#render starts (BoatRendererMixin): whether this boat's water patch is drawn at all, and whether it
     * waits for the snapshot. None ({@link #skips}) for a boat out of the water (on land or ice there is no water surface
     * to keep out of the hull, but a shader pack still took the depth-only box for a translucent surface and shaded the
     * rider's legs below it as under water), nor under a pack for an occupied boat unless boatWaterPatchPack: the pack
     * then draws the water surface inside the hull instead of its water fog and light over the rider (0.8.51).
     */
    public static void boat(Boat boat) {
        skipping = skips(boat);
        deferring = !skipping && inLevel && boat.isVehicle() && NprRenderer.snapshotLive() && NprShaders.ready()
            && NprConfig.bool("enabled") && NprConfig.bool("boatWaterPatch") && !IrisCompat.isShaderPackInUse();
    }

    private static boolean skips(Boat boat) {
        return NprConfig.bool("enabled") && (!boat.isInWater()
            || boat.isVehicle() && IrisCompat.isShaderPackInUse() && !NprConfig.bool("boatWaterPatchPack"));
    }

    /**
     * Whether {@code entity} rides a boat whose renderer draws a water patch: BoatRenderer's own test (not under water),
     * a hull model (the bamboo raft's has none), and not skipped here ({@link #skips}).
     */
    static boolean patched(Entity entity) {
        return entity.getVehicle() instanceof Boat boat && !boat.isUnderWater() && boat.getVariant() != Boat.Type.BAMBOO
            && !skips(boat);
    }

    /**
     * BoatRenderer's water patch draw (BoatRendererMixin): dropped when its boat skips it, kept with its pose when its
     * boat defers it (both true), else the caller draws it into vanilla's waterMask batch.
     */
    public static boolean defer(ModelPart patch, PoseStack poseStack, int light) {
        if (skipping) {
            skipping = false;
            return true;
        }
        if (!deferring) {
            return false;
        }
        deferring = false;
        var pose = poseStack.last();
        PATCHES.add(new Patch(patch, new Matrix4f(pose.pose()), new Matrix3f(pose.normal()), light));
        return true;
    }

    /**
     * Right after the opaque snapshot, before the translucent terrain (NprRenderer.snapshotBeforeTranslucent): the
     * deferred patches into the main depth and, with Fabulous graphics, the translucent target's, as vanilla's waterMask
     * batch would have left them; with {@code cover} (characters to draw over this frame's snapshot) also into the
     * patch-only depth for {@link #coverDepth}. The framebuffer bindings are put back.
     */
    static void flush(boolean cover) {
        inLevel = false;
        deferring = false;
        patchFrame = -1;
        if (PATCHES.isEmpty()) {
            return;
        }
        var mc = Minecraft.getInstance();
        var main = mc.getMainRenderTarget();
        var drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        var readFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        try {
            main.bindWrite(false);
            draw();
            var translucent = mc.levelRenderer.getTranslucentTarget();
            if (translucent != null) { // Fabulous: its depth was copied from the main one before this point
                translucent.bindWrite(false);
                draw();
            }
            if (cover && ensure(main.width, main.height)) {
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, patchFbo);
                RenderSystem.depthMask(true);
                RenderSystem.clearDepth(1.0);
                RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
                draw();
                patchFrame = NprLod.frame;
            }
        } finally {
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
            PATCHES.clear();
        }
    }

    /** After the level (NprRenderer.renderAll): patches the snapshot point did not take (it did not fire) are dropped. */
    static void endLevel() {
        inLevel = false;
        deferring = false;
        PATCHES.clear();
    }

    /**
     * The translucent cover test's depth this frame (NprRenderer.drawAll): {@code full}, the scene depth with the
     * translucent terrain, where a deferred patch is the nearest surface taken to the far plane; {@code full} itself
     * when no patch was deferred this frame or the pass cannot run.
     */
    static int coverDepth(int full, long frame) {
        if (patchFrame != frame || full == 0 || !complete || !ready()) {
            return full;
        }
        GlObjects.size(full, SIZE);
        RawGl.save(false);
        try {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, coverFbo);
            GL11.glViewport(0, 0, width, height);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_ALWAYS);
            GL11.glDepthMask(true);
            GL20.glUseProgram(program);
            GL20.glUniform1i(uFull, 0);
            GL20.glUniform1i(uPatches, 1);
            GL20.glUniform2f(uScale, (float)SIZE[0] / width, (float)SIZE[1] / height);
            GL13.glActiveTexture(GL13.GL_TEXTURE0); // RawGl restores units 0 and 1
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, full);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, patchTexture);
            GL30.glBindVertexArray(vao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            return coverTexture;
        } finally {
            RawGl.restore();
        }
    }

    /** The kept patches through vanilla's waterMask type into the bound framebuffer (its depth only). */
    private static void draw() {
        var type = RenderType.waterMask();
        if (bytes == null) {
            bytes = new ByteBufferBuilder(type.bufferSize());
        }
        var builder = new BufferBuilder(bytes, type.mode(), type.format());
        for (var patch : PATCHES) {
            var pose = STACK.last();
            pose.pose().set(patch.pose());
            pose.normal().set(patch.normal());
            patch.part().render(STACK, builder, patch.light(), OverlayTexture.NO_OVERLAY);
        }
        var mesh = builder.build();
        if (mesh != null) {
            type.draw(mesh);
        }
    }

    /** The patch-only and cover depths (DEPTH_COMPONENT32F, depth-only framebuffers) at w x h. */
    private static boolean ensure(int w, int h) {
        if (patchTexture != 0 && w == width && h == height) {
            return complete;
        }
        var drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        var readFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        try {
            if (patchFbo == 0) {
                patchFbo = GlObjects.framebuffer();
                coverFbo = GlObjects.framebuffer();
            }
            GlObjects.deleteTexture(patchTexture);
            GlObjects.deleteTexture(coverTexture);
            width = w;
            height = h;
            patchTexture = GlObjects.texture(GL30.GL_DEPTH_COMPONENT32F, w, h);
            coverTexture = GlObjects.texture(GL30.GL_DEPTH_COMPONENT32F, w, h);
            complete = attach(patchFbo, patchTexture) && attach(coverFbo, coverTexture);
            return complete;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
        }
    }

    private static boolean attach(int fbo, int texture) {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GlObjects.attach(fbo, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, texture);
        GlObjects.drawBuffers(fbo, 0);
        var status = GlObjects.incomplete(fbo);
        if (!status.isEmpty()) {
            EndfieldNpr.LOG.warn("Endfield NPR: boat water patch depth framebuffer incomplete at {}x{} ({}); riders' "
                + "legs in a boat are drawn see-through until the size changes", width, height, status);
        }
        return status.isEmpty();
    }

    private static boolean ready() {
        if (program < 0) {
            program = build();
            if (program > 0) {
                vao = GlObjects.vertexArray();
            }
        }
        return program > 0;
    }

    private static int build() {
        var vs = shader(GL20.GL_VERTEX_SHADER, VERTEX);
        var fs = shader(GL20.GL_FRAGMENT_SHADER, FRAGMENT);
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
            EndfieldNpr.LOG.error("Endfield NPR: boat water patch program link failed: {}",
                GL20.glGetProgramInfoLog(p));
            GL20.glDeleteProgram(p);
            return 0;
        }
        uFull = GL20.glGetUniformLocation(p, "Full");
        uPatches = GL20.glGetUniformLocation(p, "Patches");
        uScale = GL20.glGetUniformLocation(p, "Scale");
        return p;
    }

    private static int shader(int type, String text) {
        var s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, text);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            EndfieldNpr.LOG.error("Endfield NPR: boat water patch shader failed: {}", GL20.glGetShaderInfoLog(s));
            GL20.glDeleteShader(s);
            return 0;
        }
        return s;
    }
}
