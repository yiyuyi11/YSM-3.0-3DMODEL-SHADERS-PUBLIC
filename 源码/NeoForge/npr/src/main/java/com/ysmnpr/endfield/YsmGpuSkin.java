package com.ysmnpr.endfield;

import com.elfmcys.ysm.natives.render.NativeModelState;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import org.jetbrains.annotations.Nullable;

/**
 * Bridge to YSM's GPU skinning ({@code com.elfmcys.ysm.client.gpu.GpuSkinnedMesh}): a compute pass skins every entity
 * once per frame into NEW_ENTITY quads (36 bytes, 4 sequential vertices per quad, MODEL space: the PoseStack is not
 * applied) in shared GL buffers, [opaque | translucent | outline] per entity. Looked up once by reflection, so this mod
 * runs on a YSM without it; {@link #of} is false there, with GPU skinning off, or without GL 4.3, and the capture keeps
 * the CPU skin (NativeRenderer.render into the arena). Render thread only.
 */
final class YsmGpuSkin {
    /** This frame's skin of one model state (filled by {@link #of}; one instance reused per capture). */
    static final class Skin {
        int buffer; // GL name of the vertex buffer
        long byteOffset; // first vertex, a multiple of 36
        int opaqueVertices; // the opaque range (NPR draws only opaque models): mesh, then cubes
        int cubeFirst; // the cube part of the opaque range: every face, back faces left to culling
        int cubeVertices;
        @Nullable
        Object model; // the baked model (LOD level) skinned: identity of the vertex order
        int boundsBuffer; // 6 order-preserving encoded floats (min xyz, max xyz, model space) written by the pass
        long boundsOffset;
        int bindPoseBuffer; // the model's rest pose, NEW_ENTITY quads in the same vertex order
        long bindPoseOffset;
    }

    @Nullable
    private static final Api API = Api.find();

    private YsmGpuSkin() {}

    /**
     * This frame's GPU skin of {@code state} into {@code out} (YSM dispatches it now if nobody skinned the state this
     * frame), with the light, overlay and colour arguments of a draw; false when YSM skins on the CPU.
     */
    static boolean of(NativeModelState state, int light, int overlay, int argb, Skin out) {
        var api = API;
        if (api == null) {
            return false;
        }
        try {
            var mesh = (Object)api.of.invokeExact(state, light, overlay, argb);
            if (mesh == null) {
                return false;
            }
            out.buffer = (int)api.buffer.invokeExact(mesh);
            out.byteOffset = (long)api.byteOffset.invokeExact(mesh);
            out.opaqueVertices = (int)api.opaqueVertices.invokeExact(mesh);
            out.cubeFirst = (int)api.cubeFirst.invokeExact(mesh);
            out.cubeVertices = (int)api.cubeVertices.invokeExact(mesh);
            out.model = (Object)api.model.invokeExact(mesh);
            out.boundsBuffer = (int)api.boundsBuffer.invokeExact(mesh);
            out.boundsOffset = (long)api.boundsOffset.invokeExact(mesh);
            out.bindPoseBuffer = (int)api.bindPoseBuffer.invokeExact(mesh);
            out.bindPoseOffset = (long)api.bindPoseOffset.invokeExact(mesh);
            return out.buffer != 0 && out.opaqueVertices >= 4 && out.model != null;
        } catch (Throwable failure) {
            EndfieldNpr.LOG.warn("Endfield NPR: YSM GPU skin unreadable ({}); CPU skins from now on", failure.toString());
            disable();
            return false;
        }
    }

    /** One encoded AABB component of {@link Skin#boundsBuffer} as a float. */
    static float decodeBound(int bits) {
        var api = API;
        try {
            return api != null ? (float)api.decodeBound.invokeExact(bits) : 0f;
        } catch (Throwable failure) {
            return 0f;
        }
    }

    private static boolean disabled;

    private static void disable() {
        disabled = true;
    }

    /** False after a failed call (then every capture takes the CPU path). */
    static boolean usable() {
        return API != null && !disabled;
    }

    /** The accessors, adapted to fixed types (offsets may be int or long on YSM's side). */
    private record Api(MethodHandle of, MethodHandle buffer, MethodHandle byteOffset, MethodHandle opaqueVertices,
        MethodHandle cubeFirst, MethodHandle cubeVertices, MethodHandle model, MethodHandle boundsBuffer,
        MethodHandle boundsOffset, MethodHandle bindPoseBuffer, MethodHandle bindPoseOffset,
        MethodHandle decodeBound) {
        @Nullable
        static Api find() {
            try {
                var mesh = Class.forName("com.elfmcys.ysm.client.gpu.GpuSkinnedMesh");
                var lookup = MethodHandles.publicLookup();
                var of = lookup.unreflect(mesh.getMethod("of", NativeModelState.class, int.class, int.class,
                    int.class)).asType(MethodType.methodType(Object.class, NativeModelState.class, int.class,
                    int.class, int.class));
                var decode = mesh.getMethod("decodeBound", int.class);
                if (!Modifier.isStatic(decode.getModifiers())) {
                    return null;
                }
                var api = new Api(of, get(lookup, mesh, "buffer", int.class), get(lookup, mesh, "byteOffset", long.class),
                    get(lookup, mesh, "opaqueVertices", int.class), get(lookup, mesh, "cubeFirst", int.class),
                    get(lookup, mesh, "cubeVertices", int.class), get(lookup, mesh, "model", Object.class),
                    get(lookup, mesh, "boundsBuffer", int.class), get(lookup, mesh, "boundsOffset", long.class),
                    get(lookup, mesh, "bindPoseBuffer", int.class), get(lookup, mesh, "bindPoseOffset", long.class),
                    lookup.unreflect(decode).asType(MethodType.methodType(float.class, int.class)));
                EndfieldNpr.LOG.info("Endfield NPR: YSM GPU skins available (GpuSkinnedMesh); characters skinned on "
                    + "the GPU are drawn from YSM's buffers");
                return api;
            } catch (ReflectiveOperationException | LinkageError | ClassCastException | IllegalArgumentException e) {
                return null;
            }
        }

        private static MethodHandle get(MethodHandles.Lookup lookup, Class<?> mesh, String name, Class<?> type)
            throws ReflectiveOperationException {
            return lookup.unreflect(mesh.getMethod(name)).asType(MethodType.methodType(type, Object.class));
        }
    }
}
