package com.elfmcys.ysm.client.gpu;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Chooses between GPU skinning ({@link GpuDraw}) and the native CPU writers (NativeRenderer) for entity draws
 * (contract ~/ysm/handoff/gpuskin.md §0 "Contexts").
 *
 * <p>
 * Execution: render thread only.
 */
public final class GpuSkinning {
    /** The last reported global state: "" for GPU, otherwise the CPU reason; null before the first query. */
    @Nullable
    private static String reported;

    private GpuSkinning() {
    }

    /**
     * @return whether GPU skinning may be used at all: the GpuSkinning config key, the compatibility renderer off, and
     *     a skinner this GL context can run (OpenGL 4.3 compute, storage buffer limits, linked programs). Logs the
     *     active path at first use and whenever it changes.
     */
    public static boolean enabled() {
        var reason = cpuReason();
        var state = reason == null ? "" : reason;
        if (!state.equals(reported)) {
            reported = state;
            if (reason == null) {
                YesSteveModel.LOGGER.info("Entity skinning: GPU (compute shaders)");
            } else {
                YesSteveModel.LOGGER.info("Entity skinning: CPU ({})", reason);
            }
        }
        return reason == null;
    }

    @Nullable
    private static String cpuReason() {
        if (!ClientConfig.GPU_SKINNING.get()) {
            return "GpuSkinning=false";
        }
        if (ClientConfig.USE_COMPATIBILITY_RENDERER.get()) {
            return "UseCompatibilityRenderer=true";
        }
        if (GpuSkinner.get() == null) {
            return Objects.requireNonNullElse(GpuSkinner.failure(), "GPU skinning unavailable");
        }
        return null;
    }

    /**
     * Only world draws take the GPU path: the level pass and the Iris shadow pass. Inventory, paper doll, first-person
     * mods, off-screen and other GUI draws keep the CPU writers.
     *
     * @return why a draw in this context stays on the CPU, or null when it may take the GPU path
     */
    @Nullable
    static String contextCpuReason(RenderContext ctx) {
        if (ctx.inventory() || ctx.paperDoll()) {
            return "gui";
        }
        if (ctx.firstPersonMod()) {
            return "first person";
        }
        if (ctx.offScreen()) {
            return "off screen";
        }
        if (ctx.irisShadow() || ctx.level()) {
            return null;
        }
        return "gui";
    }
}
