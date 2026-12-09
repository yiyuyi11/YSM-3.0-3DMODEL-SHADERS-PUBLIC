package com.ysmtest.bots.mixin;

import com.ysmtest.bots.BotPlayer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({PlayerList.class})
public abstract class PlayerListMixin {
   @Inject(
      method = {"save"},
      at = {@At("HEAD")},
      cancellable = true,
      remap = false
   )
   private void ysmTestbots$neverSaveBots(ServerPlayer var1, CallbackInfo var2) {
      if (var1 instanceof BotPlayer) {
         var2.cancel();
      }
   }
}
