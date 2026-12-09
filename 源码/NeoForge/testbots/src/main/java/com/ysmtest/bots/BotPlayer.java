package com.ysmtest.bots;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;

public final class BotPlayer extends ServerPlayer {
   private final float turn;
   private boolean settled;

   BotPlayer(MinecraftServer var1, ServerLevel var2, GameProfile var3, float var4) {
      super(var1, var2, var3, net.minecraft.server.level.ClientInformation.createDefault());
      this.turn = var4;
   }

   public void tick() {
      boolean var1 = Bots.walking();
      if (!this.settled || var1) {
         if (var1) {
            this.setYRot(Mth.wrapDegrees(this.getYRot() + this.turn));
            this.zza = 1.0F;
         } else {
            this.zza = 0.0F;
         }

         this.xxa = 0.0F;
         super.tick();
         this.doTick();
         this.settled = !var1 && this.onGround();
      }
   }

   public void die(DamageSource var1) {
      super.die(var1);
      this.server.tell(new TickTask(this.server.getTickCount(), () -> Bots.remove(this)));
   }
}
