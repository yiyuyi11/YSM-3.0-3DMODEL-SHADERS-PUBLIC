package com.ysmtest.bots;

import com.mojang.authlib.GameProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent;
import net.neoforged.neoforge.event.level.LevelEvent.Unload;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import org.jetbrains.annotations.Nullable;

public final class Bots {
   public static final String NAME_PREFIX = "ysmbot_";
   public static final int MAX_BOTS = 200;
   private static final double INNER_RADIUS = 1.5;
   private static final double SPACING = 1.6;
   private static final double GOLDEN_ANGLE = Math.PI * (3.0 - Math.sqrt(5.0));
   private static final Component REMOVED = Component.literal("Removed by ysm_testbots");
   private static final Map<UUID, BotPlayer> BOTS = new LinkedHashMap<>();
   private static boolean walking;
   private static boolean batch;

   private Bots() {
   }

   public static boolean walking() {
      return walking;
   }

   public static List<BotPlayer> list() {
      return new ArrayList<>(BOTS.values());
   }

   @Nullable
   public static BotPlayer byName(String var0) {
      for (BotPlayer var2 : BOTS.values()) {
         if (var2.getScoreboardName().equalsIgnoreCase(var0)) {
            return var2;
         }
      }

      return null;
   }

   public static boolean canControl(CommandSourceStack var0) {
      if (var0.hasPermission(2)) {
         return true;
      } else {
         if (var0.getEntity() instanceof ServerPlayer var1 && canControl(var1)) {
            return true;
         }

         return false;
      }
   }

   public static boolean canControl(ServerPlayer var0) {
      return var0.hasPermissions(2) || var0.server.isSingleplayerOwner(var0.getGameProfile());
   }

   public static Component spawn(ServerLevel var0, Vec3 var1, int var2, double var3) {
      MinecraftServer var5 = var0.getServer();
      int var6 = Math.min(var2, 200 - BOTS.size());
      if (var6 <= 0) {
         return Component.translatableWithFallback("ysm_testbots.msg.limit", "There are already %s bots (the limit)", new Object[]{200}).withStyle(ChatFormatting.RED);
      } else {
         double var7 = 2.25;
         double var9 = var3 > 0.0 ? Math.max(var3, 2.0) : Math.sqrt(var7 + (double)var6 * 1.6 * 1.6 / Math.PI);
         Random var11 = new Random();
         double var12 = var11.nextDouble() * 2.0 * Math.PI;
         int var14 = 0;
         int var15 = 0;

         for (int var16 = 0; var16 < var6; var16++) {
            String var17;
            do {
               var17 = String.format(Locale.ROOT, "%s%02d", "ysmbot_", ++var14);
            } while (var5.getPlayerList().getPlayerByName(var17) != null);

            double var18 = Math.sqrt(var7 + (var9 * var9 - var7) * ((double)var16 + 0.5) / (double)var6);
            double var20 = var12 + (double)var16 * GOLDEN_ANGLE;
            double var22 = var1.x + var18 * Math.cos(var20);
            double var24 = var1.z + var18 * Math.sin(var20);
            float var26 = (float)Math.toDegrees(Math.atan2(var1.z - var24, var1.x - var22)) - 90.0F;
            float var27 = (float)(var11.nextBoolean() ? 1 : -1) * (5.0F + var11.nextFloat() * 3.0F);

            try {
               join(var5, var0, var17, var22, standingY(var0, var22, var1.y, var24), var24, var26, var27);
            } catch (RuntimeException var29) {
               TestBotsMod.LOG.error("Could not spawn bot {}", var17, var29);
               return Component.translatableWithFallback("ysm_testbots.msg.spawn_failed", "Spawned %s bot(s), then failed: %s", new Object[]{var15, var29.toString()})
                  .withStyle(ChatFormatting.RED);
            }

            var15++;
         }

         return Component.translatableWithFallback("ysm_testbots.msg.spawned", "Spawned %s bot(s); %s in total", new Object[]{var15, BOTS.size()});
      }
   }

   private static void join(MinecraftServer var0, ServerLevel var1, String var2, double var3, double var5, double var7, float var9, float var10) {
      GameProfile var11 = new GameProfile(UUID.nameUUIDFromBytes(("ysm_testbots:" + var2).getBytes(java.nio.charset.StandardCharsets.UTF_8)), var2);
      
      ServerLevel var12 = var0.overworld();
      BotPlayer var13 = new BotPlayer(var0, var12, var11, var10);
      if (var1 == var12) {
         var13.moveTo(var3, var5, var7, var9, 0.0F);
      }

      BotConnection connection = new BotConnection();
      try {
         var0.getPlayerList().placeNewPlayer(connection, var13, net.minecraft.server.network.CommonListenerCookie.createInitial(var11, false));
      } catch (RuntimeException failure) {
         if (var0.getPlayerList().getPlayer(var13.getUUID()) == var13) var0.getPlayerList().remove(var13);
         connection.disconnect(REMOVED);
         throw failure;
      }
      BOTS.put(var13.getUUID(), var13);
      if (var13.serverLevel() != var1) {
         var13.teleportTo(var1, var3, var5, var7, var9, 0.0F);
      }

      var13.setYHeadRot(var9);
      var13.setYBodyRot(var9);
      var13.setGameMode(GameType.CREATIVE);
      var13.getAdvancements().stopListening();
      if (!YsmModels.applyDefault(var13)) {
         TestBotsMod.LOG.warn("YSM gave bot {} no model", var2);
      }
   }

   private static double standingY(ServerLevel var0, double var1, double var3, double var5) {
      EntityDimensions var7 = EntityType.PLAYER.getDimensions();
      int var8 = Mth.floor(var3);

      for (int var9 = 0; var9 <= 8; var9++) {
         for (int var13 : var9 == 0 ? new int[]{var8} : new int[]{var8 + var9, var8 - var9}) {
            AABB var14 = var7.makeBoundingBox(var1, (double)var13, var5);
            if (var0.noCollision(var14) && !var0.noCollision(var14.move(0.0, -1.0, 0.0))) {
               return (double)var13;
            }
         }
      }

      return var3;
   }

   static void remove(BotPlayer var0) {
      if (BOTS.remove(var0.getUUID(), var0)) {
         PlayerList var1 = var0.server.getPlayerList();

         try {
            var0.connection.onDisconnect(new net.minecraft.network.DisconnectionDetails(REMOVED));
         } finally {
            if (var1.getPlayer(var0.getUUID()) == var0) {
               var1.remove(var0);
            }

            var0.connection.getConnection().disconnect(REMOVED);
         }
      }
   }

   public static int clear() {
      List<BotPlayer> var0 = list();
      batch = true;

      try {
         for (BotPlayer var2 : var0) {
            try {
               remove(var2);
            } catch (RuntimeException var7) {
               TestBotsMod.LOG.error("Could not remove bot {}", var2.getScoreboardName(), var7);
            }
         }
      } finally {
         batch = false;
      }

      return var0.size();
   }

   public static Component cleared(int var0) {
      return Component.translatableWithFallback("ysm_testbots.msg.cleared", "Removed %s bot(s)", new Object[]{var0});
   }

   public static Component setWalking(boolean var0) {
      walking = var0;
      return var0
         ? Component.translatableWithFallback("ysm_testbots.msg.walking_on", "Bots walk in small circles")
         : Component.translatableWithFallback("ysm_testbots.msg.walking_off", "Bots stand still");
   }

   public static Component setModel(String var0, String var1) {
      boolean var2 = "all".equalsIgnoreCase(var0);
      BotPlayer var3 = var2 ? null : byName(var0);
      List var4 = var2 ? list() : (var3 == null ? List.of() : List.of(var3));
      if (var4.isEmpty()) {
         return (var2
               ? Component.translatableWithFallback("ysm_testbots.msg.no_bots", "There are no bots")
               : Component.translatableWithFallback("ysm_testbots.msg.no_bot", "There is no bot named %s", new Object[]{var0}))
            .withStyle(ChatFormatting.RED);
      } else {
         String var5 = var1.trim();
         if (var5.length() >= 2 && var5.startsWith("\"") && var5.endsWith("\"")) {
            var5 = var5.substring(1, var5.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
         }

         return YsmModels.apply(var4, var5);
      }
   }

   static Component noPermission() {
      return Component.translatableWithFallback("ysm_testbots.msg.no_permission", "Controlling bots needs permission level 2 (or being the single-player host)")
         .withStyle(ChatFormatting.RED);
   }

   static void handle(ServerPlayer var0, BotNet.Action var1) {
      if (var1.op() != 0 && canControl(var0)) {
         Object var2 = switch (var1.op()) {
            case 1 -> spawn(var0.serverLevel(), var0.position(), Mth.clamp(var1.count(), 1, 200), 0.0);
            case 2 -> cleared(clear());
            case 3 -> setWalking(var1.count() != 0);
            case 4 -> setModel(var1.target(), var1.model());
            default -> Component.empty();
         };
         broadcast(var0.server, var0, (Component)var2);
      } else {
         BotNet.send(var0, state(canControl(var0), (Component)(var1.op() == 0 ? Component.empty() : noPermission()), bots(), YsmModels.selectors()));
      }
   }

   static void broadcast(MinecraftServer var0, @Nullable ServerPlayer var1, Component var2) {
      List var3 = bots();
      List var4 = YsmModels.selectors();

      for (ServerPlayer var6 : var0.getPlayerList().getPlayers()) {
         if (!(var6 instanceof BotPlayer) && BotNet.present(var6)) {
            BotNet.send(var6, state(canControl(var6), (Component)(var6 == var1 ? var2 : Component.empty()), var3, var4));
         }
      }
   }

   private static List<BotNet.Bot> bots() {
      return BOTS.values().stream().map(var0 -> new BotNet.Bot(var0.getScoreboardName(), YsmModels.describe(var0))).toList();
   }

   private static BotNet.State state(boolean var0, Component var1, List<BotNet.Bot> var2, List<String> var3) {
      return new BotNet.State(var0, walking, var2, var3, var1);
   }

   @SubscribeEvent
   public static void onLoggedIn(PlayerLoggedInEvent var0) {
      if (var0.getEntity() instanceof ServerPlayer var1 && !(var1 instanceof BotPlayer) && BotNet.present(var1)) {
         BotNet.send(var1, state(canControl(var1), Component.empty(), bots(), YsmModels.selectors()));
      }
   }

   @SubscribeEvent
   public static void onLoggedOut(PlayerLoggedOutEvent var0) {
      if (var0.getEntity() instanceof BotPlayer var1) {
         BOTS.remove(var1.getUUID(), var1);
         if (!batch) {
            broadcast(var1.server, null, Component.empty());
         }
      }
   }

   @SubscribeEvent
   public static void onServerStarting(ServerAboutToStartEvent var0) {
      BOTS.clear();
      walking = false;
   }

   @SubscribeEvent(
      priority = EventPriority.HIGH
   )
   public static void onServerStopping(ServerStoppingEvent var0) {
      clear();
      walking = false;
   }

   @SubscribeEvent
   public static void onServerStopped(ServerStoppedEvent var0) {
      BOTS.clear();
      walking = false;
   }

   @SubscribeEvent
   public static void onLevelUnload(Unload var0) {
      if (var0.getLevel() instanceof ServerLevel var1) {
         for (BotPlayer var3 : list()) {
            if (var3.serverLevel() == var1) {
               remove(var3);
            }
         }
      }
   }
}
