package com.ysmfit.fitbox;

import com.ysmfit.fitbox.net.FitNet;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.fml.ModLoadingContext;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;

import net.neoforged.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * YSM FitBox: fits each player's collision box to their YesSteveModel model per pose, and replaces hit detection on
 * them with bone-attached capsules and boxes fitted to the model's surface.
 */
@Mod(FitboxMod.MOD_ID)
public final class FitboxMod {
    public static final String MOD_ID = "ysm_fitbox";
    public static final Logger LOG = LoggerFactory.getLogger("YSM FitBox");

    public FitboxMod(net.neoforged.fml.ModContainer mod, net.neoforged.bus.api.IEventBus bus) {
        mod.registerConfig(ModConfig.Type.SERVER, FitConfig.SERVER_SPEC);
        mod.registerConfig(ModConfig.Type.CLIENT, FitConfig.CLIENT_SPEC);
        bus.addListener(FitNet::init);
        FitNet.reportHandler = FitEvents::onReport;
        NeoForge.EVENT_BUS.register(new FitEvents());
        NeoForge.EVENT_BUS.register(new FitCommand());
        if (FMLEnvironment.dist == Dist.CLIENT) {
            bus.addListener(FitboxMod::clientSetup);
        }
    }

    private static void clientSetup(FMLClientSetupEvent event) {
        com.ysmfit.fitbox.client.ClientFits.init();
    }
}
