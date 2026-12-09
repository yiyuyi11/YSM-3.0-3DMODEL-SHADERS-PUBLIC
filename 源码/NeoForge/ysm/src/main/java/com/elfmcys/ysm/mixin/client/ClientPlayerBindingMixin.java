package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.network.forge.ClientNetworkIngress;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.21: minecraft and connection live on ClientCommonPacketListenerImpl, so they are read through accessors. */
@Mixin(ClientPacketListener.class)
public abstract class ClientPlayerBindingMixin {
    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("HEAD"))
    private void ysm$awaitPlayerBinding(CallbackInfo ci) {
        if (!Minecraft.getInstance().isSameThread())
            ClientNetworkIngress.awaitPlayerBinding(((ClientPacketListener)(Object)this).getConnection());
    }

    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("RETURN"))
    private void ysm$applyPlayerBinding(CallbackInfo ci) {
        ClientNetworkIngress.applyPlayerBinding(((ClientPacketListener)(Object)this).getConnection(),
            Minecraft.getInstance().player);
    }
}
