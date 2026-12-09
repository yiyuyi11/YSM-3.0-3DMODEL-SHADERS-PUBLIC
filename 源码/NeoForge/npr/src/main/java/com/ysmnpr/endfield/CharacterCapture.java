package com.ysmnpr.endfield;

import com.elfmcys.ysm.api.rendering.event.RenderModelEvent;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import com.elfmcys.ysm.natives.render.NativeRenderer;
import com.elfmcys.ysm.natives.render.RenderContextType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OutlineBufferSource;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.joml.Matrix3d;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector3f;

/**
 * Takes over YSM's draw of an opaque humanoid-import mesh in the level: YSM's native skinning writes the vertices
 * (view space) straight into the character's {@link GpuArena} cell and the event is cancelled, so neither YSM's toon
 * program nor a shader pack's gbuffer program draws the body; the shadow pass is left alone so the character still
 * casts shadows. GUI, first-person and translucent models stay with YSM. Entities outside the view frustum never get
 * here: EntityRenderDispatcher culls them before YSM's renderer runs.
 *
 * <p>Every main-pass YSM character is registered with {@link NprLod}, which picks its tier (FULL / REDUCED NPR, or
 * YSM's own path) and animation interval. When the character's pose was not re-extracted since its last skin (the
 * animation mixin held it back), the stored skin is drawn again with {@code pose_now * pose_at_skin^-1} as its model
 * matrix instead of running the native skinning: positions, normals and the camera stay exact, only the pose and the
 * baked light/overlay are as old as the last update.
 */
final class CharacterCapture {
    private static final MeshBuffer MESH = new MeshBuffer();
    /** This capture's YSM GPU skin (YsmGpuSkin.of fills it; one capture at a time). */
    private static final YsmGpuSkin.Skin GPU_SKIN = new YsmGpuSkin.Skin();
    /** CPU target of a REDUCED/MINIMAL skin that becomes a rain anchor reference (one, shared; FULL uses slot.cpu). */
    private static CpuMesh anchorSkin;
    private static final Vector3f WORLD_OFFSET = new Vector3f();
    private static final Vector3f FORWARD = new Vector3f();
    private static final Vector3f RIGHT = new Vector3f();
    private static final Vector3f UP = new Vector3f();
    private static final Vector3f HEAD_FORWARD = new Vector3f();
    private static final Vector3f HEAD_RIGHT = new Vector3f();
    private static final Vector3f HEAD_UP = new Vector3f();
    private static final Vector3f HEAD_CENTER = new Vector3f();
    private static final Vector3f OFFSET = new Vector3f();
    private static final PoseStack CLONE = new PoseStack();
    // NativeRenderer.observeDraw for frames that reuse the stored skin
    private static final Matrix4d DRAW_TO_WORLD = new Matrix4d();
    private static final Matrix4d DRAW_POSE = new Matrix4d();
    private static final Matrix3d INVERSE_VIEW = new Matrix3d();
    private static final Vector3d LEVEL_DOWN = new Vector3d(0, -1, 0);

    private CharacterCapture() {}

    static void onRenderModel(RenderModelEvent event) {
        if (event.isCanceled()) {
            return;
        }
        var data = event.renderData();
        var ctx = data.ctx;
        if (ctx == null || !ctx.immutable() || !(event.target() instanceof Entity entity)) {
            return;
        }
        // GeoModelStateMixin: the owner's main render data (immutable level/shadow contexts only)
        var owner = (Object)data.modelState instanceof NprAnimLod lod ? lod : null;
        if (owner != null && (ctx.level() || ctx.irisShadow())) {
            owner.endfieldNpr$seen(NprLod.frame);
        }
        var shadowPass = ctx.irisShadow() || IrisCompat.isRenderingShadow();
        if (shadowPass && !NprConfig.bool("packShadowCast") && entity instanceof LivingEntity && NprShaders.ready()
            && NprConfig.bool("enabled") && data.modelState.getModel() != null && data.modelState.getModel().hasMesh()
            && !data.modelState.hasTranslucentVertices()) {
            event.setCanceled(true); // packShadowCast=false: an NPR character is not drawn into the pack's shadow map
            return;
        }
        // past the end of the distance fade (NprRenderer.pastFade) she is gone on every path: no shadow either (the fog
        // distance noted by this frame's main pass, or the last one)
        if (shadowPass && entity instanceof LivingEntity
            && NprRenderer.pastFade(entity.position().distanceTo(Minecraft.getInstance().gameRenderer.getMainCamera()
                .getPosition()))) {
            event.setCanceled(true);
            return;
        }
        if (!ctx.level() || shadowPass || ctx.firstPersonMod() || ctx.inventory() || ctx.paperDoll()
            || ctx.offScreen()) {
            return;
        }
        NprRenderer.noteFog(); // this frame's fog distance, while the entity pass still holds it
        var state = data.modelState;
        var model = state.getModel();
        var living = entity instanceof LivingEntity l ? l : null;
        var eligible = living != null && NprShaders.ready() && NprConfig.bool("enabled") && model != null
            && model.hasMesh() && !state.hasTranslucentVertices();
        var mc = Minecraft.getInstance();
        var pt = mc.getTimer().getGameTimeDeltaPartialTick(false);
        var camera = mc.gameRenderer.getMainCamera();
        var cam = camera.getPosition();
        var pos = entity.getPosition(pt);
        var height = entity.getBbHeight();
        var m11 = RenderSystem.getProjectionMatrix().m11();
        var zoom = zoom(m11); // the LOD tiers divide the distance by the zoom
        var local = entity == mc.player;

        if (eligible) {
            NprRenderer.PROJECTION.set(RenderSystem.getProjectionMatrix());
            NprRenderer.MODEL_VIEW.set(RenderSystem.getModelViewMatrix());
            // view -> world rotation of this frame; its transpose takes world vectors into the captured view space.
            NprRenderer.WORLD_TO_VIEW.rotation(Minecraft.getInstance().gameRenderer.getMainCamera().rotation()).transpose();
            NprRenderer.cameraYaw = camera.getYRot();
            NprRenderer.cameraPitch = camera.getXRot();
            headBasis(living, pt, pos, cam);
        }
        // debug crowd: copies of the local player's character, drawn first so the real draw is the last spring
        // observation of the shared model state
        var clones = eligible && local ? Math.min((int)NprConfig.f("debugClones"), 63) : 0;
        var spacing = NprConfig.f("debugCloneSpacing");
        var yaw = (float)Math.toRadians(camera.getYRot());
        for (var k = 1; k <= clones; k++) {
            var j = k - 1 < 2 ? k - 1 : k; // 5-wide rows away from the camera; the real character holds row 0 centre
            var col = (j % 5 - 2) * spacing;
            var row = (j / 5) * spacing;
            var ox = -Mth.cos(yaw) * col - Mth.sin(yaw) * row;
            var oz = -Mth.sin(yaw) * col + Mth.cos(yaw) * row;
            var dx = pos.x + ox - cam.x;
            var dy = pos.y + height * 0.5 - cam.y;
            var dz = pos.z + oz - cam.z;
            var distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            var e = NprLod.observe(NprLod.key(entity.getId(), k), size(height, m11, distance), distance / zoom, true,
                null, false);
            NprRenderer.WORLD_TO_VIEW.transform((float)ox, 0f, (float)oz, OFFSET);
            var pose = CLONE.last();
            pose.pose().set(event.pose().last().pose()).translateLocal(OFFSET);
            pose.normal().set(event.pose().last().normal());
            if (e.tier != NprLod.YSM && capture(event, e, null, pose, OFFSET)) {
                glowOutline(event, pose, state.getNativeState(), ctx.nativeType());
            } else if (!NprRenderer.pastFade(distance)) { // past the fade end not even YSM draws her
                var start = NprTiming.on ? System.nanoTime() : 0L;
                // YSM's own draw: GPU skinning where YSM applies it, the glow of a glowing clone included
                if (!YsmGpuDraw.body(data, event.renderType(), CLONE, event.buffer(), event.light(), event.overlay(),
                    event.color())) {
                    NativeRenderer.render(event.buffer().getBuffer(event.renderType()), pose, state.getNativeState(),
                        event.light(), event.overlay(), event.color(), ctx.nativeType());
                }
                if (NprTiming.on) {
                    NprTiming.ysm(System.nanoTime() - start);
                }
            }
        }

        var dx = pos.x - cam.x;
        var dy = pos.y + height * 0.5 - cam.y;
        var dz = pos.z - cam.z;
        var distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        var e = NprLod.observe(NprLod.key(entity.getId(), 0), size(height, m11, distance), distance / zoom, eligible,
            owner, local);
        if (e.tier != NprLod.YSM && capture(event, e, owner, event.pose().last(), null)) {
            glowOutline(event, event.pose().last(), state.getNativeState(), ctx.nativeType());
            event.setCanceled(true);
        } else if (NprRenderer.pastFade(distance)) {
            event.setCanceled(true); // YSM's own draw (YSM tier, or no capture) does not fade: none past the end
        }
    }

    /**
     * A glowing entity's silhouette for vanilla's entity outline (team colour): NPR draws the character itself, so
     * only the outline buffer of the dispatcher's OutlineBufferSource gets it, drawn by YSM from its GPU skin with this
     * pose (a clone's view-shifted one included), or YSM's vertices written there by the CPU writers.
     */
    private static void glowOutline(RenderModelEvent event, PoseStack.Pose pose,
        com.elfmcys.ysm.natives.render.NativeModelState state, RenderContextType type) {
        if (event.buffer() instanceof OutlineBufferSource outlines
            && !YsmGpuDraw.glow(state, outlines, event.renderType(), pose, event.light(), event.overlay())) {
            event.renderType().outline().ifPresent(outline -> NativeRenderer.render(outlines.getBuffer(outline), pose,
                state, event.light(), event.overlay(), event.color(), type));
        }
    }

    /** Projected height as a fraction of the screen height (perspective: h * m11 / (2 z)). */
    private static float size(float height, float m11, double distance) {
        return (float)(height * m11 / (2.0 * Math.max(distance, 0.05)));
    }

    /**
     * The zoom of a projection over the FOV setting (m11 x tan(fov / 2), at least 1: a spyglass or scope), by which the
     * LOD tiers (and the distance grade, NprRenderer.setFrame) divide the camera distance.
     */
    static double zoom(float m11) {
        return Math.max(m11 * Math.tan(Math.toRadians(Minecraft.getInstance().options.fov().get()) * 0.5), 1.0);
    }

    /**
     * Captures one character (the real one, or a clone shifted by {@code offset} in view space) into its slot, or
     * reuses the slot's stored skin.
     *
     * @param owner the YSM owner of a real character (null for clones)
     * @return false when nothing was captured (YSM draws it)
     */
    private static boolean capture(RenderModelEvent event, NprLod.Entry e, NprAnimLod owner, PoseStack.Pose pose,
        Vector3f offset) {
        var data = event.renderData();
        var state = data.modelState;
        var model = state.getModel();
        var frame = NprLod.frame;
        if (!NprRenderer.canSubmit()) {
            return false; // the frame's draw table is full: YSM draws it, the event is not cancelled
        }
        GpuArena.ensureConfigured();
        var slot = e.slot != null ? e.slot : (e.slot = new NprRenderer.Slot());
        var vertexCount = state.getVertexCount();
        var nativeState = state.getNativeState();
        // the rain record first (RainWet): while it rains on her, a FULL/REDUCED slot without rain anchors for this skin
        // takes a fresh skin, which becomes the reference the anchors are built from (RainAnchors); MINIMAL draws no rain
        var c = NprRenderer.acquire();
        RainWet.capture(c, (LivingEntity)event.target(), Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false),
            Minecraft.getInstance().gameRenderer.getMainCamera().getPosition(), offset);
        c.boatRider = NprWaterPatches.patched((LivingEntity)event.target());
        var anchor = c.rainWord != 0 && e.tier != NprLod.MINIMAL && GpuArena.anchorsUsable();
        var full = e.tier == NprLod.FULL;
        if (YsmGpuSkin.usable() && YsmGpuSkin.of(nativeState, event.light(), event.overlay(), 0xFFFFFFFF, GPU_SKIN)) {
            // YSM skinned her on the GPU this frame (once for the shadow and main passes and us), in model space: her
            // draws read YSM's buffer, with the pose as their model matrix; no CPU skin, copy or reuse here
            GpuSkins.capture(c, slot, GPU_SKIN, full, anchor, pose.pose());
            c.model.set(pose.pose());
            if (owner != null) {
                observeDraw(nativeState, pose); // the springs' draw transform: YSM's own draw is cancelled
            }
            e.skinFrame = frame;
        } else if (!captureCpu(event, e, owner, pose, offset, slot, c, full, anchor)) {
            NprRenderer.release(c);
            return false; // YSM draws it as usual
        }
        c.slot = slot;
        c.tier = e.tier;
        c.texture = data.texture;
        c.modelHash = data.owner instanceof AnimatableEntity<?> o ? o.getModelHash() : null;
        var host = Minecraft.getInstance().getTextureManager().getTexture(data.texture,
            MissingTextureAtlasSprite.getTexture());
        c.atlas = host.getId();
        c.host = host; // class map: resolveClassMap, at draw time (it may upload a texture)
        c.headForward.set(HEAD_FORWARD);
        c.headRight.set(HEAD_RIGHT);
        c.headUp.set(HEAD_UP);
        c.headCenter.set(HEAD_CENTER);
        if (offset != null) {
            c.headCenter.add(offset);
        }
        c.light = event.light();
        c.rainAnchored = slot.anchored(slot.vertices);
        c.size = e.size; // projected height from this frame's (possibly zoomed) projection, as the LOD uses
        c.local = offset == null && event.target() == Minecraft.getInstance().player;
        reach(c, (Entity)event.target(), offset);
        // FULL and REDUCED: into the pack's gbuffer depth now, while its gbuffer phase runs (see DepthPrepass), so
        // its SSAO and contact shadows see them; MINIMAL skips the extra depth pass. Not while she touches a fluid:
        // the pack refracts the water's background sideways, so the gbuffer it lit at her depth (terrain behind
        // her) would show through the water beside her legs, where the NPR pass does not cover it (NprRenderer
        // draws her submerged part under the water's translucent cover). A sheer model (sheerFabric, her package as
        // uploaded now) in a tier with a sheer pass (FULL; REDUCED with lodMidSheer) leaves the texels of her sheer
        // cloth out (DepthPrepass), so the pack shades what lies under them and NprRenderer can blend the cloth over
        // it; in the other tiers the cloth is YSM's opaque dither. eyeFilter: with her class map (once uploaded) it also
        // leaves her partly covered eye texels out, which the body pass blends over the eye drawn before them
        // (npr_depth.fsh; NprRenderer.eyeFilterLevel). Nor while part of her may fade (NprRenderer.mayFade: distance
        // or water): where she is see-through or dithered out the pack's shading of its cleared gbuffer at her depth
        // would show.
        c.fading = NprRenderer.mayFade(c, c.bodyOrigin.length());
        var prepass = e.tier <= NprLod.REDUCED && IrisCompat.isShaderPackInUse() && NprConfig.bool("depthPrepass")
            && !((Entity)event.target()).isInFluidType() && !c.fading;
        var sheer = prepass && NprRenderer.sheerTier(e.tier) && NprConfig.bool("sheerFabric")
            && ModelPackages.sheer(c.modelHash);
        var eyeMap = prepass && NprConfig.bool("eyeFilter") ? uploadedClassMap(host) : 0;
        c.prepassed = prepass && DepthPrepass.draw(slot, NprRenderer.MODEL_VIEW, c.model, NprRenderer.PROJECTION,
            c.atlas, sheer, eyeMap);
        c.sheerPrepassed = c.prepassed && sheer;
        c.prepassEyes = c.prepassed && eyeMap != 0;
        NprRenderer.submit(c);
        return true;
    }

    /**
     * The CPU skin (YSM without GPU skinning, or with it off): NativeRenderer.render into the character's arena cell,
     * through its CPU copy for FULL, or the stored skin reused while her pose was not re-extracted.
     *
     * @return false when YSM could not skin her (then YSM draws her)
     */
    private static boolean captureCpu(RenderModelEvent event, NprLod.Entry e, NprAnimLod owner, PoseStack.Pose pose,
        Vector3f offset, NprRenderer.Slot slot, Captured c, boolean full, boolean anchor) {
        var data = event.renderData();
        var state = data.modelState;
        var model = state.getModel();
        var frame = NprLod.frame;
        var vertexCount = state.getVertexCount();
        var nativeState = state.getNativeState();
        if (slot.gpuPage != null) {
            slot.free(); // GPU skins before (GPU skinning just went off): the model-space reference and anchors go
            e.skinFrame = -1L;
        }
        // The slot is keyed by entity: after a model switch, /ysm model reload or the end of an import, its stored skin,
        // CPU copy and card runs belong to the previous model. Drop them, or the reuse path below kept drawing the old
        // model (seen in game: switching pelica -> vrm1_sample still showed Pelica while YSM's own path was right).
        // YSM's mesh LOD changes the vertex count, not the model: a level switch keeps the slot (its cell only grows,
        // so walking back and forth across a level boundary never reallocates) and re-skins; the card runs rescan on
        // the new count. FULL characters are normally at level 0 (YSM keeps a tenth of the screen and up there).
        var sameModel = slot.sameModel(model, nativeState, data.texture);
        var same = sameModel && slot.vertices == vertexCount;
        if (!sameModel && slot.copy >= 0) {
            slot.free();
            e.skinFrame = -1L;
        }
        // real character: reuse while its pose has not been re-extracted since the skin; clone: own interval. A FULL
        // character also needs its last skin on the CPU (overlay card runs, self-shadow fit).
        var lastExtract = owner != null ? owner.endfieldNpr$lastExtract() : -1L;
        var reuse = NprLod.animLodOn && same && slot.cell.capacity() >= vertexCount
            && (!full || slot.cpuSkin) && (!anchor || slot.anchored(vertexCount))
            && (owner != null ? lastExtract >= 0 && e.skinFrame >= lastExtract
                : offset != null && NprLod.reuse(frame, e.interval(), e.stagger, e.skinFrame));
        if (reuse) {
            c.model.set(pose.pose()).mul(slot.captureInverse);
            if (owner != null) {
                observeDraw(nativeState, pose);
            }
            NprTiming.reused();
            return true;
        }
        slot.reserve(vertexCount);
        var copy = slot.copy < 0 ? 0 : 1 - slot.copy;
        var start = NprTiming.on ? System.nanoTime() : 0L;
        var waited = GpuArena.fenceWaitNanos;
        var target = GpuArena.beginWrite(slot.cell, copy); // waits for the copy's last draw in either case
        // FULL: written on the CPU (slot.cpu). REDUCED/MINIMAL write straight into the cell, except for the one skin
        // that becomes their rain anchor reference: it goes through the shared anchorSkin to be read back
        var reference = anchor && !slot.anchored(vertexCount);
        var skin = full ? slot.cpu != null ? slot.cpu : (slot.cpu = new CpuMesh())
            : reference ? anchorSkin != null ? anchorSkin : (anchorSkin = new CpuMesh()) : null;
        if (skin != null) {
            target = skin.reserve(slot.cell.capacity());
        }
        MESH.begin(target, slot.cell.capacity());
        var ok = NativeRenderer.render(MESH, pose, nativeState, event.light(), event.overlay(), 0xFFFFFFFF,
            data.ctx.nativeType());
        var t1 = NprTiming.on ? System.nanoTime() : 0L;
        if (!ok || MESH.overflow || MESH.count < 4) {
            return false;
        }
        if (skin != null) {
            skin.count = MESH.count;
        }
        // FULL: the CPU copy goes into the cell, measuring its box on the way (self-shadow fit, MSAA rectangle)
        GpuArena.endWrite(slot.cell, copy, MESH.count, skin,
            full && (SelfShadow.enabled() || NprMsaa.wanted() > 0) ? SelfShadow.boxFrame() : null);
        if (reference) {
            slot.cell.writeAnchors(skin.data, MESH.count, NprRenderer.MODEL_VIEW, c.bodyRight, c.bodyUp,
                c.bodyForward, c.bodyOrigin);
            slot.anchorCell = slot.cell;
            slot.anchorVertices = vertexCount;
        }
        if (NprTiming.on) {
            var wait = GpuArena.fenceWaitNanos - waited;
            NprTiming.capture(t1 - start - wait);
            NprTiming.upload(System.nanoTime() - t1 + wait);
        }
        slot.copy = copy;
        slot.quads = MESH.count / 4;
        slot.captured(model, nativeState, vertexCount, data.texture);
        slot.cpuSkin = full;
        slot.capturePose.set(pose.pose());
        slot.capturePose.invert(slot.captureInverse);
        e.skinFrame = frame;
        c.model.identity();
        return true;
    }

    /**
     * Where the character may draw, for the MSAA rectangle of characters without a CPU box (REDUCED, MINIMAL): its hit
     * box at the interpolated position, grown by its largest dimension plus a block on every side (a model may be
     * scaled, or carry hair, props or wings beyond the hit box); camera-relative world space, clone offset included.
     */
    private static void reach(Captured c, Entity entity, Vector3f offset) {
        var mc = Minecraft.getInstance();
        var pt = mc.getTimer().getGameTimeDeltaPartialTick(false);
        var cam = mc.gameRenderer.getMainCamera().getPosition();
        var p = entity.getPosition(pt);
        if (offset != null) {
            NprRenderer.WORLD_TO_VIEW.transformTranspose(offset, WORLD_OFFSET); // a rotation: transpose = inverse
        } else {
            WORLD_OFFSET.zero();
        }
        var hw = entity.getBbWidth() * 0.5f;
        var h = entity.getBbHeight();
        var m = Math.max(2f * hw, h) + 1f;
        var x = (float)(p.x - cam.x) + WORLD_OFFSET.x;
        var y = (float)(p.y - cam.y) + WORLD_OFFSET.y;
        var z = (float)(p.z - cam.z) + WORLD_OFFSET.z;
        var r = c.reach;
        r[0] = x - hw - m;
        r[1] = x + hw + m;
        r[2] = y - m;
        r[3] = y + h + m;
        r[4] = z - hw - m;
        r[5] = z + hw + m;
    }

    /** View-space head basis and centre of the real character (shared by its clones). */
    private static void headBasis(LivingEntity entity, float pt, net.minecraft.world.phys.Vec3 pos,
        net.minecraft.world.phys.Vec3 cam) {
        var worldToView = NprRenderer.WORLD_TO_VIEW;
        var yaw = (float)Math.toRadians(Mth.rotLerp(pt, entity.yHeadRotO, entity.yHeadRot));
        var pitch = (float)Math.toRadians(entity.getViewXRot(pt));
        var forward = FORWARD.set(-Mth.sin(yaw) * Mth.cos(pitch), -Mth.sin(pitch), Mth.cos(yaw) * Mth.cos(pitch));
        var right = forward.cross(0f, 1f, 0f, RIGHT);
        if (right.lengthSquared() < 1e-6f) {
            right.set(-Mth.cos(yaw), 0f, -Mth.sin(yaw));
        }
        right.normalize();
        var up = right.cross(forward, UP).normalize();
        worldToView.transform(forward, HEAD_FORWARD);
        worldToView.transform(right, HEAD_RIGHT);
        worldToView.transform(up, HEAD_UP);
        worldToView.transform((float)(pos.x - cam.x), (float)(pos.y + entity.getEyeHeight() - cam.y),
            (float)(pos.z - cam.z), HEAD_CENTER);
    }

    /**
     * What {@code NativeRenderer.render} records for spring bones before it skins (NativeRenderer.observeDraw, LEVEL
     * context): the model-to-world transform of this draw, so springs keep following the host motion on frames that
     * reuse the stored skin.
     */
    private static void observeDraw(com.elfmcys.ysm.natives.render.NativeModelState state, PoseStack.Pose pose) {
        DRAW_TO_WORLD.set(RenderSystem.getModelViewMatrix()).mul(DRAW_POSE.set(pose.pose()));
        var camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        DRAW_POSE.set(INVERSE_VIEW.rotation(Minecraft.getInstance().gameRenderer.getMainCamera().rotation()));
        DRAW_POSE.mul(DRAW_TO_WORLD, DRAW_TO_WORLD);
        DRAW_TO_WORLD.m30(DRAW_TO_WORLD.m30() + camera.x).m31(DRAW_TO_WORLD.m31() + camera.y)
            .m32(DRAW_TO_WORLD.m32() + camera.z);
        state.observeDraw(DRAW_TO_WORLD, LEVEL_DOWN, RenderContextType.LEVEL.id());
    }

    /**
     * The class map of a captured character (NprRenderer's draw, outside entity rendering, before grouping), with
     * {@code c.classMapSource} saying where it came from. With a shader pack YSM hands its specular atlas (the class
     * codes in blue) to the pack's PBR loader, which uploads it only when YSM draws the model in the pack's gbuffer
     * pass; the NPR capture replaces that draw, so the texture can have no image at all: every texel then read blue 0,
     * cloth (no eye, face or skin class). classMapUpload: such a texture is uploaded through YSM's own toonSpecular()
     * (the no-pack path's loader: the same texture object and image; a later load by the pack decodes and uploads the
     * same image again).
     */
    static void resolveClassMap(Captured c) {
        c.classMap = 0;
        c.classMapSource = SOURCE_NONE;
        if (!(c.host instanceof CustomPBRTextureSet set)) {
            return;
        }
        if (IrisCompat.isShaderPackInUse()) {
            var specular = set.getSpecular();
            if (specular == null) {
                return;
            }
            if (NprConfig.bool("classMapUpload") && !uploaded(specular)) {
                var toon = set.toonSpecular();
                c.classMapSource = SOURCE_UPLOADED;
                c.classMap = toon != null ? toon.getId() : 0;
                return;
            }
            c.classMapSource = SOURCE_PACK;
            c.classMap = specular.getId();
            return;
        }
        var specular = set.toonSpecular();
        c.classMapSource = SOURCE_TOON;
        c.classMap = specular != null ? specular.getId() : 0;
    }

    /**
     * eyeFilter: the class map for her depth prepass under a shader pack (npr_depth.fsh then leaves her partly covered
     * eye texels out), only once its texture holds an image: the prepass runs in the pack's gbuffer phase, before
     * resolveClassMap may upload it at the draw. 0 = none yet.
     */
    private static int uploadedClassMap(net.minecraft.client.renderer.texture.AbstractTexture host) {
        if (!(host instanceof CustomPBRTextureSet set)) {
            return 0;
        }
        var specular = set.getSpecular();
        return specular != null && uploaded(specular) ? specular.getId() : 0;
    }

    /**
     * Whether the capture's texture object is still the one the texture manager holds for its location. YSM releases
     * the textures of a render target it closes (an evicted one) from the texture manager, which deletes their GL names
     * ({@link Captured#atlas} and the class map with them); a capture made before that must not be drawn.
     */
    static boolean textureLive(Captured c) {
        return c.host != null && Minecraft.getInstance().getTextureManager().getTexture(c.texture,
            MissingTextureAtlasSprite.getTexture()) == c.host;
    }

    static final int SOURCE_NONE = 0;     // not a YSM PBR texture set, or no specular texture
    static final int SOURCE_PACK = 1;     // getSpecular() under a shader pack, as the pack's PBR loader left it
    static final int SOURCE_TOON = 2;     // toonSpecular() without a pack
    static final int SOURCE_UPLOADED = 3; // toonSpecular() under a pack: getSpecular() had no image (classMapUpload)
    private static final String[] SOURCES = {"none (not a YSM PBR texture set, or no specular texture)",
        "getSpecular (pack)", "toonSpecular (no pack)",
        "toonSpecular (pack's getSpecular had no image: uploaded, classMapUpload)"};
    private static final String[] TIERS = {"FULL", "REDUCED", "MINIMAL", "YSM"};
    /** Textures known to hold an image (level 0 non-empty), so the GL query runs until it has one. */
    private static final java.util.Map<Object, Boolean> UPLOADED = new java.util.WeakHashMap<>();
    private static final int[] SIZE = new int[2];

    private static boolean uploaded(net.minecraft.client.renderer.texture.AbstractTexture texture) {
        if (UPLOADED.containsKey(texture)) {
            return true;
        }
        GlObjects.size(texture.getId(), SIZE);
        if (SIZE[0] > 0 && SIZE[1] > 0) {
            UPLOADED.put(texture, Boolean.TRUE);
            return true;
        }
        return false;
    }

    /**
     * One log line per character slot whenever what decides its eye shading changes (model texture, shader pack, class
     * map and its getter, package, iris rectangle and parameters, tier), at most 8 per model texture: the class map's GL
     * id and level-0 size (0 = never uploaded) and its blue code read back at the centres of the iris and face
     * rectangles (5 = eye, 160 = face, 0 = an empty texture: cloth). The eye keys reach the iris when it is EYE class
     * (class map or iris rectangle) and the full body runs (MINIMAL: only eyeBrightness).
     */
    static void logState(Captured c) {
        var p = c.profile;
        var packageFound = p != ModelPackages.generic();
        var eye = EyeBrow.data(p);
        var pack = IrisCompat.isShaderPackInUse();
        var state = (packageFound ? 1 : 0) | (c.classMap != 0 ? 2 : 0) | c.classMapSource << 2
            | (p.irisUv != null ? 1 << 4 : 0) | (eye.iris() != null ? 1 << 5 : 0)
            | (NprConfig.bool("irisTerms") ? 1 << 6 : 0) | (pack ? 1 << 7 : 0) | c.tier << 8
            | eye.irisRects().size() << 10;
        var slot = c.slot;
        if (slot.logTexture != c.texture) {
            slot.logTexture = c.texture;
            slot.logState = -1;
            slot.logLines = 0;
        }
        if (slot.logState == state || slot.logLines >= 8) {
            return;
        }
        slot.logState = state;
        slot.logLines++;
        var w = 0;
        var h = 0;
        var irisBlue = "-";
        var faceBlue = "-";
        if (c.classMap != 0) {
            GlObjects.size(c.classMap, SIZE);
            w = SIZE[0];
            h = SIZE[1];
            if (w > 0 && h > 0) {
                irisBlue = p.irisUv != null ? blueAt(c.classMap, w, h, p.irisUv) : "no iris rect";
                faceBlue = p.faceUv != null ? blueAt(c.classMap, w, h, p.faceUv) : "no face rect";
            }
        }
        EndfieldNpr.LOG.info("Endfield NPR eyes: {} (model {}, {}): shader pack {}, class map {} via {}, level 0 {}x{}, "
                + "blue at the iris centre {} (5 = eye), face centre {} (160 = face), package {}, iris rect {}, iris "
                + "params {}, iris rects {}, tier {}", c.texture, c.modelHash, c.host.getClass().getSimpleName(),
            pack ? "yes" : "no", c.classMap,
            SOURCES[c.classMapSource], w, h, irisBlue, faceBlue, packageFound ? "found" : "generic (none or not read)",
            p.irisUv != null ? "yes" : "no",
            eye.iris() == null ? "no" : NprConfig.bool("irisTerms") ? "yes" : "yes (irisTerms=false: unused)",
            eye.irisRects().size(), TIERS[Math.min(c.tier, TIERS.length - 1)]);
    }

    /** The class map's blue code at the centre of an atlas-uv rectangle (one texel read back; diagnostics only). */
    private static String blueAt(int texture, int w, int h, float[] rect) {
        var x = Math.min((int)((rect[0] + rect[2] * 0.5f) * w), w - 1);
        var y = Math.min((int)((rect[1] + rect[3] * 0.5f) * h), h - 1);
        var rgba = GlObjects.texel(texture, x, y);
        return rgba == -1 ? "unreadable" : Integer.toString(rgba >>> 16 & 0xFF);
    }

    /** One character draw of this frame. */
    static final class Captured {
        final Matrix4f model = new Matrix4f(); // pose_now * pose_at_skin^-1 (identity for a fresh skin)
        final Vector3f headForward = new Vector3f();
        final Vector3f headRight = new Vector3f();
        final Vector3f headUp = new Vector3f();
        final Vector3f headCenter = new Vector3f();
        /** Camera-relative world box the character may draw in: min x, max x, min y, max y, min z, max z (MSAA). */
        final float[] reach = new float[6];
        /** Projected height (fraction of the screen height) and whether it is the local player itself (not a clone). */
        float size;
        boolean local;
        /** NprRenderer.AA_NONE / AA_MSAA / AA_SSAA, decided per frame by NprRenderer.classifyAa. */
        int aa;
        NprRenderer.Slot slot;
        int tier;
        net.minecraft.resources.ResourceLocation texture;
        net.minecraft.client.renderer.texture.AbstractTexture host; // YSM's texture object of the model texture
        int classMap; // GL name of the class map, 0 = none (resolveClassMap)
        int classMapSource; // SOURCE_* (resolveClassMap)
        int atlas; // GL name of YSM's colour atlas
        boolean prepassed; // her depth is in the pack's gbuffer depth this frame (DepthPrepass)
        boolean sheerPrepassed; // that prepass left her sheer cloth out (sheerFabric, DepthPrepass): it may be blended
        boolean prepassEyes; // that prepass left her partly covered eye texels out (eyeFilter, her class map uploaded)
        @org.jetbrains.annotations.Nullable
        com.elfmcys.ysm.model.domain.ModelId modelHash; // the YSM model identity of the draw
        ModelPackage profile; // its NPR package (the generic one without), resolved by NprRenderer's draw
        int light; // packed block/sky light of the draw
        float ownLight; // display-space light level of the lighting model (eye adaptation input)
        float exposure; // tonemap exposure after eye adaptation
        /**
         * RainWet: the game's packed rain word (cb2[draw + 13].x), water line (camera-relative world y) and the drip
         * after the water (ours, RainWetState#drip: 0..1, -1 = off); rainInWater: she is in water now (rainLine is
         * then its surface; NprRain word.z)
         */
        int rainWord;
        boolean rainInWater;
        /** RainWet, in water: the sky light (0..1) above her water's surface and its biome's water colour (0xRRGGBB). */
        float waterSky;
        int waterColor;
        /** She may fade this frame (NprRenderer.mayFade): no gbuffer prepass; fadeMode alpha draws her last. */
        boolean fading;
        /** She rides a boat whose renderer draws its water patch (NprWaterPatches.patched): NprRenderer.packRider. */
        boolean boatRider;
        float rainLine;
        float rainDrip;
        /** RainWet: the body frame in view space (the game's object space: right, up, forward; origin at the feet). */
        final Vector3f bodyRight = new Vector3f();
        final Vector3f bodyUp = new Vector3f();
        final Vector3f bodyForward = new Vector3f();
        final Vector3f bodyOrigin = new Vector3f();
        /** The slot's cell holds rain anchors for this skin: npr_character.vsh reads them instead of the body frame. */
        boolean rainAnchored;
        /** Catchlights.update: this frame's catchlights (FULL; Catchlights.FLOATS each) and their count. */
        final float[] catchlights = new float[Catchlights.MAX * Catchlights.FLOATS];
        int catchCount;
        /** Catchlights.update: the iris disc centres (view space) and radii, x y z r per eye (FULL), and their count. */
        final float[] eyeBalls = new float[8];
        int eyeCount;

        /**
         * End of its frame: nothing resolved for the draw outlives it (YSM's texture object and location, their GL
         * names, the package), so a render target YSM closes later leaves no stale GL name here.
         */
        void forget() {
            texture = null;
            host = null;
            atlas = 0;
            classMap = 0;
            classMapSource = SOURCE_NONE;
            profile = null;
            modelHash = null;
        }
    }
}
