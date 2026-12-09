package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.ClientTrace;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public class LocalPlayerRespawnEvent {
    @SubscribeEvent
    public static void onFire(ClientPlayerNetworkEvent.Clone event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        ClientTrace.beginWorld((ClientLevel)event.getNewPlayer().level());
        PlayerAnimatableCapabilityProvider.find(event.getOldPlayer()).ifPresent(previous -> {
            previous.waitForAsyncUpdate();
            PlayerAnimatableCapabilityProvider.find(event.getNewPlayer())
                .ifPresent(next -> next.setDisabled(previous.isDisabled()));
        });
    }
}
