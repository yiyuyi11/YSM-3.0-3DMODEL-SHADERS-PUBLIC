package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.config.ClientConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.RenderArmEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public class ReplacePlayerHandRenderEvent {
    @SubscribeEvent
    public static void onRenderHand(RenderArmEvent event) {
        if (!YesSteveModel.isAvailable() || ClientConfig.DISABLE_SELF_MODEL.get()
            || ClientConfig.DISABLE_SELF_HANDS.get() || !(event.getPlayer() instanceof LocalPlayer player)) {
            return;
        }
        PlayerAnimatableCapabilityProvider.find(player).ifPresent(cap -> render(event, player, cap));
    }

    static void render(RenderArmEvent event, LocalPlayer player, PlayerAnimatableCapability cap) {
        if (RegisterEntityRenderersEvent.getFirstPersonArmRenderer().render(player, cap, event.getArm(),
            event.getPoseStack(), event.getMultiBufferSource(), event.getPackedLight(),
            Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false))) {
            event.setCanceled(true);
        }
    }
}
