package com.elfmcys.ysm.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.neoforge.event.entity.living.LivingEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(modid = YesSteveModel.MOD_ID)
public class LivingShieldBlockEvent {
    public static final String COOLDOWN = "ysm$shield_block_cooldown";

    // NeoForge fires this on every hurt (Forge's ShieldBlockEvent only on a block): only an actual block counts.
    @SubscribeEvent
    public static void onShieldBlockEvent(net.neoforged.neoforge.event.entity.living.LivingShieldBlockEvent event) {
        if (!event.getBlocked() || event.isCanceled()) {
            return;
        }
        LivingEntity entity = event.getEntity();
        entity.getPersistentData().putInt(COOLDOWN, 5);
    }

    @SubscribeEvent
    public static void onLivingTick(EntityTickEvent.Post event) {
        if (!(event.getEntity() instanceof LivingEntity entity)) return;
        if (entity.getPersistentData().contains(COOLDOWN)) {
            int cooldown = entity.getPersistentData().getInt(COOLDOWN);
            if (cooldown > 0) {
                entity.getPersistentData().putInt(COOLDOWN, cooldown - 1);
            } else {
                entity.getPersistentData().remove(COOLDOWN);
            }
        }
    }

    public static boolean inShieldBlockCooldown(LivingEntity entity) {
        return entity.getPersistentData().contains(COOLDOWN);
    }
}
