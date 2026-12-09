package com.slowwalk;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;

@Mod(value = "slowwalk", dist = Dist.CLIENT)
public final class SlowWalk {
    public SlowWalk(IEventBus bus, ModContainer container) {
        container.registerConfig(ModConfig.Type.CLIENT, SlowWalkConfig.SPEC);
        SlowWalkClient.init(bus);
    }
}
