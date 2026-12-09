package com.elfmcys.ysm.client.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientStartup;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.client.gui.overlay.ExtraPlayerScreen;
import com.elfmcys.ysm.client.gui.overlay.LoadingStateScreen;
import com.elfmcys.ysm.client.gui.overlay.TraceOverlay;
import com.elfmcys.ysm.client.input.AnimationRouletteKey;
import com.elfmcys.ysm.client.input.DebugAnimationKey;
import com.elfmcys.ysm.client.input.ExtraAnimationKey;
import com.elfmcys.ysm.client.input.ExtraPlayerConfigKey;
import com.elfmcys.ysm.client.input.PlayerModelScreenKey;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;

import static net.neoforged.neoforge.client.gui.VanillaGuiLayers.DEBUG_OVERLAY;

@EventBusSubscriber(value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public class ClientSetupEvent {
    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }

        event.enqueueWork(() -> ClientStartup.start(ModelRuntime.system()));
        // TLM: the maid renderer factory must be in TLM's static field before TLM builds EntityMaidRenderer (the
        // entity renderer reload runs after the setup stages).
        event.enqueueWork(com.elfmcys.ysm.client.compat.tlm.TlmCompat::install);
    }

    @SubscribeEvent
    public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(PlayerModelScreenKey.PLAYER_MODEL_KEY);

        if (!YesSteveModel.isAvailable()) {
            return;
        }

        event.register(AnimationRouletteKey.ANIMATION_ROULETTE_KEY);
        event.register(AnimationRouletteKey.LOCK_ROULETTE_KEY);
        event.register(DebugAnimationKey.DEBUG_ANIMATION_KEY);
        event.register(ExtraPlayerConfigKey.EXTRA_PLAYER_RENDER_KEY);
        ExtraAnimationKey.registerKeyBinding(event);
    }

    @SubscribeEvent
    public static void onRegisterGuiOverlays(RegisterGuiLayersEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        event.registerAbove(DEBUG_OVERLAY, net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("ysm", "ysm_debug_info"), DebugAnimationScreen.getGuiOverlay());
        event.registerAbove(DEBUG_OVERLAY, net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("ysm", "ysm_extra_player"), new ExtraPlayerScreen());
        event.registerAbove(DEBUG_OVERLAY, net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("ysm", "ysm_loading_state"), new LoadingStateScreen());
        event.registerAboveAll(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("ysm", "ysm_trace"), TraceOverlay.get().getGuiOverlay());
    }

    @SubscribeEvent
    public static void onRegisterShaders(net.neoforged.neoforge.client.event.RegisterShadersEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        com.elfmcys.ysm.client.texture.GpuTextureFormats.detect();
        try {
            com.elfmcys.ysm.geckolib3.geo.ToonRenderTypes.registerShaders(event);
        } catch (java.io.IOException failure) {
            // Imported models then draw with the vanilla entity shader.
            YesSteveModel.LOGGER.error("Failed to load the toon shader", failure);
        }
    }

}
