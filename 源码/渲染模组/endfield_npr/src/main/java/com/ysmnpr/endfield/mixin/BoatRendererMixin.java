package com.ysmnpr.endfield.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.ysmnpr.endfield.NprWaterPatches;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.BoatRenderer;
import net.minecraft.world.entity.vehicle.Boat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * An occupied boat's water patch (the only ModelPart#render (m_104301_) call in BoatRenderer#render (m_7392_): the
 * WaterPatchModel part into RenderType.waterMask()) waits for the characters' opaque depth snapshot
 * (NprWaterPatches), so it does not hide a rider's legs inside the hull from them. SRG names, remap = false: this jar
 * is built without a refmap.
 */
@Mixin(BoatRenderer.class)
public abstract class BoatRendererMixin {
    private static final String RENDER = "m_7392_(Lnet/minecraft/world/entity/vehicle/Boat;FF"
        + "Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V";

    @Inject(method = RENDER, remap = false, require = 0, at = @At("HEAD"))
    private void endfieldNpr$boat(Boat boat, float yaw, float partialTick, PoseStack poseStack,
        MultiBufferSource buffers, int light, CallbackInfo ci) {
        NprWaterPatches.boat(boat);
    }

    @Redirect(method = RENDER, remap = false, require = 0, at = @At(value = "INVOKE", remap = false,
        target = "Lnet/minecraft/client/model/geom/ModelPart;m_104301_(Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "Lcom/mojang/blaze3d/vertex/VertexConsumer;II)V"))
    private void endfieldNpr$waterPatch(ModelPart patch, PoseStack poseStack, VertexConsumer consumer, int light,
        int overlay) {
        if (!NprWaterPatches.defer(patch, poseStack, light)) {
            patch.render(poseStack, consumer, light, overlay);
        }
    }
}
