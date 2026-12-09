package com.slowwalk.mixin;

import com.slowwalk.SlowWalkClient;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * No sprint start while slow walk scales the input, at any walkSpeed. Forge 1.20.1's LocalPlayer.aiStep (m_8107_)
 * checks hasEnoughImpulseToStartSprinting (m_108733_) in both of its sprint starts: double-tap forward (through
 * canStartSprinting) and the sprint key. Below 0.8 x 4.317 blocks/s vanilla's forward impulse threshold of 0.8 already
 * stops both on land; this covers higher factors and walking underwater. The target is the SRG name with
 * remap = false, so no refmap is needed.
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerMixin {
    @Inject(method = "hasEnoughImpulseToStartSprinting", remap = false, at = @At("HEAD"), cancellable = true)
    private void slowwalk$noSprintStart(CallbackInfoReturnable<Boolean> cir) {
        if (SlowWalkClient.blocksSprint()) {
            cir.setReturnValue(false);
        }
    }
}
