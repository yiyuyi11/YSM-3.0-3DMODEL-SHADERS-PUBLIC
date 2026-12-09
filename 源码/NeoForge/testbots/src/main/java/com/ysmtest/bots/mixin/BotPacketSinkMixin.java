package com.ysmtest.bots.mixin;

import com.ysmtest.bots.BotPlayer;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerCommonPacketListenerImpl.class)
abstract class BotPacketSinkMixin {
    // The headless player has no remote payload channels. Real observers still
    // receive tracker, player-info and YSM packets on their own connections.
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
            at = @At("HEAD"), cancellable = true)
    private void discardHeadlessDelivery(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        if ((Object)this instanceof ServerGamePacketListenerImpl game && game.player instanceof BotPlayer) {
            if (listener != null) listener.onSuccess();
            ci.cancel();
        }
    }
}
