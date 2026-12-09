package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.client.texture.CustomTextureManager;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.config.ClientConfig;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public class ClientTickEvent {
    private static int tickCount;
    private static int refreshRate = 60;

    @SubscribeEvent
    public static void onClientTick(net.neoforged.neoforge.client.event.ClientTickEvent.Pre event) {
        if (!YesSteveModel.isAvailable()) {
            RegisterEntityRenderersEvent.releaseFirstPersonArm();
            return;
        }
        tickCount++;
        DebugAnimationScreen.retireInvalidTarget();
        CustomTextureManager.tick();
        ClientModelService.current().ifPresent(ClientModelService::tick);
        refreshRate = Minecraft.getInstance().getWindow().getRefreshRate();

        var player = Minecraft.getInstance().player;
        if (player == null || ClientConfig.DISABLE_SELF_MODEL.get() || ClientConfig.DISABLE_SELF_HANDS.get()) {
            RegisterEntityRenderersEvent.releaseFirstPersonArm();
            return;
        }
        var capability = PlayerAnimatableCapabilityProvider.find(player).orElse(null);
        if (capability == null) {
            RegisterEntityRenderersEvent.releaseFirstPersonArm();
        } else {
            RegisterEntityRenderersEvent.alignFirstPersonArm(capability);
        }
    }

    public static int getTickCount() {
        return tickCount;
    }

    public static int getRefreshRate() {
        return refreshRate;
    }
}
