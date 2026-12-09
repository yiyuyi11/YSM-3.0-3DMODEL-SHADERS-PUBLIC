package com.ysmtest.bots.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.ysmtest.bots.BotNet;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut;
import net.minecraft.client.DeltaTracker;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import net.neoforged.bus.api.IEventBus;

public final class BotsClient {
   private static final KeyMapping OPEN = new KeyMapping(
      "key.ysm_testbots.open", KeyConflictContext.IN_GAME, InputConstants.UNKNOWN, "key.categories.ysm_testbots"
   );
   private static BotNet.State state = BotNet.State.EMPTY;
   private static Set<String> botNames = Set.of();
   private static boolean overlay;

   private BotsClient() {
   }

   public static void init(IEventBus var0) {
      var0.addListener(BotsClient::registerKeys);
      var0.addListener(BotsClient::registerOverlay);
      NeoForge.EVENT_BUS.addListener(BotsClient::onClientTick);
      NeoForge.EVENT_BUS.addListener(BotsClient::registerCommands);
      NeoForge.EVENT_BUS.addListener(BotsClient::onLoggingOut);
      BotNet.clientHandler = BotsClient::accept;
   }

   static BotNet.State state() {
      return state;
   }

   static boolean overlay() {
      return overlay;
   }

   static void toggleOverlay() {
      overlay = !overlay;
   }

   static boolean serverHasMod() {
      ClientPacketListener var0 = Minecraft.getInstance().getConnection();
      return var0 != null && var0.hasChannel(BotNet.ACTION);
   }

   private static void accept(BotNet.State var0) {
      state = var0;
      botNames = var0.bots().stream().map(BotNet.Bot::name).collect(Collectors.toUnmodifiableSet());
      if (Minecraft.getInstance().screen instanceof BotScreen var1) {
         var1.accept(var0, true);
      }
   }

   private static void registerKeys(RegisterKeyMappingsEvent var0) {
      var0.register(OPEN);
   }

   private static void registerOverlay(RegisterGuiLayersEvent var0) {
      var0.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("ysm_testbots","stats"), BotsClient::renderOverlay);
   }

   private static void registerCommands(RegisterClientCommandsEvent var0) {
      var0.getDispatcher()
         .register((LiteralArgumentBuilder)((LiteralArgumentBuilder)Commands.literal("ysmbots").then(Commands.literal("gui").executes(var0x -> {
            Minecraft var1 = Minecraft.getInstance();
            var1.tell(() -> var1.setScreen(new BotScreen()));
            return 1;
         }))).then(Commands.literal("overlay").executes(var0x -> {
            toggleOverlay();
            return 1;
         })));
   }

   private static void onClientTick(ClientTickEvent.Post var0) {
      Minecraft var1 = Minecraft.getInstance();

      while (OPEN.consumeClick()) {
         if (var1.player != null && var1.screen == null) {
            var1.setScreen(new BotScreen());
         }
      }
   }

   private static void onLoggingOut(LoggingOut var0) {
      state = BotNet.State.EMPTY;
      botNames = Set.of();
   }

   private static void renderOverlay(GuiGraphics var1, DeltaTracker delta) {
      Minecraft var5 = Minecraft.getInstance();
      if (overlay && !var5.getDebugOverlay().showDebugScreen() && var5.level != null) {
         int var6 = 0;

         for (AbstractClientPlayer var8 : var5.level.players()) {
            if (botNames.contains(var8.getGameProfile().getName())) {
               var6++;
            }
         }

         var1.drawString(var5.font, Component.translatable("ysm_testbots.overlay", new Object[]{var5.getFps(), state.bots().size(), var6}), 4, 4, 16777215);
      }
   }
}
