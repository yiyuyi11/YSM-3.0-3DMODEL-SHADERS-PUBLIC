package com.ysmtest.bots;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.network.*;
import net.minecraft.network.chat.*;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

public final class BotNet {
    public static final CustomPacketPayload.Type<Action> ACTION = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("ysm_testbots","action"));
    public static final CustomPacketPayload.Type<State> STATE = new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath("ysm_testbots","state"));
    public static volatile Consumer<State> clientHandler;

    static void register(RegisterPayloadHandlersEvent event) {
        var registry = event.registrar("1").optional();
        registry.playToServer(ACTION, StreamCodec.ofMember(Action::write, Action::read),
            (action, ctx) -> Bots.handle((ServerPlayer)ctx.player(), action));
        registry.playToClient(STATE, StreamCodec.ofMember(State::write, State::read), (state, ctx) -> {
            var handler = clientHandler;
            if (handler != null) handler.accept(state);
        });
    }
    static boolean present(ServerPlayer player) {
        return !(player instanceof BotPlayer) && player.connection.hasChannel(STATE);
    }
    static void send(ServerPlayer player, State state) { PacketDistributor.sendToPlayer(player, state); }
   public static record Action(int op, int count, String target, String model) implements CustomPacketPayload {
      @Override public Type<Action> type() { return ACTION; }
      public static final int REFRESH = 0;
      public static final int SPAWN = 1;
      public static final int CLEAR = 2;
      public static final int WALK = 3;
      public static final int MODEL = 4;

      void write(RegistryFriendlyByteBuf var1) {
         var1.writeVarInt(this.op);
         var1.writeVarInt(this.count);
         var1.writeUtf(this.target);
         var1.writeUtf(this.model);
      }

      static BotNet.Action read(FriendlyByteBuf var0) {
         return new BotNet.Action(var0.readVarInt(), var0.readVarInt(), var0.readUtf(), var0.readUtf());
      }
   }

   public static record Bot(String name, String model) {
   }

   public static record State(boolean control, boolean walking, List<BotNet.Bot> bots, List<String> models, Component message) implements CustomPacketPayload {
      @Override public Type<State> type() { return STATE; }
      public static final BotNet.State EMPTY = new BotNet.State(false, false, List.of(), List.of(), Component.empty());

      void write(RegistryFriendlyByteBuf var1) {
         var1.writeBoolean(this.control);
         var1.writeBoolean(this.walking);
         var1.writeCollection(this.bots, (var0, var1x) -> {
            var0.writeUtf(var1x.name());
            var0.writeUtf(var1x.model());
         });
         var1.writeCollection(this.models, FriendlyByteBuf::writeUtf);
         ComponentSerialization.TRUSTED_STREAM_CODEC.encode(var1, this.message);
      }

      static BotNet.State read(RegistryFriendlyByteBuf var0) {
         return new BotNet.State(
            var0.readBoolean(),
            var0.readBoolean(),
            var0.readList(var0x -> new BotNet.Bot(var0x.readUtf(), var0x.readUtf())),
            var0.readList(FriendlyByteBuf::readUtf),
            ComponentSerialization.TRUSTED_STREAM_CODEC.decode(var0)
         );
      }
   }
}
