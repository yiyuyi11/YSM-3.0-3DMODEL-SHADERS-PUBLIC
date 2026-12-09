package com.ysmguard.net;

import com.elfmcys.ysm.network.NetworkHandler;
import com.mojang.logging.LogUtils;
import com.ysmguard.cache.CacheKeys;
import com.ysmguard.pack.PackGrants;
import com.ysmguard.pack.PackKeyClient;
import com.ysmguard.server.ServerSecret;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;

/**
 * Sits between Minecraft's packet codec and the connection's packet handler. YSM's play-phase custom payloads never
 * pass in the clear: on a protected connection they are sealed into {@code ysmguard:v1} records, and plaintext YSM
 * payloads arriving from the peer are dropped.
 *
 * <p>Server: right before the first play packet ({@code ClientboundLoginPacket}) it sends HELLO, if the client has
 * this mod; YSM writes are held until the client's CLIENT_HELLO arrives, then the per-player cache key and the held
 * writes go out sealed. Client: HELLO before the login packet means a protected server; the login packet without a
 * prior HELLO means an unprotected server, and YSM traffic stays as YSM sends it. All state lives on the event loop.
 *
 * <p>Pack keys: a client connected to a server with pack support ({@link GuardNet#remoteHasPack}) sends sealed pack
 * key requests ({@link PackKeyClient}); the server decides each one on the server thread ({@link PackGrants}) and
 * answers sealed.
 */
public final class GuardHandler extends ChannelDuplexHandler {
    public static final String NAME = "ysmguard";
    private static final Logger LOG = LogUtils.getLogger();
    /** Pack key requests of one connection waiting for the server thread; more are denied unchecked (as YSM's 256). */
    private static final int MAX_PENDING_KEY_REQUESTS = 256;

    public enum State { INIT, AWAIT_CLIENT, SEALED, PLAIN }

    private record Pending(Object message, ChannelPromise promise) {}

    private final boolean server;
    private final Connection connection;
    private final ArrayDeque<Pending> held = new ArrayDeque<>();
    private volatile State state = State.INIT;
    private Handshake.Server serverHandshake;
    private GuardCrypto.Session session;
    private boolean droppedLogged;
    private volatile ChannelHandlerContext context;
    private PackKeyClient packKeys;
    private int pendingKeyRequests;

    GuardHandler(boolean server, Connection connection) {
        this.server = server;
        this.connection = connection;
    }

    public State state() {
        return state;
    }

    private static CustomPacketPayload wire(Object packet) {
        if (packet instanceof ClientboundCustomPayloadPacket client) return client.payload();
        if (packet instanceof ServerboundCustomPayloadPacket server) return server.payload();
        return null;
    }

    private static boolean isYsm(Object packet) { return wire(packet) instanceof NetworkHandler.WireFrame; }
    private static boolean isGuard(Object packet) { return wire(packet) instanceof GuardNet.Frame frame && frame.type().equals(GuardNet.WIRE); }
    private static byte[] payload(Object packet) {
        var data = wire(packet);
        return data instanceof NetworkHandler.WireFrame ysm ? ysm.bytes() : ((GuardNet.Frame)data).bytes();
    }
    private static void release(Object packet) { /* Payloads own heap arrays in 1.21.1. */ }
    private static CustomPacketPayload make(ResourceLocation channel, byte[] bytes) {
        if (channel.equals(NetworkHandler.CHANNEL_NAME)) return new NetworkHandler.WireFrame(bytes);
        if (channel.equals(GuardNet.CHANNEL_NAME)) return new GuardNet.Frame(GuardNet.WIRE, bytes);
        throw new IllegalArgumentException("Unknown channel " + channel);
    }
    private Object outbound(ResourceLocation channel, byte[] bytes) {
        var frame = make(channel, bytes);
        return server ? new ClientboundCustomPayloadPacket(frame) : new ServerboundCustomPayloadPacket(frame);
    }
    private Object inbound(ResourceLocation channel, byte[] bytes, int offset) {
        var frame = make(channel, java.util.Arrays.copyOfRange(bytes, offset, bytes.length));
        return server ? new ServerboundCustomPayloadPacket(frame) : new ClientboundCustomPayloadPacket(frame);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
        if (isYsm(message)) {
            switch (state) {
                case SEALED -> writeSealed(ctx, message, promise);
                case PLAIN -> ctx.write(message, promise);
                default -> held.add(new Pending(message, promise));
            }
            return;
        }
        if (server && state == State.INIT && message instanceof ClientboundLoginPacket) {
            if (GuardNet.remoteHasGuard(connection)) {
                serverHandshake = new Handshake.Server();
                state = State.AWAIT_CLIENT;
                ctx.write(outbound(GuardNet.CHANNEL_NAME, serverHandshake.hello()));
            } else {
                if (com.ysmguard.GuardConfig.requireClientMod()) {
                    promise.tryFailure(new IllegalStateException("Required ysmguard missing"));
                    ctx.close();
                    return;
                }
                LOG.warn("ysmguard: {} has no ysmguard; YSM data to this client is NOT encrypted",
                    connection.getRemoteAddress());
                state = State.PLAIN;
                releaseHeld(ctx, false);
            }
        }
        ctx.write(message, promise);
    }

    private void writeSealed(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
        try {
            var bytes = payload(message);
            ctx.write(outbound(GuardNet.CHANNEL_NAME, Handshake.seal(session, Handshake.INNER_YSM, bytes, 0,
                bytes.length)), promise);
        } catch (Exception failure) {
            promise.tryFailure(failure);
            fail(ctx, "sealing failed", failure);
        }
    }

    private void releaseHeld(ChannelHandlerContext ctx, boolean sealed) {
        while (!held.isEmpty()) {
            var pending = held.poll();
            if (sealed)
                writeSealed(ctx, pending.message(), pending.promise());
            else
                ctx.write(pending.message(), pending.promise());
        }
        ctx.flush();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
        if (isGuard(message)) {
            byte[] bytes;
            try {
                bytes = payload(message);
            } finally {
                release(message);
            }
            try {
                onGuard(ctx, bytes);
            } catch (Exception failure) {
                fail(ctx, "bad ysmguard record", failure);
            }
            return;
        }
        if (isYsm(message) && state != State.PLAIN) {
            release(message);
            if (!droppedLogged) {
                droppedLogged = true;
                LOG.warn("ysmguard: dropped unencrypted YSM data from {} (state {})", connection.getRemoteAddress(),
                    state);
            }
            return;
        }
        if (!server && state == State.INIT && message instanceof ClientboundLoginPacket) {
            state = State.PLAIN;
            releaseHeld(ctx, false);
        }
        ctx.fireChannelRead(message);
    }

    private void onGuard(ChannelHandlerContext ctx, byte[] bytes) throws Exception {
        if (bytes.length == 0)
            throw new IllegalArgumentException("Empty record");
        var type = bytes[0];
        if (server && type == Handshake.CLIENT_HELLO && state == State.AWAIT_CLIENT) {
            session = serverHandshake.accept(bytes);
            serverHandshake = null;
            state = State.SEALED;
            var player = connection.getPacketListener() instanceof ServerGamePacketListenerImpl listener
                ? listener.player : null;
            if (player != null) {
                var key = ServerSecret.cacheKey(player.getUUID());
                ctx.write(outbound(GuardNet.CHANNEL_NAME,
                    Handshake.seal(session, Handshake.INNER_CACHE_KEY, key, 0, key.length)));
                Arrays.fill(key, (byte)0);
            }
            LOG.info("ysmguard: encrypted YSM channel established with {}",
                player != null ? player.getGameProfile().getName() : connection.getRemoteAddress());
            releaseHeld(ctx, true);
            return;
        }
        if (!server && type == Handshake.HELLO && state == State.INIT) {
            var reply = Handshake.respond(bytes);
            session = reply.session();
            state = State.SEALED;
            ctx.write(outbound(GuardNet.CHANNEL_NAME, reply.clientHello()));
            LOG.info("ysmguard: server protects YSM data; encrypted channel established");
            // Before the login packet is passed on, so YSM's session (bound on login) sees these keys.
            if (GuardNet.remoteHasPack(connection)) {
                packKeys = new PackKeyClient(request -> sendSealed(Handshake.INNER_PACK_KEY_REQUEST, request));
                PackKeyClient.begin(packKeys);
            }
            releaseHeld(ctx, true);
            return;
        }
        if (type == Handshake.SEALED && state == State.SEALED) {
            var inner = Handshake.open(session, bytes);
            switch (inner[0]) {
                case Handshake.INNER_YSM -> ctx.fireChannelRead(inbound(NetworkHandler.CHANNEL_NAME, inner, 1));
                case Handshake.INNER_CACHE_KEY -> {
                    if (server || inner.length != 33)
                        throw new IllegalArgumentException("Unexpected cache key record");
                    CacheKeys.begin(Arrays.copyOfRange(inner, 1, 33), this);
                    Arrays.fill(inner, (byte)0);
                }
                case Handshake.INNER_PACK_KEY_REQUEST -> {
                    if (!server)
                        throw new IllegalArgumentException("Unexpected pack key request");
                    onPackKeyRequest(ctx, Handshake.parsePackKeyRequest(inner));
                }
                case Handshake.INNER_PACK_KEY_RESPONSE -> {
                    if (server || packKeys == null)
                        throw new IllegalArgumentException("Unexpected pack key response");
                    try {
                        var response = Handshake.parsePackKeyResponse(inner);
                        packKeys.accept(response.requestId(), response.key());
                    } finally {
                        Arrays.fill(inner, (byte)0);
                    }
                }
                default -> throw new IllegalArgumentException("Unknown inner record " + inner[0]);
            }
            return;
        }
        throw new IllegalStateException("Unexpected record " + type + " in state " + state);
    }

    private void fail(ChannelHandlerContext ctx, String what, Exception failure) {
        LOG.error("ysmguard: {} on {}; closing the connection", what, connection.getRemoteAddress(), failure);
        ctx.close();
    }

    /** Server: decides one pack key request on the server thread and answers it sealed, on the event loop. */
    private void onPackKeyRequest(ChannelHandlerContext ctx, Handshake.PackKeyRequest request) {
        var gameServer = ServerLifecycleHooks.getCurrentServer();
        if (gameServer == null || pendingKeyRequests >= MAX_PENDING_KEY_REQUESTS) {
            answerPackKey(ctx, request.requestId(), null);
            return;
        }
        pendingKeyRequests++;
        gameServer.execute(() -> {
            byte[] key = null;
            try {
                var player = connection.getPacketListener() instanceof ServerGamePacketListenerImpl listener
                    ? listener.player : null;
                key = PackGrants.grant(player, request.modelId(), request.containerId());
            } catch (RuntimeException failure) {
                LOG.warn("ysmguard: pack key check for {} failed: {}", request.modelId(), failure.toString());
            }
            var granted = key;
            try {
                ctx.executor().execute(() -> {
                    pendingKeyRequests--;
                    answerPackKey(ctx, request.requestId(), granted);
                });
            } catch (RejectedExecutionException closed) {
                if (granted != null)
                    Arrays.fill(granted, (byte)0);
            }
        });
    }

    private void answerPackKey(ChannelHandlerContext ctx, int requestId, byte[] key) {
        var answer = Handshake.packKeyResponse(requestId, key);
        if (key != null)
            Arrays.fill(key, (byte)0);
        writeRecord(ctx, Handshake.INNER_PACK_KEY_RESPONSE, answer);
    }

    /** Client: one sealed record from any thread; sealing and writing happen on the event loop, in record order. */
    private void sendSealed(byte innerType, byte[] data) {
        var ctx = context;
        if (ctx == null)
            throw new IllegalStateException("ysmguard handler is not attached");
        ctx.executor().execute(() -> writeRecord(ctx, innerType, data));
    }

    private void writeRecord(ChannelHandlerContext ctx, byte innerType, byte[] data) {
        try {
            if (state == State.SEALED && ctx.channel().isActive())
                ctx.writeAndFlush(outbound(GuardNet.CHANNEL_NAME, Handshake.seal(session, innerType, data, 0,
                    data.length)));
        } catch (Exception failure) {
            fail(ctx, "sealing failed", failure);
        } finally {
            Arrays.fill(data, (byte)0);
        }
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        dropHeld();
        if (!server) {
            CacheKeys.end(this);
            if (packKeys != null)
                PackKeyClient.end(packKeys);
        }
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        dropHeld();
    }

    private void dropHeld() {
        while (!held.isEmpty())
            held.poll().promise().tryFailure(new ClosedChannelException());
    }
}
