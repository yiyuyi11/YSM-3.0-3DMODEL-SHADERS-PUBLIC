package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.command.ClientRootCommand;
import com.elfmcys.ysm.client.command.ResourceDebugCommand;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public final class ClientCommandHandler {
    private ClientCommandHandler() {}

    @SubscribeEvent
    public static void register(RegisterClientCommandsEvent event) {
        ResourceDebugCommand.register(event.getDispatcher());
        if (YesSteveModel.isAvailable()) {
            ClientRootCommand.register(event.getDispatcher());
        }
    }
}
