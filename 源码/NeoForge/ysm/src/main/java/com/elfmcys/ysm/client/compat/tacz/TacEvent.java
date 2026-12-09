package com.elfmcys.ysm.client.compat.tacz;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.tacz.guns.api.event.common.GunDrawEvent;
import com.tacz.guns.api.event.common.GunFireEvent;
import com.tacz.guns.api.event.common.GunMeleeEvent;
import com.tacz.guns.api.event.common.GunReloadEvent;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.bus.api.SubscribeEvent;

public class TacEvent {
    @SubscribeEvent
    public void onGunShoot(GunFireEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        LivingEntity shooter = event.getShooter();
        PlayerAnimatableCapabilityProvider.find(shooter).ifPresent(cap -> {
            cap.waitForAsyncUpdate();
            cap.setTacGunAnimationNeedReload(true);
        });
    }

    @SubscribeEvent
    public void onGunShoot(GunMeleeEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        LivingEntity shooter = event.getShooter();
        PlayerAnimatableCapabilityProvider.find(shooter).ifPresent(cap -> {
            cap.waitForAsyncUpdate();
            cap.setTacGunAnimationNeedReload(true);
        });
    }

    @SubscribeEvent
    public void onGunShoot(GunReloadEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        LivingEntity shooter = event.getEntity();
        PlayerAnimatableCapabilityProvider.find(shooter).ifPresent(cap -> {
            cap.waitForAsyncUpdate();
            cap.setTacGunAnimationNeedReload(true);
        });
    }

    /** A draw starts the model's draw clip over (TacCompatInner); a model without one plays as before. */
    @SubscribeEvent
    public void onGunDraw(GunDrawEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        LivingEntity entity = event.getEntity();
        PlayerAnimatableCapabilityProvider.find(entity).ifPresent(cap -> {
            cap.waitForAsyncUpdate();
            cap.setTacGunDrawStarted(true);
        });
    }
}
