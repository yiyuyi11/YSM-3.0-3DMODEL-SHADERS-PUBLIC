package com.elfmcys.ysm.mixin.client;

import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.effect.MobEffectInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;
import net.minecraft.world.item.alchemy.PotionContents;

@Mixin(Arrow.class)
public interface ArrowEntityAccessor {
    @Invoker("getPotionContents")
    PotionContents ysm$potionContents();

}
