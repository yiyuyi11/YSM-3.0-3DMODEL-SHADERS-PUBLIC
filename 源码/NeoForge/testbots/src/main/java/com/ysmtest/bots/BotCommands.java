package com.ysmtest.bots;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

final class BotCommands {
   private static final SuggestionProvider<CommandSourceStack> BOT_NAMES = (var0, var1) -> SharedSuggestionProvider.suggest(
         Stream.concat(Stream.of("all"), Bots.list().stream().map(Player::getScoreboardName)), var1
      );
   private static final SuggestionProvider<CommandSourceStack> MODELS = (var0, var1) -> SharedSuggestionProvider.suggest(
         Stream.concat(Stream.of("random"), YsmModels.selectors().stream()), var1
      );

   private BotCommands() {
   }

   static void register(RegisterCommandsEvent var0) {
      LiteralArgumentBuilder var1 = (LiteralArgumentBuilder)Commands.literal("ysmbots").requires(Bots::canControl);
      var1.then(
         Commands.literal("spawn")
            .then(
               ((RequiredArgumentBuilder)Commands.argument("count", IntegerArgumentType.integer(1, 200)).executes(var0x -> spawn(var0x, 0.0)))
                  .then(
                     Commands.argument("radius", DoubleArgumentType.doubleArg(1.0, 64.0))
                        .executes(var0x -> spawn(var0x, DoubleArgumentType.getDouble(var0x, "radius")))
                  )
            )
      );
      var1.then(Commands.literal("clear").executes(var0x -> reply(var0x, Bots.cleared(Bots.clear()))));
      var1.then(Commands.literal("list").executes(BotCommands::list));
      var1.then(
         ((LiteralArgumentBuilder)Commands.literal("move").then(Commands.literal("on").executes(var0x -> reply(var0x, Bots.setWalking(true)))))
            .then(Commands.literal("off").executes(var0x -> reply(var0x, Bots.setWalking(false))))
      );
      var1.then(
         Commands.literal("model")
            .then(
               Commands.argument("bot", StringArgumentType.word())
                  .suggests(BOT_NAMES)
                  .then(
                     Commands.argument("model", StringArgumentType.greedyString())
                        .suggests(MODELS)
                        .executes(
                           var0x -> reply(var0x, Bots.setModel(StringArgumentType.getString(var0x, "bot"), StringArgumentType.getString(var0x, "model")))
                        )
                  )
            )
      );
      var0.getDispatcher().register(var1);
   }

   private static int spawn(CommandContext<CommandSourceStack> var0, double var1) {
      CommandSourceStack var3 = (CommandSourceStack)var0.getSource();
      return reply(var0, Bots.spawn(var3.getLevel(), var3.getPosition(), IntegerArgumentType.getInteger(var0, "count"), var1));
   }

   private static int reply(CommandContext<CommandSourceStack> var0, Component var1) {
      CommandSourceStack var2 = (CommandSourceStack)var0.getSource();
      var2.sendSuccess(() -> var1, true);
      Bots.broadcast(var2.getServer(), null, Component.empty());
      return 1;
   }

   private static int list(CommandContext<CommandSourceStack> var0) {
      CommandSourceStack var1 = (CommandSourceStack)var0.getSource();
      List<BotPlayer> var2 = Bots.list();
      var1.sendSuccess(
         () -> Component.translatableWithFallback("ysm_testbots.msg.list", "%s bot(s); walking: %s", new Object[]{var2.size(), Bots.walking() ? "on" : "off"}), false
      );

      for (BotPlayer var4 : var2) {
         String var5 = String.format(
            Locale.ROOT,
            "%s  %s  %s %.1f %.1f %.1f",
            var4.getScoreboardName(),
            YsmModels.describe(var4),
            var4.level().dimension().location(),
            var4.getX(),
            var4.getY(),
            var4.getZ()
         );
         var1.sendSuccess(() -> Component.literal(var5), false);
      }

      return var2.size();
   }
}
