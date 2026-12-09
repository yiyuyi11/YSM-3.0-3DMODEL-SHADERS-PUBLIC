package com.elfmcys.ysm.client.preload;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.model.catalog.ConversionAdmission;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;

/**
 * Pauses new model conversions ({@link ConversionAdmission#pause}) while a world loads: from the moment the integrated
 * server starts (or the client connects to a server) through the level-loading screens, until {@link #SETTLE_TICKS}
 * client ticks in the world. Starting a world already takes the most memory the game needs at once; conversions
 * already running go on, the rest wait for it. The preload screen ({@link ModelPreloadSession}) opens after the world
 * loaded and does not wait for this pause.
 */
@EventBusSubscriber(value = Dist.CLIENT)
public final class WorldLoadPause {
    /** Client ticks in the world after loading before conversions and preloads start again. */
    static final int SETTLE_TICKS = 60;

    /** The integrated server is between its start and started (or stopped) events; set on the server thread. */
    private static volatile boolean serverStarting;
    /** Ticks left of the pause once in the world; client thread. */
    private static int settleTicks;

    private WorldLoadPause() {}

    @SubscribeEvent
    public static void onServerAboutToStart(ServerAboutToStartEvent event) {
        // The client thread does not tick until the level-loading screen; pause at once.
        serverStarting = true;
        ConversionAdmission.shared().pause(true);
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        serverStarting = false;
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        serverStarting = false;
    }

    /** Client thread, every client tick (ClientModelService.tick). */
    public static void tick() {
        var minecraft = Minecraft.getInstance();
        var server = minecraft.getSingleplayerServer();
        if (server == null) {
            serverStarting = false;
        }
        var screen = minecraft.screen;
        var loading = serverStarting || server != null && !server.isReady() || screen instanceof LevelLoadingScreen
            || screen instanceof ReceivingLevelScreen || screen instanceof ConnectScreen;
        ConversionAdmission.shared().pause(step(loading, minecraft.level != null && minecraft.player != null));
    }

    /** One client tick: whether new work stays paused. */
    static boolean step(boolean loading, boolean inWorld) {
        if (loading) {
            settleTicks = SETTLE_TICKS;
        } else if (!inWorld) {
            settleTicks = 0;
        } else if (settleTicks > 0) {
            settleTicks--;
        }
        return loading || settleTicks > 0;
    }
}
