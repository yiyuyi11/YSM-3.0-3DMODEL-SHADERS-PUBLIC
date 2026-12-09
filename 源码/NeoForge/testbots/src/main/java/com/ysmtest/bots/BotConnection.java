package com.ysmtest.bots;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.*;
import net.minecraft.network.protocol.*;
import javax.annotation.Nullable;

final class BotConnection extends Connection {
    BotConnection() {
        super(PacketFlow.SERVERBOUND);
        new EmbeddedChannel(this);
    }
    @Override public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocol, T listener) {}
    @Override public void setupOutboundProtocol(ProtocolInfo<?> protocol) {}
    @Override public void send(Packet<?> packet, @Nullable PacketSendListener listener, boolean flush) {
        if (listener != null) listener.onSuccess();
    }
}
