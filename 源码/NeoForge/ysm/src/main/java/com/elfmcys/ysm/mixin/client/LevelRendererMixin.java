package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.LevelRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

@Mixin(GameRenderer.class)
public class LevelRendererMixin {
    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V"))
    private void renderWorld(LevelRenderer level, DeltaTracker timer, boolean outline, Camera camera,
        GameRenderer renderer, LightTexture light, Matrix4f view, Matrix4f projection, Operation<Void> original) {
        if (!YesSteveModel.isAvailable()) {
            original.call(level, timer, outline, camera, renderer, light, view, projection);
            return;
        }
        AnimationParallelTicker.renderWorld(timer.getGameTimeDeltaPartialTick(false),
            () -> original.call(level, timer, outline, camera, renderer, light, view, projection));
    }
}
