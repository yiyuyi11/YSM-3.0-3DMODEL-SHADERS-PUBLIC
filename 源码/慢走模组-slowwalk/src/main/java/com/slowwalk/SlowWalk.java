package com.slowwalk;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;

/** Slow walk: a client-only key that scales the walking input so YSM's walk animations get to play. */
@Mod(SlowWalk.MOD_ID)
public final class SlowWalk {
    public static final String MOD_ID = "slowwalk";

    public SlowWalk() {
        ModLoadingContext context = ModLoadingContext.get();
        // Client-only: never flagged in the server list, whatever the server runs. Same as displayTest =
        // "IGNORE_ALL_VERSION" in mods.toml, for Forge 47 builds that predate that key.
        context.registerExtensionPoint(IExtensionPoint.DisplayTest.class,
            () -> new IExtensionPoint.DisplayTest(() -> "", (remoteVersion, fromServer) -> true));
        if (FMLEnvironment.dist == Dist.CLIENT) {
            context.registerConfig(ModConfig.Type.CLIENT, SlowWalkConfig.SPEC);
            SlowWalkClient.init(FMLJavaModLoadingContext.get().getModEventBus());
        }
    }
}
