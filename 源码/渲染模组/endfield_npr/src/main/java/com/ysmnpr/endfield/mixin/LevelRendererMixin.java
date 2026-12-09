package com.ysmnpr.endfield.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.ysmnpr.endfield.NprRenderer;
import com.ysmnpr.endfield.NprWaterPatches;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The opaque depth the characters test without a shader pack (NprRenderer.snapshotBeforeTranslucent): taken right
 * before LevelRenderer#renderLevel (m_109599_) fetches RenderType.translucent() (m_110466_) for the translucent
 * terrain, once in the Fabulous branch and once in the Fancy one. Every entity batch is drawn by then: vanilla flushes
 * the late ones (held items' translucent cull sheet, banners, shields, glints) after AFTER_BLOCK_ENTITIES, and Oculus,
 * pack or not, defers all entity buffers to the "translucent" profiler section just before this call. The occupied
 * boats' water patches (NprWaterPatches) are drawn right after it; renderLevel's start opens their entity pass. SRG
 * names, remap = false: this jar is built without a refmap.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Inject(method = "m_109599_", remap = false, require = 0, at = @At("HEAD"))
    private void endfieldNpr$levelStart(CallbackInfo ci) {
        NprWaterPatches.beginLevel();
    }

    @Inject(method = "m_109599_", remap = false, require = 0, at = @At(value = "INVOKE", remap = false,
        target = "Lnet/minecraft/client/renderer/RenderType;m_110466_()Lnet/minecraft/client/renderer/RenderType;"))
    private void endfieldNpr$beforeTranslucent(PoseStack poseStack, float partialTick, long nanos,
        boolean renderOutline, Camera camera, GameRenderer gameRenderer, LightTexture lightTexture,
        Matrix4f projection, CallbackInfo ci) {
        NprRenderer.snapshotBeforeTranslucent();
    }
}
