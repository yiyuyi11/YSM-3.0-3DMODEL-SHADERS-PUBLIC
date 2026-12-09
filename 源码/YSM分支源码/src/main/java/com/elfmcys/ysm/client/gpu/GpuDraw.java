package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.accessor.VertexBufferAccessor;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.geckolib3.core.util.Color;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.mixin.client.OutlineBufferSourceAccessor;
import com.elfmcys.ysm.natives.render.GpuSkinExport;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.elfmcys.ysm.natives.render.NativeRenderer;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.OutlineBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL40C;

/**
 * Draws GPU skins (contract ~/ysm/handoff/gpuskin.md §3 C) right away in the host render type's state, exactly as
 * VertexBuffer._drawWithShader would draw the CPU writers' vertices when the type's batch is flushed: the type's
 * shader (an Iris ExtendedShader under a shader pack, which also routes the shadow pass), Sampler0-11, the vanilla
 * uniforms, the shader lights, apply, draw, clear.
 *
 * <p>
 * Spaces: an Iris ExtendedShader derives NormalMat and ModelViewMatInverse from ModelViewMat, so it draws the shared
 * model-space skin with ModelViewMat = ModelViewMat · pose; other shaders (vanilla, ysm_toon, ysm_outline, Iris
 * fallback programs) read pose-space positions and normals for fog and lighting and draw a pose-space skin with the
 * host ModelViewMat.
 *
 * <p>
 * Culling: mesh ranges draw with the type's own cull state; cube ranges always cull back faces (front faces
 * counterclockwise, clockwise when ModelViewMat · pose mirrors), since the skin carries a back copy of each no-culling
 * cube quad.
 *
 * <p>
 * Glow: OutlineBufferSource hands a glowing entity's type that has an outline type a multi-consumer: the main buffer,
 * and the outline buffer behind EntityOutlineGenerator, which keeps each vertex's position and uv and gives it the team
 * colour. Such a draw skins into the main buffer as usual, then draws the same skin again in the outline type's state
 * (the outline shader, which discards the texture's transparent texels, into the entity outline target) with the team
 * colour as the constant value of the shader's Color attribute: the glow's vertex array, set up element by element from
 * the shader's format over the skin, never enables that attribute's array. An invisible glowing entity's type is the
 * outline type itself: only that silhouette is drawn, from a skin in the outline type's own layout. A render mod that
 * draws a character in place of YSM's draw gets the same glow from {@link #drawGlow(NativeModelState,
 * OutlineBufferSource, RenderType, PoseStack.Pose, int, int)}.
 *
 * <p>
 * Execution: render thread only, serialized with NativeRenderer. A draw leaves the GL state as it found it, except
 * that a glow leaves the current value of the Color attribute at GL's initial (0, 0, 0, 1).
 */
public final class GpuDraw {
    private static final String[] SAMPLERS = new String[12];
    private static final Matrix4f MODEL_VIEW = new Matrix4f();
    /** One vertex array per vertex format and arena buffer: the format's attribute pointers over that buffer. */
    private static final Map<VertexFormat, Int2IntOpenHashMap> VERTEX_ARRAYS = new IdentityHashMap<>();
    /** Glow vertex arrays per glow shader format and arena buffer ({@link #glowVertexArray}). */
    private static final Map<VertexFormat, Int2IntOpenHashMap> GLOW_VERTEX_ARRAYS = new IdentityHashMap<>();
    private static final Set<VertexFormat> UNSUPPORTED = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final String IRIS_MODEL_VIEW = "iris_ModelViewMat";
    /** Ranges of a body draw; its glow adds the translucent ones, which the body leaves to the CPU writers. */
    private static final int[] BODY = {GpuSkinExport.RANGE_MESH_OPAQUE, GpuSkinExport.RANGE_CUBE_OPAQUE};
    private static final int[] BODY_GLOW = {GpuSkinExport.RANGE_MESH_OPAQUE, GpuSkinExport.RANGE_MESH_TRANSLUCENT,
        GpuSkinExport.RANGE_CUBE_OPAQUE, GpuSkinExport.RANGE_CUBE_TRANSLUCENT};
    private static final int[] HULL = {GpuSkinExport.RANGE_MESH_OUTLINE};
    /** The tint render mods skin with (GpuSkinnedMesh.of), so that a mod's glow reuses its character's skin. */
    private static final int WHITE = 0xFFFFFFFF;
    /** Shaders logged once for leaving a glow to the CPU writers. */
    private static final Set<String> GLOW_UNSUPPORTED = new HashSet<>();
    private static boolean irisTessellationUnknown;
    /** Draw path counters, logged every {@link #STATS_NANOS} while any draw happens (see {@link #count}). */
    private static final long STATS_NANOS = 10_000_000_000L;
    private static long statsStart;
    private static int gpuBody, gpuOutline, gpuGlow, gpuGlowMod, cpuShaderPackEntity, cpuOtherFormat,
        cpuNotPlainBuffer, cpuGlowShader, cpuGlowMod, cpuContext;

    static {
        for (int i = 0; i < SAMPLERS.length; i++) {
            SAMPLERS[i] = "Sampler" + i;
        }
    }

    private GpuDraw() {
    }

    /**
     * Draws the body: the opaque mesh and cube ranges of the skin now; the translucent partitions go through
     * {@link NativeRenderer#renderTranslucent} into the type's buffer (CPU depth sort, drawn at the batch flush).
     * Feeds spring physics like {@link NativeRenderer#render}. A glowing entity's body (class comment, Glow) is
     * followed by its glow, all ranges of the skin, or by the CPU writers' glow when the outline type's shader cannot
     * draw the skin; an invisible glowing entity's draw is the glow alone.
     *
     * <p>
     * Requires: the caller has checked that the state may be consumed for data.ctx.
     *
     * @param tint host tint; its ARGB colour as NativeRenderer.render takes it
     * @return true after the draw; false when nothing was drawn or committed and the caller should take the CPU path
     */
    public static boolean drawBody(GeoRenderData data, RenderType type, PoseStack poseStack, MultiBufferSource source,
        int light, int overlay, Color tint) {
        var state = data.modelState.getNativeState();
        if (!state.isValid() || state.getTotalVertexCount() == 0) {
            return false;
        }
        if (type.isOutline() && isOutlineSource(source)) {
            return drawSilhouette(data, type, poseStack, source, light, overlay, tint);
        }
        var glow = glow(source, type);
        var consumer = (glow == null ? source : glow.main()).getBuffer(type);
        var layout = layout(data, source, consumer);
        if (layout == null) {
            count();
            return false;
        }
        gpuBody++;
        count();
        var pose = poseStack.last();
        var argb = tint.getColor();
        var contextType = data.ctx.nativeType();
        GpuSkin skin;
        type.setupRenderState();
        try {
            var shader = RenderSystem.getShader();
            if (shader == null) {
                return false;
            }
            skin = skin(state, layout, shader, pose, light, overlay, argb);
            if (skin == null) {
                return false;
            }
            // Before anything is drawn, so that a failure leaves the whole draw to the CPU path.
            if (state.getTranslucentVertexCount() > 0
                && !NativeRenderer.renderTranslucent(consumer, pose, state, light, overlay, argb, contextType)) {
                return false;
            }
            NativeRenderer.observeDraw(state, pose, contextType);
            draw(skin, shader, type, pose, BODY, -1, 0);
        } finally {
            type.clearRenderState();
            restoreShadowCull();
        }
        if (glow != null) {
            if (drawGlow(glow.outline(), glow.argb(), skin, pose, BODY_GLOW)) {
                gpuGlow++;
            } else {
                NativeRenderer.render(source.getBuffer(glow.outline()), pose, state, light, overlay, argb,
                    contextType);
            }
        }
        return true;
    }

    /**
     * Draws the inverted-hull outline range of the skin in the hull's type (which culls back faces), followed for a
     * glowing entity by its glow like {@link #drawBody}. Like NativeRenderer.renderOutline it does not feed spring
     * physics.
     *
     * <p>
     * Requires: as {@link #drawBody}; the publication has outline vertices.
     *
     * @return true after the draw; false when nothing was drawn and the caller should take the CPU path
     */
    public static boolean drawOutline(GeoRenderData data, RenderType type, PoseStack poseStack,
        MultiBufferSource source, int light, int overlay, Color tint) {
        var state = data.modelState.getNativeState();
        if (!state.isValid()) {
            return false;
        }
        var glow = glow(source, type);
        var layout = layout(data, source, (glow == null ? source : glow.main()).getBuffer(type));
        if (layout == null) {
            count();
            return false;
        }
        gpuOutline++;
        count();
        var pose = poseStack.last();
        var argb = tint.getColor();
        GpuSkin skin;
        type.setupRenderState();
        try {
            var shader = RenderSystem.getShader();
            if (shader == null) {
                return false;
            }
            skin = skin(state, layout, shader, pose, light, overlay, argb);
            if (skin == null) {
                return false;
            }
            draw(skin, shader, type, pose, HULL, -1, 0);
        } finally {
            type.clearRenderState();
            restoreShadowCull();
        }
        if (glow != null) {
            if (drawGlow(glow.outline(), glow.argb(), skin, pose, HULL)) {
                gpuGlow++;
            } else {
                NativeRenderer.renderOutline(source.getBuffer(glow.outline()), pose, state, light, overlay, argb,
                    data.ctx.nativeType());
            }
        }
        return true;
    }

    /**
     * The glow of a character a render mod draws itself in place of YSM's draw (endfield_npr), which still owes
     * vanilla's entity outline the silhouette OutlineBufferSource would make of YSM's vertices (class comment, Glow):
     * drawn now from this frame's model-space skin of the state, the one {@link GpuSkinnedMesh#of} gives for (light,
     * overlay, white), skinned now when nobody has. Does not feed spring physics.
     *
     * <p>
     * Requires: render thread, outside any render type's state; the state is the entity's of the current level draw.
     *
     * @param source the draw's buffer source; only vanilla's OutlineBufferSource (a glowing entity's) has a glow
     * @param bodyType the type the body is drawn in: the glow goes into the outline type OutlineBufferSource gives its
     *     vertices to (bodyType itself when it is one)
     * @param pose the body's pose, as the CPU writers take it
     * @return true after the draw; false when nothing was drawn (no outline type, GPU skinning off or unsupported, no
     *     skin of the state, or an outline shader that cannot draw it): then write the glow with the CPU writers
     */
    public static boolean drawGlow(NativeModelState state, OutlineBufferSource source, RenderType bodyType,
        PoseStack.Pose pose, int light, int overlay) {
        RenderSystem.assertOnRenderThread();
        var outline = bodyType.isOutline() ? bodyType : bodyType.outline().orElse(null);
        var skin = isOutlineSource(source) && outline != null && outline.isOutline()
            ? GpuSkinnedMesh.skin(state, light, overlay, WHITE) : null;
        if (skin != null && drawGlow(outline, teamColor(source), skin, pose, BODY_GLOW)) {
            gpuGlowMod++;
            count();
            return true;
        }
        cpuGlowMod++;
        count();
        return false;
    }

    /**
     * An invisible glowing entity's draw: its type is the outline type, whose buffer OutlineBufferSource tints with the
     * team colour, so it draws only the glow, from a skin in that type's layout. Feeds spring physics like the CPU
     * writers' draw it replaces.
     */
    private static boolean drawSilhouette(GeoRenderData data, RenderType type, PoseStack poseStack,
        MultiBufferSource source, int light, int overlay, Color tint) {
        if (GpuSkinning.contextCpuReason(data.ctx) != null || !GpuSkinning.enabled()) {
            cpuContext++;
            count();
            return false;
        }
        var layout = layout(type.format(), true);
        if (layout == null) {
            count();
            return false;
        }
        var state = data.modelState.getNativeState();
        var pose = poseStack.last();
        type.setupRenderState();
        try {
            var shader = RenderSystem.getShader();
            var color = glowColor(shader, layout.format());
            if (color < 0) {
                count();
                return false;
            }
            var skin = skin(state, layout, shader, pose, light, overlay, tint.getColor());
            if (skin == null) {
                return false;
            }
            gpuGlow++;
            count();
            NativeRenderer.observeDraw(state, pose, data.ctx.nativeType());
            draw(skin, shader, type, pose, BODY_GLOW, color, teamColor(source));
            return true;
        } finally {
            type.clearRenderState();
            restoreShadowCull();
        }
    }

    /**
     * Draws ranges of a skin as the glow OutlineBufferSource makes of the CPU writers' vertices (class comment, Glow).
     *
     * @param outline the outline type
     * @param teamColor ARGB colour of every vertex
     * @return false when the outline type's shader cannot draw the skin; nothing was drawn
     */
    private static boolean drawGlow(RenderType outline, int teamColor, GpuSkin skin, PoseStack.Pose pose,
        int[] ranges) {
        outline.setupRenderState();
        try {
            var shader = RenderSystem.getShader();
            var color = glowColor(shader, skin.layout().format());
            if (color < 0) {
                return false;
            }
            draw(skin, shader, outline, pose, ranges, color, teamColor);
            return true;
        } finally {
            outline.clearRenderState();
            restoreShadowCull();
        }
    }

    /**
     * @return {@link #colorAttribute} of the glow shader over vertex arrays in format, or -1 (counted, logged once per
     *     shader) when the glow is left to the CPU writers
     */
    private static int glowColor(@Nullable ShaderInstance shader, VertexFormat format) {
        var color = shader == null ? -1 : colorAttribute(shader.getVertexFormat(), format);
        if (color < 0) {
            cpuGlowShader++;
            var name = shader == null ? "(none)" : shader.getName();
            if (GLOW_UNSUPPORTED.add(name)) {
                YesSteveModel.LOGGER.info("Entity skinning: CPU glow, the outline shader {} cannot draw vertex "
                    + "format {}", name, format);
            }
        }
        return color;
    }

    /**
     * A shader binds its attributes in its own vertex format's element order, so vertex arrays set up for format feed
     * it when format begins with the shader format's elements.
     *
     * @return the shader's Color attribute when they do, else -1 (also when the shader reads no colour)
     */
    static int colorAttribute(VertexFormat shaderFormat, VertexFormat format) {
        var wanted = shaderFormat.getElements();
        var given = format.getElements();
        if (wanted.size() > given.size()) {
            return -1;
        }
        var color = -1;
        for (int i = 0; i < wanted.size(); i++) {
            var element = wanted.get(i);
            if (!element.equals(given.get(i))) {
                return -1;
            }
            if (element.getUsage() == VertexFormatElement.Usage.COLOR) {
                color = i;
            }
        }
        return color;
    }

    /**
     * A draw of a type with an outline type through OutlineBufferSource (class comment, Glow).
     *
     * @param main the source of the type's own buffer
     * @param argb the team colour
     */
    private record Glow(MultiBufferSource main, RenderType outline, int argb) {
    }

    /**
     * @return the glow of a draw, or null when the source hands out the type's own buffer (a source other than
     *     OutlineBufferSource, or a type without an outline type), or the type is an outline type
     */
    @Nullable
    private static Glow glow(MultiBufferSource source, RenderType type) {
        if (!isOutlineSource(source) || type.isOutline()) {
            return null;
        }
        var outline = type.outline();
        if (outline.isEmpty() || !outline.get().isOutline()) {
            return null;
        }
        return new Glow(((OutlineBufferSourceAccessor)source).ysm$bufferSource(), outline.get(), teamColor(source));
    }

    /** Vanilla's OutlineBufferSource itself: a subclass may hand out other buffers. */
    private static boolean isOutlineSource(MultiBufferSource source) {
        return source.getClass() == OutlineBufferSource.class;
    }

    /** @return the ARGB team colour OutlineBufferSource gives every vertex it writes into an outline type */
    private static int teamColor(MultiBufferSource source) {
        var outline = (OutlineBufferSourceAccessor)source;
        return (outline.ysm$teamA() & 0xFF) << 24 | (outline.ysm$teamR() & 0xFF) << 16
            | (outline.ysm$teamG() & 0xFF) << 8 | outline.ysm$teamB() & 0xFF;
    }

    /**
     * Forgets the vertex arrays over an arena buffer; GpuSkinner calls it before deleting that buffer, whose name GL
     * may hand out again.
     */
    public static void releaseBuffer(int buffer) {
        RenderSystem.assertOnRenderThread();
        for (var map : List.of(VERTEX_ARRAYS, GLOW_VERTEX_ARRAYS)) {
            for (var arrays : map.values()) {
                var vertexArray = arrays.remove(buffer);
                if (vertexArray != 0) {
                    GlStateManager._glDeleteVertexArrays(vertexArray);
                }
            }
        }
    }

    /** @return the layout a GPU draw into this consumer writes, or null when the draw stays on the CPU */
    @Nullable
    private static GpuVertexLayout layout(GeoRenderData data, MultiBufferSource source, VertexConsumer consumer) {
        if (GpuSkinning.contextCpuReason(data.ctx) != null) {
            cpuContext++;
            return null;
        }
        // Multi-consumers (a glow through a source other than vanilla's OutlineBufferSource), immediate wrappers:
        // only a plain builder tells the format.
        if (!(consumer instanceof VertexBufferAccessor accessor) || !accessor.ysm$ok()) {
            cpuNotPlainBuffer++;
            return null;
        }
        if (!GpuSkinning.enabled()) {
            cpuContext++;
            return null;
        }
        return layout(accessor.ysm$vertexFormat(), false);
    }

    /**
     * @param silhouette whether the skin is drawn only as a silhouette ({@link GpuVertexLayout#silhouette})
     * @return the layout the GPU writes vertices of format in, or null (counted) when the draw stays on the CPU
     */
    @Nullable
    private static GpuVertexLayout layout(VertexFormat format, boolean silhouette) {
        // Under a shader pack Iris sets up NEW_ENTITY's attributes as its 56-byte entity format.
        if (format == DefaultVertexFormat.NEW_ENTITY && IrisCompat.isShaderPackInUse()) {
            cpuShaderPackEntity++;
            return null;
        }
        var layout = silhouette ? GpuVertexLayout.silhouette(format) : GpuVertexLayout.of(format);
        if (layout == null) {
            cpuOtherFormat++;
            if (UNSUPPORTED.add(format)) {
                YesSteveModel.LOGGER.info("Entity skinning: CPU for vertex format {} ({} bytes)", format,
                    format.getVertexSize());
            }
        }
        return layout;
    }

    /**
     * Logs the draw paths taken since the last line, at most every {@link #STATS_NANOS}: GPU body, outline (hull) and
     * glow draws, and render mods' glows (drawGlow); CPU fallbacks by reason (shader-pack NEW_ENTITY, unsupported
     * format, wrapped buffer, a glow the outline type's shader cannot draw from the skin, a render mod's glow left to
     * its CPU writers, CPU context/GUI).
     */
    private static void count() {
        var now = System.nanoTime();
        if (statsStart == 0) {
            statsStart = now;
            return;
        }
        if (now - statsStart < STATS_NANOS) {
            return;
        }
        var seconds = (now - statsStart) / 1e9;
        YesSteveModel.LOGGER.info(String.format("Entity skinning draws /s: GPU body %.1f, GPU outline %.1f, GPU glow "
            + "%.1f, GPU glow (npr) %.1f | CPU: shader-pack NEW_ENTITY %.1f, unsupported format %.1f, wrapped buffer "
            + "%.1f, glow shader %.1f, glow (npr) %.1f, CPU context/GUI %.1f", gpuBody / seconds, gpuOutline / seconds,
            gpuGlow / seconds, gpuGlowMod / seconds, cpuShaderPackEntity / seconds, cpuOtherFormat / seconds,
            cpuNotPlainBuffer / seconds, cpuGlowShader / seconds, cpuGlowMod / seconds, cpuContext / seconds));
        statsStart = now;
        gpuBody = gpuOutline = gpuGlow = gpuGlowMod = cpuShaderPackEntity = cpuOtherFormat = cpuNotPlainBuffer =
            cpuGlowShader = cpuGlowMod = cpuContext = 0;
    }

    @Nullable
    private static GpuSkin skin(NativeModelState state, GpuVertexLayout layout, ShaderInstance shader,
        PoseStack.Pose pose, int light, int overlay, int argb) {
        var skinner = GpuSkinner.get();
        if (skinner == null) {
            return null;
        }
        var modelSpace = foldsModelView(shader);
        return skinner.skin(state, layout, modelSpace, pose, light, overlay, argb, IrisCompat.getEntityId());
    }

    /**
     * VertexBuffer._drawWithShader with the skin's vertex array: the mesh ranges in the type's cull state, then the
     * cube ranges with back faces culled.
     *
     * @param ranges GpuSkinExport.RANGE_*, mesh ranges first
     * @param colorAttribute the shader's Color attribute, which reads the constant argb instead of the skin's colours
     *     (a glow, {@link #glowVertexArray}); -1: none
     */
    private static void draw(GpuSkin skin, ShaderInstance shader, RenderType type, PoseStack.Pose pose, int[] ranges,
        int colorAttribute, int argb) {
        var maxQuads = 0;
        for (var range : ranges) {
            maxQuads = Math.max(maxQuads, skin.quadCount(range));
        }
        if (maxQuads == 0) {
            return;
        }
        var modelView = RenderSystem.getModelViewMatrix();
        setUniforms(shader, skin.modelSpace() ? MODEL_VIEW.set(modelView).mul(pose.pose()) : modelView, type);
        RenderSystem.setupShaderLights(shader);
        shader.apply();
        var mode = irisTessellation() ? GL40C.GL_PATCHES : GL11C.GL_TRIANGLES;
        var constantColor = false;
        var culling = false;
        var clockwise = false;
        try {
            BufferUploader.invalidate();
            if (colorAttribute < 0) {
                GlStateManager._glBindVertexArray(vertexArray(skin));
            } else {
                GlStateManager._glBindVertexArray(glowVertexArray(skin, shader.getVertexFormat(), colorAttribute));
                constantColor = true;
                GL20C.glVertexAttrib4f(colorAttribute, (argb >> 16 & 0xFF) / 255f, (argb >> 8 & 0xFF) / 255f,
                    (argb & 0xFF) / 255f, (argb >>> 24) / 255f);
            }
            var indices = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
            indices.bind(maxQuads * 6);
            var indexType = indices.type().asGLType;
            for (var range : ranges) {
                if (skin.quadCount(range) == 0) {
                    continue;
                }
                if (!culling && GpuSkin.isCubeRange(range)) {
                    culling = true;
                    RenderSystem.enableCull();
                    if (mirrored(modelView, pose.pose())) {
                        clockwise = true;
                        GL11C.glFrontFace(GL11C.GL_CW);
                    }
                }
                drawQuads(skin, range, mode, indexType);
            }
        } finally {
            if (clockwise) {
                GL11C.glFrontFace(GL11C.GL_CCW);
            }
            if (constantColor) {
                GL20C.glVertexAttrib4f(colorAttribute, 0f, 0f, 0f, 1f);
            }
            VertexBuffer.unbind();
            shader.clear();
        }
    }

    /** The sequential quad indices 0,1,2,2,3,0 over the range's vertices. */
    private static void drawQuads(GpuSkin skin, int range, int mode, int indexType) {
        GL32C.glDrawElementsBaseVertex(mode, skin.quadCount(range) * 6, indexType, 0L,
            skin.baseVertex() + 4 * skin.firstQuad(range));
    }

    /** The uniforms VertexBuffer._drawWithShader sets, with the given ModelViewMat. */
    private static void setUniforms(ShaderInstance shader, Matrix4f modelView, RenderType type) {
        for (int i = 0; i < SAMPLERS.length; i++) {
            shader.setSampler(SAMPLERS[i], RenderSystem.getShaderTexture(i));
        }
        if (shader.MODEL_VIEW_MATRIX != null) {
            shader.MODEL_VIEW_MATRIX.set(modelView);
        }
        if (shader.PROJECTION_MATRIX != null) {
            shader.PROJECTION_MATRIX.set(RenderSystem.getProjectionMatrix());
        }
        if (shader.INVERSE_VIEW_ROTATION_MATRIX != null) {
            shader.INVERSE_VIEW_ROTATION_MATRIX.set(RenderSystem.getInverseViewRotationMatrix());
        }
        if (shader.COLOR_MODULATOR != null) {
            shader.COLOR_MODULATOR.set(RenderSystem.getShaderColor());
        }
        if (shader.GLINT_ALPHA != null) {
            shader.GLINT_ALPHA.set(RenderSystem.getShaderGlintAlpha());
        }
        if (shader.FOG_START != null) {
            shader.FOG_START.set(RenderSystem.getShaderFogStart());
        }
        if (shader.FOG_END != null) {
            shader.FOG_END.set(RenderSystem.getShaderFogEnd());
        }
        if (shader.FOG_COLOR != null) {
            shader.FOG_COLOR.set(RenderSystem.getShaderFogColor());
        }
        if (shader.FOG_SHAPE != null) {
            shader.FOG_SHAPE.set(RenderSystem.getShaderFogShape().getIndex());
        }
        if (shader.TEXTURE_MATRIX != null) {
            shader.TEXTURE_MATRIX.set(RenderSystem.getTextureMatrix());
        }
        if (shader.GAME_TIME != null) {
            shader.GAME_TIME.set(RenderSystem.getShaderGameTime());
        }
        if (shader.SCREEN_SIZE != null) {
            var window = Minecraft.getInstance().getWindow();
            shader.SCREEN_SIZE.set((float)window.getWidth(), (float)window.getHeight());
        }
        if (shader.LINE_WIDTH != null
            && (type.mode() == VertexFormat.Mode.LINES || type.mode() == VertexFormat.Mode.LINE_STRIP)) {
            shader.LINE_WIDTH.set(RenderSystem.getShaderLineWidth());
        }
    }

    private static int vertexArray(GpuSkin skin) {
        var format = skin.layout().format();
        var arrays = VERTEX_ARRAYS.computeIfAbsent(format, f -> new Int2IntOpenHashMap());
        var vertexArray = arrays.get(skin.buffer());
        if (vertexArray == 0) {
            vertexArray = GlStateManager._glGenVertexArrays();
            GlStateManager._glBindVertexArray(vertexArray);
            GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, skin.buffer());
            format.setupBufferState();
            GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            arrays.put(skin.buffer(), vertexArray);
        }
        return vertexArray;
    }

    /**
     * A glow's vertex array over an arena buffer: the glow shader format's attributes at the offsets its elements
     * have in the skin's format (colorAttribute's prefix check), except the Color attribute, whose array stays
     * disabled so the shader reads the colour as a constant. Set up element by element: Iris redirects
     * VertexFormat.setupBufferState of NEW_ENTITY, the layout of render mods' skins, under a shader pack. An arena
     * buffer holds skins of one stride.
     */
    private static int glowVertexArray(GpuSkin skin, VertexFormat shaderFormat, int colorAttribute) {
        var arrays = GLOW_VERTEX_ARRAYS.computeIfAbsent(shaderFormat, f -> new Int2IntOpenHashMap());
        var vertexArray = arrays.get(skin.buffer());
        if (vertexArray == 0) {
            vertexArray = GlStateManager._glGenVertexArrays();
            GlStateManager._glBindVertexArray(vertexArray);
            GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, skin.buffer());
            var elements = shaderFormat.getElements();
            var offset = 0L;
            for (int i = 0; i < elements.size(); i++) {
                if (i != colorAttribute) {
                    elements.get(i).setupBufferState(i, offset, skin.stride());
                }
                offset += elements.get(i).getByteSize();
            }
            GlStateManager._glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            arrays.put(skin.buffer(), vertexArray);
        }
        return vertexArray;
    }

    /**
     * The Iris shadow pass draws with culling off; a type's clear re-enables it (vanilla NO_CULL), as our cube ranges
     * do. Puts the pass's state back.
     */
    private static void restoreShadowCull() {
        if (IrisCompat.isRenderingShadow()) {
            RenderSystem.disableCull();
        }
    }

    /**
     * Iris's GlStateManager._drawElements draws GL_TRIANGLES as patches while ExtendedShader.apply() has flagged a
     * program with tessellation stages; the flag is reset whenever a program is bound.
     */
    private static boolean irisTessellation() {
        if (irisTessellationUnknown || !IrisCompat.isInstalled()) {
            return false;
        }
        try {
            return IrisState.usingTessellation();
        } catch (LinkageError e) {
            irisTessellationUnknown = true;
            return false;
        }
    }

    private static boolean foldsModelView(ShaderInstance shader) {
        return foldsModelView(shader.MODEL_VIEW_MATRIX == null ? null : shader.MODEL_VIEW_MATRIX.getName());
    }

    /**
     * Iris's ExtendedShader prefixes the vanilla uniforms with iris_ and derives NormalMat and ModelViewMatInverse from
     * ModelViewMat, so the pose folds into it; any other shader takes pose-space vertices.
     *
     * @param modelViewUniform the name of the shader's ModelViewMat uniform, null when it has none
     */
    static boolean foldsModelView(@Nullable String modelViewUniform) {
        return IRIS_MODEL_VIEW.equals(modelViewUniform);
    }

    /** @return whether modelView · pose reverses the winding (negative 3×3 determinant) */
    static boolean mirrored(Matrix4fc modelView, Matrix4fc pose) {
        return modelView.determinant3x3() * pose.determinant3x3() < 0;
    }

    /** Loaded only under Iris/Oculus 1.7+. */
    private static final class IrisState {
        static boolean usingTessellation() {
            return net.irisshaders.iris.vertices.ImmediateState.usingTessellation;
        }
    }
}
