package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.event.EntityLoadEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 1.21: addEntity(Entity) returns early when EntityJoinLevelEvent is cancelled, then calls onAddedToLevel. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "addEntity(Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;onAddedToLevel()V", shift = At.Shift.AFTER, remap = false))
    private void ysm$joined(Entity entity, CallbackInfo ci) {
        EntityLoadEvent.joined((ClientLevel)(Object)this, entity);
    }

    @Inject(method = "addEntity(Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "RETURN", ordinal = 0))
    private void ysm$joinCancelled(Entity entity, CallbackInfo ci) {
        EntityLoadEvent.joinCancelled((ClientLevel)(Object)this, entity.getId());
    }
}
