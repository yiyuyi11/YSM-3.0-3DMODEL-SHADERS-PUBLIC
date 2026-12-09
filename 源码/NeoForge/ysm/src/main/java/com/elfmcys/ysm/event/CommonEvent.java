package com.elfmcys.ysm.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.capability.AuthModelsCapability;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileAnimatableCapability;
import com.elfmcys.ysm.capability.ProjectileModelInfoCapability;
import com.elfmcys.ysm.capability.VehicleAnimatableCapability;
import com.elfmcys.ysm.capability.VehicleModelInfoCapability;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.network.NetworkHandler;
import net.neoforged.api.distmarker.Dist;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.loading.FMLEnvironment;

@EventBusSubscriber(bus = EventBusSubscriber.Bus.MOD)
public final class CommonEvent {
    @SubscribeEvent
    public static void onSetupEvent(FMLCommonSetupEvent event) {
        if (!YesSteveModel.isAvailable()) {
            event.enqueueWork(() -> ModLoader.addLoadingIssue(YesSteveModel.getUnavailableWarning()));
            return;
        }
        event.enqueueWork(() -> {
            ModelRuntime.initialize();
            
            if (FMLEnvironment.dist == Dist.DEDICATED_SERVER) {
                ModelRuntime.system().catalog().activate(RuntimeTrace.startup().context());
            }
        });
        // TLM recognizes YSM only by the mod id yes_steve_model; both sides read its flag (maid names, roaming sync).
        event.enqueueWork(com.elfmcys.ysm.client.compat.tlm.TlmCompat::markYsmInstalled);
    }

}
