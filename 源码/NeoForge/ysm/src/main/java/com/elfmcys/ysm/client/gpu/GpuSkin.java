package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.natives.render.GpuSkinExport;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import org.joml.Matrix4f;

/**
 * One skin of a model state's publication in one frame: quads of 4 sequential vertices in {@code layout}, at
 * {@code byteOffset} (a multiple of the stride) of GL buffer {@code buffer}, valid until the next frame starts.
 *
 * @param ranges per GpuSkinExport.RANGE_*: (first quad, quad count), quads relative to byteOffset
 * @param modelSpace true: bone pose · rest only (draws fold {@code poseAtSkin}'s successor pose into ModelViewMat);
 *     false: the pose stack {@code poseAtSkin} is applied, as the CPU writers do
 * @param boundsBuffer GL buffer holding six order-encoded uints (min xyz, max xyz) of the skinned positions at
 *     {@code boundsOffset}, in the skin's space; see {@link GpuSkinnedMesh#decodeBound}
 */
public record GpuSkin(int buffer, long byteOffset, GpuVertexLayout layout, int quadCount, int[] ranges,
    boolean modelSpace, Matrix4f poseAtSkin, NativeBakedModel model, GpuSkinModel staticData, long frame,
    int boundsBuffer, long boundsOffset) {

    public int stride() {
        return layout.stride();
    }

    /** @return the first vertex of the skin in its buffer: byteOffset / stride */
    public int baseVertex() {
        return Math.toIntExact(byteOffset / layout.stride());
    }

    public int firstQuad(int range) {
        return ranges[range * 2];
    }

    public int quadCount(int range) {
        return ranges[range * 2 + 1];
    }

    public int vertexCount() {
        return quadCount * 4;
    }

    /** @return whether the range holds cube quads, which draw with back faces culled */
    public static boolean isCubeRange(int range) {
        return range == GpuSkinExport.RANGE_CUBE_OPAQUE || range == GpuSkinExport.RANGE_CUBE_TRANSLUCENT;
    }
}
