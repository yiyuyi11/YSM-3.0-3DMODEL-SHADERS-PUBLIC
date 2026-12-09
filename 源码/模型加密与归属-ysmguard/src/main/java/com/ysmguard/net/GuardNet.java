package com.ysmguard.net;

import com.ysmguard.GuardConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.local.LocalChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.event.EventNetworkChannel;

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
    public static final ResourceLocation CHANNEL_NAME = new ResourceLocation("ysmguard", "v1");
    public static final ResourceLocation PACK_CHANNEL_NAME = new ResourceLocation("ysmguard", "pack");
    private static EventNetworkChannel channel;
    private static EventNetworkChannel packChannel;

    private GuardNet() {}

    public static void register() {
        var absent = NetworkRegistry.ABSENT.version();
        channel = NetworkRegistry.newEventChannel(CHANNEL_NAME, () -> VERSION,
            serverVersion -> VERSION.equals(serverVersion) || absent.equals(serverVersion)
                || NetworkRegistry.ACCEPTVANILLA.equals(serverVersion),
            clientVersion -> VERSION.equals(clientVersion) || !GuardConfig.requireClientMod());
        packChannel = NetworkRegistry.newEventChannel(PACK_CHANNEL_NAME, () -> VERSION, serverVersion -> true,
            clientVersion -> true);
    }

    static boolean remoteHasGuard(Connection connection) {
        return channel != null && channel.isRemotePresent(connection);
    }

    /** The peer answers pack key requests (client side: the server runs ysmguard 1.2.0+). */
    static boolean remoteHasPack(Connection connection) {
        return packChannel != null && packChannel.isRemotePresent(connection);
    }

    /**
     * Called from {@code Connection#channelActive}, before the connection reads any packet: every network connection
     * gets a handler; the client side of the memory connection to this game's integrated server (single player) gets
     * that server's cache key instead ({@link LocalCacheKey}). The integrated server's side of it gets nothing.
     */
    public static void install(Connection connection, ChannelHandlerContext ctx) {
        var server = connection.getReceiving() == PacketFlow.SERVERBOUND;
        if (ctx.channel() instanceof LocalChannel) {
            if (!server)
                LocalCacheKey.begin(ctx.channel());
            return;
        }
        if (ctx.pipeline().get(GuardHandler.NAME) != null)
            return;
        ctx.pipeline().addBefore(ctx.name(), GuardHandler.NAME, new GuardHandler(server, connection));
    }

    public static GuardHandler.State state(Connection connection) {
        var channel = connection.channel();
        var handler = channel == null ? null : channel.pipeline().get(GuardHandler.class);
        return handler == null ? null : handler.state();
    }
}
