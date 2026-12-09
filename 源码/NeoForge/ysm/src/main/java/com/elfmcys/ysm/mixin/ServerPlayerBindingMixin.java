package com.elfmcys.ysm.mixin;

import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.network.forge.ServerPlayerBinding;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.21: send(Packet, PacketSendListener) lives on the common listener, so the game listener is checked here. */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerPlayerBindingMixin implements ServerPlayerBinding {
    @Unique
    private long ysm$playerInstanceId;

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
        at = @At("RETURN"))
    private void ysm$playerBindingSent(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        if (!((Object)this instanceof ServerGamePacketListenerImpl game))
            return;
        if (packet instanceof ClientboundLoginPacket) {
            ysm$playerInstanceId = 1;
        } else if (packet instanceof ClientboundRespawnPacket) {
            if (ysm$playerInstanceId > 0)
                ysm$playerInstanceId = ysm$playerInstanceId == Long.MAX_VALUE ? -1 : ysm$playerInstanceId + 1;
            // A dimension transfer can replace the client player while keeping this server player.
            ModelInfoCapabilityProvider.find(game.player)
                .ifPresent(ModelInfoCapability::retireProducer);
        }
    }

    @Override
    public long ysm$playerInstanceId() {
        return ysm$playerInstanceId;
    }
}
