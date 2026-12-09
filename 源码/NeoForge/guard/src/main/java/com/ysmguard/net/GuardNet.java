package com.ysmguard.net;

import com.ysmguard.GuardConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.local.LocalChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.FriendlyByteBuf;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;


/**
 * The {@code ysmguard:v1} channel. It is registered with Forge only so that the login handshake checks that both sides
 * have the mod (the server refuses clients without it unless {@code RequireClientMod = false}; a client accepts servers
 * without it); its records are consumed by {@link GuardHandler} in the pipeline and never reach Forge.
 *
 * <p>{@code ysmguard:pack} carries nothing either: it only tells the peer that this side understands pack key records
 * (ysmguard 1.2.0+). Both sides accept its absence, so 1.1.0 and 1.2.0 still connect; a protocol change would get a new
 * channel name.
 */
public final class GuardNet {
    public static final String VERSION = "1";
    public static final ResourceLocation CHANNEL_NAME = ResourceLocation.fromNamespaceAndPath("ysmguard", "v1");
    public static final ResourceLocation PACK_CHANNEL_NAME = ResourceLocation.fromNamespaceAndPath("ysmguard", "pack");
    record Frame(CustomPacketPayload.Type<Frame> type, byte[] bytes) implements CustomPacketPayload {}
    static final CustomPacketPayload.Type<Frame> WIRE = new CustomPacketPayload.Type<>(CHANNEL_NAME);
    static final CustomPacketPayload.Type<Frame> PACK = new CustomPacketPayload.Type<>(PACK_CHANNEL_NAME);

    static StreamCodec<FriendlyByteBuf, Frame> codec(CustomPacketPayload.Type<Frame> type) {
        return StreamCodec.of((buf, frame) -> buf.writeBytes(frame.bytes()), buf -> {
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return new Frame(type, bytes);
        });
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(VERSION).optional();
        // GuardHandler consumes these records before normal play dispatch.
        registrar.playBidirectional(WIRE, codec(WIRE), (frame, ctx) -> ctx.disconnect(net.minecraft.network.chat.Component.literal("Unexpected guard record")));
        registrar.playBidirectional(PACK, codec(PACK), (frame, ctx) -> ctx.disconnect(net.minecraft.network.chat.Component.literal("Unexpected guard pack record")));
    }

    static boolean remoteHasGuard(Connection connection) {
        return NetworkRegistry.hasChannel(connection, net.minecraft.network.ConnectionProtocol.PLAY, CHANNEL_NAME);
    }
    static boolean remoteHasPack(Connection connection) {
        return NetworkRegistry.hasChannel(connection, net.minecraft.network.ConnectionProtocol.PLAY, PACK_CHANNEL_NAME);
    }

    /** Called from {@code Connection#channelActive}: every network (non-memory) connection gets a handler. */
    public static void install(Connection connection, ChannelHandlerContext ctx) {
        if (ctx.channel() instanceof LocalChannel) {
            if (connection.getReceiving() == PacketFlow.CLIENTBOUND) LocalCacheKey.begin(ctx.channel());
            return;
        }
        if (ctx.pipeline().get(GuardHandler.NAME) != null)
            return;
        var server = connection.getReceiving() == PacketFlow.SERVERBOUND;
        ctx.pipeline().addBefore(ctx.name(), GuardHandler.NAME, new GuardHandler(server, connection));
    }

    public static GuardHandler.State state(Connection connection) {
        var channel = connection.channel();
        var handler = channel == null ? null : channel.pipeline().get(GuardHandler.class);
        return handler == null ? null : handler.state();
    }
}
