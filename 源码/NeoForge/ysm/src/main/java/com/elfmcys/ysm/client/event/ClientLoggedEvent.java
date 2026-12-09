package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.model.service.ClientModelService;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

@EventBusSubscriber(value = Dist.CLIENT)
public class ClientLoggedEvent {

    @SubscribeEvent
    public static void onPlayerLoggedIn(ClientPlayerNetworkEvent.LoggingIn event) {
        var connection = event.getConnection();
        if (!YesSteveModel.isAvailable()) {
            YesSteveModel.sendUnavailableMessage();
            return;
        }
        ClientTrace.beginWorld((ClientLevel)event.getPlayer().level());
        ClientModelService.instance().beginConnection(connection);
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(ClientPlayerNetworkEvent.LoggingOut event) {
        var connection = event.getConnection();
        var player = event.getPlayer();
        if (player != null)
            ClientTrace.endWorld((ClientLevel)player.level());
        ClientModelService.current().ifPresent(service -> service.disconnect(connection));
    }
}
