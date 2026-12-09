package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.util.RenderUtil;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InventoryScreen.class)
public class InventoryScreenMixin {
    @Inject(at = @At("HEAD"),
        method = "renderEntityInInventoryFollowsAngle(Lnet/minecraft/client/gui/GuiGraphics;IIIIIFFFLnet/minecraft/world/entity/LivingEntity;)V",
        remap = false)
    private static void beforeRenderEntityInInventoryFollowsAngle(CallbackInfo ci) {
        RenderUtil.setRenderingInInventory(true);
    }

    @Inject(at = @At("RETURN"),
        method = "renderEntityInInventoryFollowsAngle(Lnet/minecraft/client/gui/GuiGraphics;IIIIIFFFLnet/minecraft/world/entity/LivingEntity;)V",
        remap = false)
    private static void afterRenderEntityInInventoryFollowsAngle(CallbackInfo ci) {
        RenderUtil.setRenderingInInventory(false);
    }
}
