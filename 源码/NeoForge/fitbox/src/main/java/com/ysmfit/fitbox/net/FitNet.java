package com.ysmfit.fitbox.net;

import com.ysmfit.fitbox.Resolved;
import java.util.function.Consumer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

/**
 * One server-to-client message: a player's resolved shape (or none = vanilla). Clients and servers without the mod
 * may connect; the server keeps players whose client lacks the channel vanilla, because their client could not
 * predict the fitted box.
 */
public final class FitNet {
    private static final String VERSION = "2";
    public static boolean canReport(net.minecraft.network.Connection c) {
        return net.neoforged.neoforge.network.registration.NetworkRegistry.hasChannel(c, net.minecraft.network.ConnectionProtocol.PLAY, Report.TYPE.id());
    }
    /** Client side receiver, installed by the client setup. */
    @Nullable
    public static volatile Consumer<Sync> clientHandler;
    /** Server side receiver of live shape reports. */
    @Nullable
    public static volatile java.util.function.BiConsumer<ServerPlayer, Report> reportHandler;

    private FitNet() {}

    public static void init(net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(VERSION).optional();
        registrar.playToClient(Sync.TYPE, StreamCodec.of((buf, m) -> m.write(buf), Sync::read), (m, ctx) -> {
            var h = clientHandler; if (h != null) h.accept(m);
        });
        registrar.playToServer(Report.TYPE, StreamCodec.of((buf, m) -> m.write(buf), Report::read), (m, ctx) -> {
            var h = reportHandler; if (h != null) h.accept((ServerPlayer)ctx.player(), m);
        });
    }
    /**
     * Client to server, once per tick: the sender's own live hit shapes ({@link com.ysmfit.fitbox.core.LiveReport}
     * bytes, relative to its position), its Battlefield Movement state (a FitPose ordinal, -1 for none) and the body
     * heading the shapes were posed with.
     */
    public record Report(int state, float yaw, byte[] data) implements CustomPacketPayload {
        static final Type<Report> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("ysm_fitbox", "report"));
        public Type<Report> type() { return TYPE; }
        void write(FriendlyByteBuf buf) {
            buf.writeByte(state);
            buf.writeFloat(yaw);
            buf.writeByteArray(data);
        }

        static Report read(FriendlyByteBuf buf) {
            return new Report(buf.readByte(), buf.readFloat(), buf.readByteArray(4096));
        }
    }


    public static boolean present(ServerPlayer player) {
        // Fake players (other mods' machines, the mannequin) have no network channel at all.
        return !(player instanceof net.neoforged.neoforge.common.util.FakePlayer) && player.connection != null
            && player.connection.getConnection().channel() != null && net.neoforged.neoforge.network.registration.NetworkRegistry.hasChannel(player.connection, Sync.TYPE.id());
    }

    /** To the player and everyone tracking them. */
    public static void broadcast(ServerPlayer player, @Nullable Resolved shape) {
        PacketDistributor.sendToPlayersTrackingEntityAndSelf(player, new Sync(player.getId(), shape));
    }

    public static void sendTo(ServerPlayer receiver, Player about, @Nullable Resolved shape) {
        if (present(receiver)) {
            PacketDistributor.sendToPlayer(receiver, new Sync(about.getId(), shape));
        }
    }

    /** entityId's shape; null = vanilla. */
    public record Sync(int entityId, @Nullable Resolved shape) implements CustomPacketPayload {
        static final Type<Sync> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("ysm_fitbox", "sync"));
        public Type<Sync> type() { return TYPE; }
        void write(FriendlyByteBuf buf) {
            buf.writeVarInt(entityId);
            buf.writeBoolean(shape != null);
            if (shape != null) {
                shape.write(buf);
            }
        }

        static Sync read(FriendlyByteBuf buf) {
            var id = buf.readVarInt();
            if (!buf.readBoolean()) {
                return new Sync(id, null);
            }
            try {
                return new Sync(id, Resolved.read(buf));
            } catch (java.io.IOException e) {
                return new Sync(id, null);
            }
        }
    }
}
