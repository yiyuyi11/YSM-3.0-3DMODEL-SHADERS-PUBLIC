package com.ysmtest.bots.mixin;

import com.ysmtest.bots.BotPlayer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(
   targets = {"net.minecraft.server.level.ChunkMap$TrackedEntity"}
)
public abstract class TrackedEntityMixin {
   @Inject(
      method = {"updatePlayer"},
      at = {@At("HEAD")},
      cancellable = true,
      remap = false
   )
   private void ysmTestbots$botsWatchNothing(ServerPlayer var1, CallbackInfo var2) {
      if (var1 instanceof BotPlayer) {
         var2.cancel();
      }
   }
}
