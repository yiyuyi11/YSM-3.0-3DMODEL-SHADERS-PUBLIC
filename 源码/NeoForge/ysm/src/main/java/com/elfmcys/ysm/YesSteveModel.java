package com.elfmcys.ysm;

import com.elfmcys.ysm.api.internal.event.ExtensionEventHandlerLoader;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.init.ModSounds;
import com.elfmcys.ysm.util.NativeLibUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModLoadingContext;
import net.neoforged.fml.ModLoadingIssue;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;

import net.neoforged.fml.loading.FMLEnvironment;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;

@Mod(YesSteveModel.MOD_ID)
@SuppressWarnings("removal")
public class YesSteveModel {
    public static final String MOD_ID = "ysm";
    public static ModContainer MOD;
    public static final Logger LOGGER = LogManager.getLogger(MOD_ID);
    private static IEventBus EVENT_BUS;

    public YesSteveModel(IEventBus bus, ModContainer container) throws IOException {
        MOD = container;
        EVENT_BUS = bus;
        if (FMLEnvironment.dist == Dist.CLIENT) com.elfmcys.ysm.capability.ClientLazyCapabilityProvider.register();
        com.elfmcys.ysm.capability.YsmAttachments.TYPES.register(bus);
        NativeLibUtil.load();
        // Platform detection must finish before platform-dependent defaults are registered.
        initConfig();
        com.elfmcys.ysm.command.CommandArguments.TYPES.register(EVENT_BUS);
        if (!NativeLibUtil.isAvailable()) {
            LOGGER.error(getUnavailableMessageString());
            return;
        }
        // As on 1.20.1 (NetworkHandler.init in common setup): without natives the channel stays unregistered, so no
        // server streams frames that only the native codec can read.
        bus.addListener(com.elfmcys.ysm.network.NetworkHandler::registerPayloads);
        // The TLM maid's client attachment registers before the registry events, and only with touhou_little_maid in
        // the mod file list: without TLM nothing loads TlmBootstrap.
        if (FMLEnvironment.dist == Dist.CLIENT && com.elfmcys.ysm.client.compat.tlm.TlmCompat.isModPresent())
            com.elfmcys.ysm.client.compat.tlm.TlmCompat.registerAttachments(bus);

        ExtensionEventHandlerLoader.attach(EVENT_BUS);
    }

    public static void registerEventHandler(Object handler) {
        EVENT_BUS.register(handler);
    }

    private static void initConfig() {
        MOD.registerConfig(ModConfig.Type.CLIENT, ClientConfig.init());
        MOD.registerConfig(ModConfig.Type.SERVER, ServerConfig.init());
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ModSounds.SOUNDS.register(EVENT_BUS);
        }
    }

    public static boolean postEvent(Event event) {
        EVENT_BUS.post(event);
        return event instanceof net.neoforged.bus.api.ICancellableEvent cancellable && cancellable.isCanceled();
    }

    public static boolean isAvailable() {
        return NativeLibUtil.isAvailable();
    }

    public static boolean isMobilePlatform() {
        return NativeLibUtil.isMobilePlatform();
    }

    @OnlyIn(Dist.CLIENT)
    public static void sendUnavailableMessage() {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            player.sendSystemMessage(getUnavailableMessage());
        }
    }

    public static ModLoadingIssue getUnavailableWarning() {
        return NativeLibUtil.getUnavailableWarning();
    }

    public static Component getUnavailableMessage() {
        return NativeLibUtil.getUnsupportedMsg();
    }

    public static String getUnavailableMessageString() {
        return NativeLibUtil.getUnsupportedMsgStr();
    }
}
