package com.ysmnpr.endfield;

import com.elfmcys.ysm.geckolib3.core.util.Color;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.mojang.blaze3d.vertex.PoseStack;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.OutlineBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.jetbrains.annotations.Nullable;

/**
 * Bridge to YSM's GPU draws ({@code com.elfmcys.ysm.client.gpu.GpuDraw}): a captured character's glow for vanilla's
 * entity outline ({@code drawGlow}, from the GPU skin {@link YsmGpuSkin} reads), and a debug clone's body through
 * YSM's own draw ({@code drawBody}, which draws a glowing clone's glow too). Looked up once by reflection, so this mod
 * runs on a YSM without them; false there, after a failed call, or when YSM leaves the draw to its CPU writers, and the
 * caller then writes it with NativeRenderer.render. Render thread only.
 */
final class YsmGpuDraw {
    private static final String GPU_DRAW = "com.elfmcys.ysm.client.gpu.GpuDraw";
    @Nullable
    private static final MethodHandle GLOW = find("drawGlow", MethodType.methodType(boolean.class,
        NativeModelState.class, OutlineBufferSource.class, RenderType.class, PoseStack.Pose.class, int.class,
        int.class));
    @Nullable
    private static final MethodHandle BODY = find("drawBody", MethodType.methodType(boolean.class, GeoRenderData.class,
        RenderType.class, PoseStack.class, MultiBufferSource.class, int.class, int.class, Color.class));
    private static boolean glowFailed;
    private static boolean bodyFailed;

    static {
        if (GLOW != null) {
            EndfieldNpr.LOG.info("Endfield NPR: YSM GPU glow available (GpuDraw.drawGlow); captured characters' glow "
                + "outlines are drawn from YSM's GPU skins");
        }
    }

    private YsmGpuDraw() {}

    /**
     * The glow of a character this mod draws itself (YSM's draw cancelled), from this frame's GPU skin of its state,
     * with {@code pose} as the body's pose (a clone's view-shifted one included).
     *
     * @return false when YSM did not draw it: write it with the CPU writers
     */
    static boolean glow(NativeModelState state, OutlineBufferSource source, RenderType bodyType, PoseStack.Pose pose,
        int light, int overlay) {
        if (GLOW == null || glowFailed) {
            return false;
        }
        try {
            return (boolean)GLOW.invokeExact(state, source, bodyType, pose, light, overlay);
        } catch (Throwable failure) {
            EndfieldNpr.LOG.warn("Endfield NPR: YSM GPU glow failed ({}); CPU glow outlines from now on",
                failure.toString());
            glowFailed = true;
            return false;
        }
    }

    /**
     * YSM's own body draw (GPU skinning where YSM applies it, a glowing body's glow included) with the pose stack's
     * last pose.
     *
     * @param argb the draw's tint (RenderModelEvent.color)
     * @return false when YSM did not draw it: draw it with the CPU writers
     */
    static boolean body(GeoRenderData data, RenderType type, PoseStack poseStack, MultiBufferSource source, int light,
        int overlay, int argb) {
        if (BODY == null || bodyFailed) {
            return false;
        }
        try {
            return (boolean)BODY.invokeExact(data, type, poseStack, source, light, overlay, Color.ofTransparent(argb));
        } catch (Throwable failure) {
            EndfieldNpr.LOG.warn("Endfield NPR: YSM GPU body draw failed ({}); CPU clone bodies from now on",
                failure.toString());
            bodyFailed = true;
            return false;
        }
    }

    @Nullable
    private static MethodHandle find(String name, MethodType type) {
        try {
            return MethodHandles.publicLookup().findStatic(Class.forName(GPU_DRAW), name, type);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }
}
