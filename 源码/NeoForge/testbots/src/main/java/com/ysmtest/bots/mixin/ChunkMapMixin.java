package com.ysmtest.bots.mixin;

import com.ysmtest.bots.BotPlayer;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({ChunkMap.class})
public abstract class ChunkMapMixin {
   @Inject(
      method = {"skipPlayer"},
      at = {@At("HEAD")},
      cancellable = true,
      remap = false
   )
   private void ysmTestbots$skipBot(ServerPlayer var1, CallbackInfoReturnable<Boolean> var2) {
      if (var1 instanceof BotPlayer) {
         var2.setReturnValue(true);
      }
   }


   @Inject(method = "markChunkPendingToSend(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/ChunkPos;)V", at = @At("HEAD"), cancellable = true)
   private void skipPending(ServerPlayer player, ChunkPos pos, CallbackInfo ci) {
       if (player instanceof BotPlayer) ci.cancel();
   }
   @Inject(method = "markChunkPendingToSend(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At("HEAD"), cancellable = true)
   private static void skipReady(ServerPlayer player, net.minecraft.world.level.chunk.LevelChunk chunk, CallbackInfo ci) {
       if (player instanceof BotPlayer) ci.cancel();
   }
}
