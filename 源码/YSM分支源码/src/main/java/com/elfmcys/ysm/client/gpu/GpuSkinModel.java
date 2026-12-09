package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.natives.render.GpuSkinExport;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.system.MemoryUtil;

/**
 * The static GPU skin data of one baked model (a mesh LOD level is its own baked model): one GL buffer with the
 * native static export's sections, its header, and the group table in vertex units. Render thread only; the
 * {@link GpuSkinner} deletes the GL buffers after the baked model is collected.
 */
public final class GpuSkinModel {
    final int[] header;
    final int buffer;
    /** 4 ints per group: first vertex, vertex count, owner bone, kind (GpuSkinExport ranges/kinds). */
    final int[] groups;
    /** Static NEW_ENTITY quads of the rest pose, same order as every skin; 0 until first requested. */
    int bindPoseBuffer;

    private GpuSkinModel(int[] header, int buffer, int[] groups) {
        this.header = header;
        this.buffer = buffer;
        this.groups = groups;
    }

    /** @return the uploaded static data, or null when native rejects the model's streams */
    @Nullable
    static GpuSkinModel build(NativeBakedModel model) {
        var header = new int[GpuSkinExport.STATIC_HEADER_INTS];
        if (!GpuSkinExport.staticLayout(model, header)) {
            return null;
        }
        var total = Integer.toUnsignedLong(header[GpuSkinExport.S_TOTAL_BYTES]);
        var bytes = MemoryUtil.memAlloc(Math.toIntExact(Math.max(total, GpuSkinExport.SECTION_ALIGNMENT)));
        try {
            if (!GpuSkinExport.staticWrite(model, header, MemoryUtil.memAddress(bytes), total)) {
                return null;
            }
            var groupCount = header[GpuSkinExport.S_GROUP_COUNT];
            var groups = new int[groupCount * 4];
            var groupBase = header[GpuSkinExport.S_OFF_GROUPS];
            for (int g = 0; g < groupCount; g++) {
                var at = groupBase + g * GpuSkinExport.GROUP_BYTES;
                groups[g * 4] = bytes.getInt(at) * 4;
                groups[g * 4 + 1] = bytes.getInt(at + 4) * 4;
                groups[g * 4 + 2] = bytes.getInt(at + 8);
                groups[g * 4 + 3] = bytes.getInt(at + 12);
            }
            bytes.limit(Math.toIntExact(Math.max(total, GpuSkinExport.SECTION_ALIGNMENT)));
            var buffer = GL15C.glGenBuffers();
            GL15C.glBindBuffer(GpuSkinner.UPLOAD_TARGET, buffer);
            GL15C.glBufferData(GpuSkinner.UPLOAD_TARGET, bytes, GL15C.GL_STATIC_DRAW);
            GL15C.glBindBuffer(GpuSkinner.UPLOAD_TARGET, 0);
            return new GpuSkinModel(header, buffer, groups);
        } finally {
            MemoryUtil.memFree(bytes);
        }
    }

    int vertexCount() {
        return header[GpuSkinExport.S_VERTEX_COUNT];
    }

    int quadCount() {
        return header[GpuSkinExport.S_QUAD_COUNT];
    }

    int groupCount() {
        return header[GpuSkinExport.S_GROUP_COUNT];
    }

    int boneCount() {
        return header[GpuSkinExport.S_BONE_COUNT];
    }

    boolean hasPbr() {
        return header[GpuSkinExport.S_HAS_PBR] != 0;
    }

    /** @return (first quad, quad count) per range, 10 ints */
    int[] ranges() {
        var ranges = new int[GpuSkinExport.RANGE_COUNT * 2];
        System.arraycopy(header, GpuSkinExport.S_RANGES, ranges, 0, ranges.length);
        return ranges;
    }

    /** @return a copy of the group table: per group first vertex, vertex count, owner bone, kind */
    public int[] groups() {
        return groups.clone();
    }

    void delete() {
        GL15C.glDeleteBuffers(buffer);
        if (bindPoseBuffer != 0) {
            GL15C.glDeleteBuffers(bindPoseBuffer);
        }
    }
}
