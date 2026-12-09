package com.ysmguard;

import com.ysmguard.cache.CachePolicy;
import com.ysmguard.net.GuardNet;
import com.ysmguard.server.GuardCommands;
import com.ysmguard.server.Ownership;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.fml.ModLoadingContext;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;

/**
 * ysmguard: YSM model protection. Both sides: the encrypted YSM channel. Server: admin/owner model policy, the
 * /ysmguard commands (including the encrypted model pack export) and pack key grants. Client: encrypted YSM model
 * caches (see {@link CachePolicy}) and chunks served from the local model pack ({@link com.ysmguard.pack.PackClient}).
 */
@Mod(YsmGuard.MOD_ID)
public final class YsmGuard {
    public static final String MOD_ID = "ysmguard";

    public YsmGuard(net.neoforged.bus.api.IEventBus bus, net.neoforged.fml.ModContainer mod) {
        mod.registerConfig(ModConfig.Type.SERVER, GuardConfig.SPEC);
        bus.addListener(GuardNet::register);
        NeoForge.EVENT_BUS.addListener(GuardCommands::register);
        NeoForge.EVENT_BUS.addListener(Ownership::onServerTick);
        NeoForge.EVENT_BUS.addListener(com.ysmguard.server.GhostPlayers::tick);
        NeoForge.EVENT_BUS.addListener(com.ysmguard.server.GhostPlayers::stopped);
        NeoForge.EVENT_BUS.addListener(Ownership::onServerStarted);
        // The local cache root before YSM opens it (including the dead pre-storage-module layout); YSM's global cache
        // root is purged when YSM first opens it (CacheDirectoryGuardMixin).
        if (FMLEnvironment.dist == Dist.CLIENT)
            CachePolicy.purge(FMLPaths.GAMEDIR.get().resolve("ysm").resolve("cache"), true);
    }
}
