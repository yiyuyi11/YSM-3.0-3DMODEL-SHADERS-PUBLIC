package com.elfmcys.ysm.natives.render;

import java.lang.ref.Reference;

/**
 * Native flat export for GPU skinning (native gfx/renderer/gpu_skin.h; contract ~/ysm/handoff/gpuskin.md): the static
 * std430 blob of a baked model, and the per-publication frame blob of a model state.
 *
 * <p>Headers are the native StaticHeader (26 ints) and FrameHeader (10 ints) verbatim. Every section of a blob starts on
 * a 256-byte boundary. Execution: any thread for the static export; the frame export reads the state's publication,
 * so the caller excludes extraction for the call (the render thread inside the consumption window).
 */
public final class GpuSkinExport {
    public static final int STATIC_HEADER_INTS = 26;
    public static final int FRAME_HEADER_INTS = 10;

    // StaticHeader fields
    public static final int S_TOTAL_BYTES = 0;
    public static final int S_VERTEX_COUNT = 1;
    public static final int S_QUAD_COUNT = 2;
    public static final int S_GROUP_COUNT = 3;
    public static final int S_MORPH_DELTA_COUNT = 4;
    public static final int S_CLIP_COUNT = 5;
    public static final int S_MORPH_COUNT = 6;
    public static final int S_CAPSULE_COUNT = 7;
    public static final int S_BONE_COUNT = 8;
    public static final int S_HAS_PBR = 9;
    /** ranges[5][2]: (first quad, quad count) per range index, see RANGE_*. */
    public static final int S_RANGES = 10;
    public static final int S_OFF_VERTICES = 20;
    public static final int S_OFF_MORPH_RANGE = 21;
    public static final int S_OFF_MORPH_DELTAS = 22;
    public static final int S_OFF_CLIPS = 23;
    public static final int S_OFF_QUADS = 24;
    public static final int S_OFF_GROUPS = 25;

    public static final int RANGE_MESH_OPAQUE = 0;
    public static final int RANGE_CUBE_OPAQUE = 1;
    public static final int RANGE_MESH_TRANSLUCENT = 2;
    public static final int RANGE_CUBE_TRANSLUCENT = 3;
    public static final int RANGE_MESH_OUTLINE = 4;
    public static final int RANGE_COUNT = 5;

    // FrameHeader fields
    public static final int F_TOTAL_BYTES = 0;
    public static final int F_BONE_COUNT = 1;
    public static final int F_VISIBLE_WORDS = 2;
    public static final int F_MORPH_COUNT = 3;
    public static final int F_CAPSULE_COUNT = 4;
    public static final int F_MORPH_ACTIVE = 5;
    public static final int F_OFF_BONES = 6;
    public static final int F_OFF_VISIBLE = 7;
    public static final int F_OFF_MORPH_WEIGHTS = 8;
    public static final int F_OFF_CAPSULES = 9;

    /** Byte sizes of the std430 records. */
    public static final int VERTEX_BYTES = 64;
    public static final int MORPH_RANGE_BYTES = 8;
    public static final int MORPH_DELTA_BYTES = 16;
    public static final int CLIP_BYTES = 24;
    public static final int QUAD_BYTES = 48;
    public static final int GROUP_BYTES = 16;
    public static final int BONE_BYTES = 112;
    public static final int CAPSULE_BYTES = 64;
    public static final int SECTION_ALIGNMENT = 256;

    /** GpuBone.flags bits. */
    public static final int BONE_VISITED = 1;
    public static final int BONE_UNIFORM_SCALE = 2;
    public static final int BONE_NEGATIVE_ORIENTATION = 4;
    public static final int BONE_RENDERED = 8;

    private GpuSkinExport() {
    }

    /** @return false when native rejects the model (malformed streams); header is unspecified then */
    public static boolean staticLayout(NativeBakedModel model, int[] header) {
        try {
            return nStaticLayout(model.get(), header);
        } finally {
            Reference.reachabilityFence(model);
        }
    }

    /** Writes the static blob described by header (from {@link #staticLayout}) to [address, address + capacity). */
    public static boolean staticWrite(NativeBakedModel model, int[] header, long address, long capacity) {
        try {
            return nStaticWrite(model.get(), header, address, capacity);
        } finally {
            Reference.reachabilityFence(model);
        }
    }

    /** Requires a valid publication. */
    public static boolean frameLayout(NativeModelState state, int[] header) {
        try {
            return nFrameLayout(state.get(), header);
        } finally {
            Reference.reachabilityFence(state);
        }
    }

    /**
     * @param light packed UV2 light, as NativeRenderer passes it
     * @param abgrColor the tint in the native byte order (NativeRenderer.packColor of an ARGB int)
     * @return false on a stale header or a non-finite pose (the CPU path rejects such draws too)
     */
    public static boolean frameWrite(NativeModelState state, int light, int abgrColor, int[] header, long address,
        long capacity) {
        try {
            return nFrameWrite(state.get(), light, abgrColor, header, address, capacity);
        } finally {
            Reference.reachabilityFence(state);
        }
    }

    private static native boolean nStaticLayout(long bakedModel, int[] header);

    private static native boolean nStaticWrite(long bakedModel, int[] header, long address, long capacity);

    private static native boolean nFrameLayout(long modelState, int[] header);

    private static native boolean nFrameWrite(long modelState, int light, int color, int[] header, long address,
        long capacity);
}
