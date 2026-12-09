package com.ysmguard;

import com.ysmguard.cache.CachePolicy;
import com.ysmguard.net.GuardNet;
import com.ysmguard.server.GuardCommands;
import com.ysmguard.server.Ownership;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * ysmguard: YSM model protection. Both sides: the encrypted YSM channel. Server: admin/owner model policy, the
 * /ysmguard commands (including the encrypted model pack export) and pack key grants. Client: encrypted YSM model
 * caches (see {@link CachePolicy}) and chunks served from the local model pack ({@link com.ysmguard.pack.PackClient}).
 */
@Mod(YsmGuard.MOD_ID)
public final class YsmGuard {
    public static final String MOD_ID = "ysmguard";

    public YsmGuard() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, GuardConfig.SPEC);
        GuardNet.register();
        MinecraftForge.EVENT_BUS.addListener(GuardCommands::register);
        MinecraftForge.EVENT_BUS.addListener(Ownership::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(Ownership::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(com.ysmguard.server.GhostPlayers::onServerTick);
        // The local cache root before YSM opens it (including the dead pre-storage-module layout); YSM's global cache
        // root is purged when YSM first opens it (CacheDirectoryGuardMixin).
        if (FMLEnvironment.dist == Dist.CLIENT)
            CachePolicy.purge(FMLPaths.GAMEDIR.get().resolve("ysm").resolve("cache"), true);
    }
}
