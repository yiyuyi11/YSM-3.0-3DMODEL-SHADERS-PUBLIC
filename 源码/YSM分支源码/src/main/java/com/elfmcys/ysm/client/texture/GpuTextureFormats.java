package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.YesSteveModel;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL;

/**
 * Compressed texture formats the client's GL context samples. Model atlases upload as BC7 (BPTC) only where GL 4.2 or
 * ARB_texture_compression_bptc provides it (macOS GL 4.1 does not); elsewhere they decode and upload as RGBA8.
 */
public final class GpuTextureFormats {
    private static volatile boolean bc7;
    private static volatile boolean detected;

    private GpuTextureFormats() {}

    /** Reads the context's capabilities once; render thread (shader registration, before any model loads). */
    public static void detect() {
        RenderSystem.assertOnRenderThread();
        if (detected) {
            return;
        }
        var capabilities = GL.getCapabilities();
        bc7 = capabilities.OpenGL42 || capabilities.GL_ARB_texture_compression_bptc;
        detected = true;
        YesSteveModel.LOGGER.info("Model textures: BC7 {}", bc7 ? "uploads as is" : "unsupported, RGBA8 instead");
    }

    /** Whether model textures may upload as BC7; false until {@link #detect} ran. */
    public static boolean bc7() {
        return bc7;
    }
}
