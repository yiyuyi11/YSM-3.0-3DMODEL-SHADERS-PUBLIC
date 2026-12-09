package com.ysmnpr.endfield;

import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Bridge to the patched YSM's mesh LOD (com.elfmcys.ysm.client.lod.MeshLodRuntime, YSM jars from the LOD build on):
 * looked up once, so this mod still runs on a YSM without it (or without its level floor, requestMinLevel).
 */
public final class YsmMeshLod {
    private static final MethodHandle SWITCH_PENDING = find("switchPending",
        MethodType.methodType(boolean.class, GeoModelState.class));
    private static final MethodHandle REQUEST_MIN_LEVEL = find("requestMinLevel",
        MethodType.methodType(void.class, GeoModelState.class, int.class));

    private YsmMeshLod() {}

    private static MethodHandle find(String name, MethodType type) {
        try {
            var runtime = Class.forName("com.elfmcys.ysm.client.lod.MeshLodRuntime");
            return MethodHandles.publicLookup().findStatic(runtime, name, type);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    /** Whether the state's next extraction switches its mesh LOD level (the animation LOD then lets it through). */
    public static boolean switchPending(GeoModelState state) {
        if (SWITCH_PENDING == null) {
            return false;
        }
        try {
            return (boolean)SWITCH_PENDING.invokeExact(state);
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Asks YSM to draw the character of {@code owner} (a GeoModelState, see mixin.GeoModelStateMixin) at mesh LOD level
     * {@code level} or coarser from its next level-pass observation on; 0 leaves the level to YSM's screen-error choice.
     */
    static void requestMinLevel(NprAnimLod owner, int level) {
        if (REQUEST_MIN_LEVEL == null) {
            return;
        }
        try {
            REQUEST_MIN_LEVEL.invokeExact((GeoModelState)(Object)owner, level);
        } catch (Throwable e) {
            // the floor is an optimisation: YSM's own choice stands
        }
    }
}
