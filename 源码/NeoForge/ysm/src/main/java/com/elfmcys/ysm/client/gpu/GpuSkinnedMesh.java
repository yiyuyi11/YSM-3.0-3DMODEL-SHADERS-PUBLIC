package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.natives.render.GpuSkinExport;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.mojang.blaze3d.vertex.PoseStack;
import org.jetbrains.annotations.Nullable;

/**
 * A model state's GPU skin for render mods (endfield_npr): this frame's publication skinned in MODEL space (bone pose ·
 * rest; the pose stack is not applied) as NEW_ENTITY quads, 4 sequential vertices per quad in the CPU writer's corner
 * order (draw with QUADS indices 0,1,2,2,3,0). Morphs, anti-clip and bone visibility are applied; hidden groups are
 * all-zero quads.
 *
 * <p>Layout: [mesh opaque | cube opaque | mesh translucent (unsorted) | cube translucent | mesh outline]. Cube quads
 * must draw with back faces culled (front CCW; CW when det3(ModelView · pose) &lt; 0): no-culling cubes carry a front
 * and a back copy of each face.
 *
 * <p>Lifetime: render thread only. The data stays unchanged until the next frame starts; the next frame assigns new
 * offsets, so query every frame. GL commands later in this context are ordered after your draws; fence only your
 * own CPU readbacks.
 */
public final class GpuSkinnedMesh {
    public static final int STRIDE = 36;
    public static final int OFFSET_POSITION = 0;
    public static final int OFFSET_COLOR = 12;
    public static final int OFFSET_UV0 = 16;
    public static final int OFFSET_UV1 = 24;
    public static final int OFFSET_UV2 = 28;
    public static final int OFFSET_NORMAL = 32;
    public static final int KIND_MESH_OPAQUE = 0;
    public static final int KIND_MESH_TRANSLUCENT = 1;
    public static final int KIND_MESH_OUTLINE = 2;
    public static final int KIND_CUBE_OPAQUE = 3;
    public static final int KIND_CUBE_TRANSLUCENT = 4;

    private static final PoseStack.Pose IDENTITY = new PoseStack().last();

    private final GpuSkin skin;

    private GpuSkinnedMesh(GpuSkin skin) {
        this.skin = skin;
    }

    /** @see #of(NativeModelState, int, int, int) */
    @Nullable
    public static GpuSkinnedMesh of(GeoModelState state, int light, int overlay, int argb) {
        return of(state.getNativeState(), light, overlay, argb);
    }

    /**
     * This frame's skin of the state's current publication, dispatching it now when it has none for these arguments.
     * Works for any native state, including a first-person arm's.
     *
     * @param light packed light written where an owner bone does not glow
     * @param argb tint multiplied with each owner bone's colour
     * @return null when GPU skinning is off or unsupported (keep the CPU path), the publication is invalid, or native
     *     rejects the model or pose
     */
    @Nullable
    public static GpuSkinnedMesh of(NativeModelState state, int light, int overlay, int argb) {
        var skin = skin(state, light, overlay, argb);
        return skin == null ? null : new GpuSkinnedMesh(skin);
    }

    /** The skin {@link #of} wraps, null as there: GpuDraw.drawGlow draws a render mod's glow from it. */
    @Nullable
    static GpuSkin skin(NativeModelState state, int light, int overlay, int argb) {
        if (!GpuSkinning.enabled()) {
            return null;
        }
        var skinner = GpuSkinner.get();
        if (skinner == null) {
            return null;
        }
        return skinner.skin(state, GpuVertexLayout.NEW_ENTITY, true, IDENTITY, light, overlay, argb, 0L);
    }

    /** Decodes one of the six bound words (order-preserving float encoding) to its float. */
    public static float decodeBound(int encoded) {
        return Float.intBitsToFloat(encoded < 0 ? encoded & 0x7FFFFFFF : ~encoded);
    }

    public int buffer() {
        return skin.buffer();
    }

    /** @return byte offset of vertex 0, a multiple of {@link #STRIDE} */
    public long byteOffset() {
        return skin.byteOffset();
    }

    public int vertexCount() {
        return skin.vertexCount();
    }

    /** @return mesh-opaque and cube-opaque vertices, starting at vertex 0 */
    public int opaqueVertices() {
        return (skin.quadCount(GpuSkinExport.RANGE_MESH_OPAQUE) + skin.quadCount(GpuSkinExport.RANGE_CUBE_OPAQUE)) * 4;
    }

    /** @return first vertex of the cube-opaque sub-range of the opaque vertices (draw it with back faces culled) */
    public int cubeFirst() {
        return skin.firstQuad(GpuSkinExport.RANGE_CUBE_OPAQUE) * 4;
    }

    public int cubeVertices() {
        return skin.quadCount(GpuSkinExport.RANGE_CUBE_OPAQUE) * 4;
    }

    /** @return first vertex of the translucent mesh and cube quads (unsorted, meshlet order) */
    public int translucentFirst() {
        return skin.firstQuad(GpuSkinExport.RANGE_MESH_TRANSLUCENT) * 4;
    }

    public int translucentVertices() {
        return (skin.quadCount(GpuSkinExport.RANGE_MESH_TRANSLUCENT)
            + skin.quadCount(GpuSkinExport.RANGE_CUBE_TRANSLUCENT)) * 4;
    }

    /** @return first vertex of the inverted-hull outline */
    public int outlineFirst() {
        return skin.firstQuad(GpuSkinExport.RANGE_MESH_OUTLINE) * 4;
    }

    public int outlineVertices() {
        return skin.quadCount(GpuSkinExport.RANGE_MESH_OUTLINE) * 4;
    }

    /** @return 4 ints per group: first vertex, vertex count, owner bone, kind (KIND_*); static per baked model */
    public int[] groups() {
        return skin.staticData().groups();
    }

    /** @return the baked model skinned (a mesh LOD level has its own model and vertex order) */
    public NativeBakedModel model() {
        return skin.model();
    }

    public long frame() {
        return skin.frame();
    }

    public boolean skinnedThisFrame() {
        return skin.frame() == GpuSkinner.frame();
    }

    /** @return GL buffer with six words (min xyz, max xyz, model space; {@link #decodeBound}) at boundsOffset */
    public int boundsBuffer() {
        return skin.boundsBuffer();
    }

    public long boundsOffset() {
        return skin.boundsOffset();
    }

    /** @return static NEW_ENTITY quads of the rest pose in the same vertex order, at {@link #bindPoseOffset}; 0 if none */
    public int bindPoseBuffer() {
        var skinner = GpuSkinner.get();
        return skinner == null ? 0 : skinner.bindPose(skin.model());
    }

    public long bindPoseOffset() {
        return 0L;
    }
}
