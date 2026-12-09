package com.elfmcys.ysm.network;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.network.NetworkTrace.Frame;
import com.elfmcys.ysm.network.forge.ClientNetworkIngress;
import com.elfmcys.ysm.network.forge.ClientConnectionProtocol;
import com.elfmcys.ysm.network.forge.ForgeUniBufferIO;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.ProtocolMessageSpec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import io.netty.buffer.Unpooled;
import io.netty.util.AttributeKey;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.codec.StreamCodec;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.HandlerThread;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import java.util.function.Consumer;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** The sole Forge adapter for the current YSM frame protocol. */
public final class NetworkHandler {
    public static final String VERSION = ProtocolVersion.TRANSPORT_VERSION;
    public static final ResourceLocation CHANNEL_NAME =
        ResourceLocation.fromNamespaceAndPath(YesSteveModel.MOD_ID, ProtocolVersion.CHANNEL_PATH);
    private static final AttributeKey<ServerTrace> SERVER_TRACE = AttributeKey.valueOf("ysm:server_trace");

    public record WireFrame(byte[] bytes) implements CustomPacketPayload {
        static final Type<WireFrame> TYPE = new Type<>(CHANNEL_NAME);
        static final StreamCodec<FriendlyByteBuf, WireFrame> CODEC = StreamCodec.of(
            (buf, frame) -> buf.writeBytes(frame.bytes()),
            buf -> {
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                return new WireFrame(bytes);
            });
        @Override public Type<WireFrame> type() { return TYPE; }
    }

    private NetworkHandler() {}

    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        event.registrar(VERSION).optional().executesOn(HandlerThread.NETWORK)
            .playBidirectional(WireFrame.TYPE, WireFrame.CODEC, NetworkHandler::receive);
    }

    @SuppressWarnings("ConstantValue")
    public static boolean isPlayerChannelPresent(ServerPlayer player) {
        return player.connection != null && NetworkRegistry.hasChannel(player.connection, CHANNEL_NAME);
    }

    public static boolean isRemoteChannelPresent() {
        ClientPacketListener listener = Minecraft.getInstance().getConnection();
        return listener != null && isChannelPresent(listener.getConnection());
    }

    public static boolean isChannelPresent(@Nullable Connection connection) {
        return connection != null && connection.channel() != null && NetworkRegistry.hasChannel(connection, net.minecraft.network.ConnectionProtocol.PLAY, CHANNEL_NAME);
    }

    public static int sendToServer(Connection connection, NetworkPayload<?> payload) {
        return sendToServer(connection, payload, RuntimeTrace.client().context());
    }

    public static int sendToServer(Connection connection, NetworkPayload<?> payload, @Nullable TraceContext trace) {
        try (payload; var protobuf = ProtocolBuffer.serialize(payload.protobuf());
            var empty = ArrayBuffer.allocate(0)) {
            var spec = messageSpec(payload.protobuf(), PacketFlow.SERVERBOUND);
            var raw = payload.raw().<UniBuffer>map(value -> value).orElse(empty);
            spec.attachmentPolicy().validate(raw.size());
            try (var frame = FrameCodec.encode(spec.id(), protobuf, raw)) {
                sendFrame(PacketFlow.SERVERBOUND, wire -> connection.send(new ServerboundCustomPayloadPacket(wire)),
                    frame, trace, spec.id(), null);
                return frame.size();
            }
        }
    }

    public static void sendToServer(Connection connection, ProtoMessage<?> message) {
        sendToServer(connection, payload(message));
    }

    public static void sendToServer(Connection connection, ProtoMessage<?> message, @Nullable TraceContext trace) {
        sendToServer(connection, payload(message), trace);
    }

    public static void sendToServer(ProtoMessage<?> message) {
        sendToServer(payload(message));
    }

    public static void sendToServer(NetworkPayload<?> payload) {
        var listener = Minecraft.getInstance().getConnection();
        var connection = listener == null ? null : listener.getConnection();
        var trace = RuntimeTrace.client().context();
        if (!isChannelPresent(connection)) {
            try (payload) {
                NetworkTrace.dropped(trace, MessageDirection.CLIENT_TO_SERVER, payload.protobuf(),
                    "channel-unavailable");
            }
            return;
        }
        send(PacketFlow.SERVERBOUND, wire -> PacketDistributor.sendToServer(wire), payload, trace, null);
    }

    public static void sendToClientPlayer(ProtoMessage<?> message, Player player) {
        sendToClientPlayer(payload(message), player);
    }

    public static void sendToClientPlayer(NetworkPayload<?> payload, Player player) {
        var trace = player instanceof ServerPlayer serverPlayer && serverPlayer.connection != null
            ? serverTrace(serverPlayer.connection.getConnection(), serverPlayer) : null;
        send(PacketFlow.CLIENTBOUND, wire -> PacketDistributor.sendToPlayer((ServerPlayer) player, wire), payload,
            trace, player.getUUID());
    }

    public static void broadcastToVisiblePlayers(ProtoMessage<?> message, Entity centerEntity) {
        send(PacketFlow.CLIENTBOUND, wire -> PacketDistributor.sendToPlayersTrackingEntity(centerEntity, wire),
            payload(message), ServerModelService.networkTrace(centerEntity.level().getServer()), null);
    }

    public static void broadcastToVisiblePlayersAndSelf(ProtoMessage<?> message, Entity centerEntity) {
        send(PacketFlow.CLIENTBOUND, wire -> PacketDistributor.sendToPlayersTrackingEntityAndSelf(centerEntity, wire),
            payload(message), ServerModelService.networkTrace(centerEntity.level().getServer()), null);
    }

    public static void sendFrameToClient(Connection connection, OutboundFrame frame) {
        sendFrame(PacketFlow.CLIENTBOUND, wire -> connection.send(new ClientboundCustomPayloadPacket(wire)), frame,
            null, NetworkTrace.UNKNOWN, null);
    }

    private static void sendFrame(PacketFlow direction, Consumer<WireFrame> sender, OutboundFrame frame,
        @Nullable TraceContext trace, int messageId, @Nullable UUID peer) {
        var diagnosticDirection = direction == PacketFlow.SERVERBOUND ? MessageDirection.CLIENT_TO_SERVER
            : MessageDirection.SERVER_TO_CLIENT;
        NetworkTrace.frame(trace, diagnosticDirection, messageId, Frame.ATTEMPT, peer);
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer(frame.size(), frame.size()));
        var submitted = false;
        try {
            ForgeUniBufferIO.write(buffer, frame.borrow());
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            var packet = new WireFrame(bytes);
            sender.accept(packet);
            submitted = true;
            NetworkTrace.submitted(trace, diagnosticDirection, messageId, frame.size(), peer);
        } finally {
            buffer.release();
            if (!submitted) {
                NetworkTrace.frame(trace, diagnosticDirection, messageId, Frame.SEND_FAILED, peer);
            }
        }
    }

    private static void send(PacketFlow flow, Consumer<WireFrame> sender, NetworkPayload<?> payload,
        @Nullable TraceContext trace, @Nullable UUID peer) {
        try (payload; var protobuf = ProtocolBuffer.serialize(payload.protobuf())) {
            var attachment =
                payload.raw().<UniBuffer>map(value -> value).orElseGet(() -> ArrayBuffer.borrow(new byte[0]));
            var spec = messageSpec(payload.protobuf(), flow);
            spec.attachmentPolicy().validate(attachment.size());
            try (var frame = FrameCodec.encode(spec.id(), protobuf, attachment)) {
                sendFrame(flow, sender, frame, trace, spec.id(), peer);
            }
        }
    }

    private static ProtocolMessageSpec<?> messageSpec(ProtoMessage<?> message, PacketFlow direction) {
        var spec = ProtocolMessages.REGISTRY.find(message.getClass()).orElseThrow(
            () -> new IllegalArgumentException("Unregistered protocol message type: " + message.getClass().getName()));
        var expected = direction == PacketFlow.SERVERBOUND ? MessageDirection.CLIENT_TO_SERVER
            : MessageDirection.SERVER_TO_CLIENT;
        if (!spec.direction().accepts(expected)) {
            throw new IllegalArgumentException("Protocol message has the wrong network direction");
        }
        return spec;
    }

    private static void receive(WireFrame packet, IPayloadContext ctx) {
        java.util.function.Supplier<IPayloadContext> context = () -> ctx;
        var direction = ctx.flow() == PacketFlow.SERVERBOUND ? MessageDirection.CLIENT_TO_SERVER
            : MessageDirection.SERVER_TO_CLIENT;
        var trace = receiveTrace(ctx);
        var peer =
            direction == MessageDirection.CLIENT_TO_SERVER && NetworkTrace.enabled(trace) ? serverPeer(ctx) : null;
        var buffer = new FriendlyByteBuf(Unpooled.wrappedBuffer(packet.bytes()));
        var frameBytes = buffer.readableBytes();
        var start = buffer.readerIndex();
        observeReceive(trace, direction, buffer, start, frameBytes, Frame.RECEIVED, peer);
        try {
            var wire = com.elfmcys.ysm.buffer.SharedNativeBuffer.adopt(ForgeUniBufferIO.readNative(buffer, frameBytes));
            try (var frame = FrameCodec.decode(wire, id -> ProtocolInbound.accepts(id, direction))) {
                var spec = ProtocolMessages.REGISTRY.find(frame.messageId()).orElseThrow();
                ProtocolInbound.dispatch(frame, spec, context, trace, direction, peer);
            }
        } catch (RuntimeException error) {
            observeReceive(trace, direction, buffer, start, frameBytes, Frame.DROPPED, peer);
            YesSteveModel.LOGGER.warn("Rejected invalid YSM frame", error);
            if (direction == MessageDirection.SERVER_TO_CLIENT) {
                var connection = ctx.connection();
                ClientNetworkIngress.submit(connection, ClientConnectionProtocol::failProtocolSession);
            }
        } finally {
            buffer.release();
        }
    }

    private static void observeReceive(@Nullable TraceContext trace, MessageDirection direction, FriendlyByteBuf packet,
        int start, int frameBytes, Frame stage, @Nullable UUID peer) {
        if (NetworkTrace.enabled(trace)) {
            var id = frameBytes == 0 ? NetworkTrace.UNKNOWN : packet.getUnsignedByte(start) >>> 1;
            NetworkTrace.frame(trace, direction, id, stage, peer);
        }
    }

    public static @Nullable TraceContext receiveTrace(IPayloadContext source) {
        var connection = source.connection();
        return source.flow() == PacketFlow.CLIENTBOUND ? RuntimeTrace.client().context()
            : serverTrace(connection, source.player() instanceof ServerPlayer sender ? sender : null);
    }

    public static void bindServerTrace(Connection connection, TraceContext trace, UUID peer) {
        connection.channel().attr(SERVER_TRACE).setIfAbsent(new ServerTrace(trace, peer));
    }

    public static @Nullable UUID serverPeer(IPayloadContext source) {
        if (source.player() instanceof ServerPlayer sender)
            return sender.getUUID();
        var bound = boundServerTrace(source.connection());
        return bound == null ? null : bound.peer;
    }

    private static @Nullable ServerTrace boundServerTrace(Connection connection) {
        var channel = connection.channel();
        return channel == null ? null : channel.attr(SERVER_TRACE).get();
    }

    private static @Nullable TraceContext serverTrace(Connection connection, @Nullable ServerPlayer sender) {
        var bound = boundServerTrace(connection);
        if (bound != null)
            return bound.trace;
        return sender == null ? null : ServerModelService.networkTrace(sender.level().getServer());
    }

    private record ServerTrace(TraceContext trace, UUID peer) {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static NetworkPayload<?> payload(ProtoMessage<?> message) {
        return NetworkPayload.protobuf((ProtoMessage)message);
    }
}
