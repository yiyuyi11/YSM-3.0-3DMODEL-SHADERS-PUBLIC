package com.example.examplemod;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

// This class will not load on dedicated servers. Accessing client side code from here is safe.
@Mod(value = ExampleMod.MODID, dist = Dist.CLIENT)
// You can use EventBusSubscriber to automatically register all static methods in the class annotated with @SubscribeEvent
@EventBusSubscriber(modid = ExampleMod.MODID, value = Dist.CLIENT)
public class ExampleModClient {
    private static boolean deathArmed;
    private static int afterDeath;
    public ExampleModClient(ModContainer container) {
        // Allows NeoForge to create a config screen for this mod's configs.
        // The config screen is accessed by going to the Mods screen > clicking on your mod > clicking on config.
        // Do not forget to add translations for your config options to the en_us.json file.
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }

    @SubscribeEvent
    static void onClientSetup(FMLClientSetupEvent event) {
        // Some client setup code
        ExampleMod.LOGGER.info("HELLO FROM CLIENT SETUP");
        ExampleMod.LOGGER.info("MINECRAFT NAME >> {}", Minecraft.getInstance().getUser().getName());
    }

    private static int captureDelay = -1;
    private static boolean standingCaptured;
    private static boolean initialRespawn;
    @SubscribeEvent
    static void marker(net.neoforged.neoforge.client.event.ClientChatReceivedEvent.System event) {
        if (Boolean.getBoolean("ysm.corpseSmoke") && event.getMessage().getString().equals("ysm-test-capture-corpse")) captureDelay = 126;
    }
    private static int joinedTicks;
    private static boolean connectStarted;
    @SubscribeEvent
    static void checkJoin(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        if (!Boolean.getBoolean("ysm.joinSmoke")) return;
        var client = Minecraft.getInstance();
        if (!connectStarted && client.getOverlay() == null && client.screen != null && (client.screen instanceof net.minecraft.client.gui.screens.TitleScreen || client.screen.getClass().getSimpleName().equals("BattlefieldLobbyScreen"))) {
            connectStarted = true;
            String address = Boolean.getBoolean("ysm.bench2") ? "127.0.0.1:25989" : (Boolean.getBoolean("ysm.botSmoke") || Boolean.getBoolean("ysm.crowd")) ? "127.0.0.1:25987" : Boolean.getBoolean("ysm.corpseSmoke") ? "127.0.0.1:25985" : "127.0.0.1:25981";
            net.minecraft.client.gui.screens.ConnectScreen.startConnecting(client.screen, client,
                net.minecraft.client.multiplayer.resolver.ServerAddress.parseString(address),
                new net.minecraft.client.multiplayer.ServerData("Port verification", address, net.minecraft.client.multiplayer.ServerData.Type.OTHER), false, null);
        }
        if (client.player == null || client.level == null || client.getConnection() == null) {
            if (joinedTicks > 100 && Boolean.getBoolean("ysm.corpseSmoke") && client.screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen) client.stop();
            return;
        }

        if (Boolean.getBoolean("ysm.crowd")) { CrowdProbe.tick(client); return; }
        if (Boolean.getBoolean("ysm.botSmoke")) {
            if (++joinedTicks % 20 != 0) return;
            for (var bot : client.level.players()) {
                if (!bot.getScoreboardName().equals("ysmbot_01")) continue;
                try {
                    var type = Class.forName("com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider");
                    var cap = ((java.util.Optional<?>)type.getMethod("find", net.minecraft.world.entity.Entity.class).invoke(null, bot)).orElse(null);
                    if (cap == null) continue;
                    var target = cap.getClass().getMethod("getModelRenderTarget").invoke(cap);
                    if (target == null) continue;
                    var id = String.valueOf(target.getClass().getMethod("modelHash").invoke(target));
                    boolean ready = (Boolean)cap.getClass().getMethod("isPresentationAllowed").invoke(cap)
                        && cap.getClass().getMethod("getModelState").invoke(cap) != null
                        && cap.getClass().getMethod("getTextureLocation").invoke(cap) != null;
                    ExampleMod.LOGGER.info("Observed bot uuid={} model={} presentation={} distance={}",bot.getUUID(),id,ready,client.player.distanceTo(bot));
                    if (ready && id.contains("2d1224033cebbfb406b72449374f0cab8506fee1d87837050c1e3b94dd541619")) {
                        if (standingCaptured) { client.stop(); return; }
                        client.setScreen(null);
                        client.options.hideGui = true;
                        if (++afterDeath >= 2) {
                            net.minecraft.client.Screenshot.grab(client.gameDirectory,client.getMainRenderTarget(),msg -> ExampleMod.LOGGER.info("Testbot screenshot {}",msg.getString()));
                            standingCaptured = true;
                        }
                    }
                } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
            }
            return;
        }
        if (Boolean.getBoolean("ysm.corpseSmoke") && client.player.getScoreboardName().equals("ProbeObserver") && !standingCaptured && joinedTicks % 10 == 0) {
            var armed = client.gameDirectory.toPath().toAbsolutePath().normalize().resolveSibling("probe-pelica-one-death.armed");
            try {
                if (java.nio.file.Files.exists(armed) && !"selected".equals(java.nio.file.Files.readString(armed))) { ++joinedTicks; return; }
            } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
            for (var other : client.level.players()) {
                if (!other.getScoreboardName().equals("ProbeActor") || !other.isAlive() || client.player.distanceToSqr(other) > 64) continue;
                try {
                    var type = Class.forName("com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider");
                    var cap = ((java.util.Optional<?>)type.getMethod("find", net.minecraft.world.entity.Entity.class).invoke(null, other)).orElse(null);
                    if (cap == null) continue;
                    var target = cap.getClass().getMethod("getModelRenderTarget").invoke(cap);
                    if (target == null) continue;
                    var id = String.valueOf(target.getClass().getMethod("modelHash").invoke(target));
                    if (!id.contains("2d1224033cebbfb406b72449374f0cab8506fee1d87837050c1e3b94dd541619")) continue;
                    if (!(Boolean)cap.getClass().getMethod("isPresentationAllowed").invoke(cap)) continue;
                    if (cap.getClass().getMethod("getModelState").invoke(cap) == null) continue;
                    if (cap.getClass().getMethod("getTextureLocation").invoke(cap) == null) continue;
                    standingCaptured = true;
                    client.options.hideGui = true;
                    captureDelay = 20;
                    ExampleMod.LOGGER.info("Live remote actor bound to pelica {}, distance {} blocks", id, client.player.distanceTo(other));
                } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
            }
        }
        if (captureDelay > 0 && --captureDelay == 0) {
            net.minecraft.client.Screenshot.grab(client.gameDirectory, client.getMainRenderTarget(), msg -> ExampleMod.LOGGER.info("Live preview screenshot {}", msg.getString()));
        }
        if (standingCaptured && client.player.getScoreboardName().equals("ProbeObserver")) {
            var armed = client.gameDirectory.toPath().toAbsolutePath().normalize().resolveSibling("probe-pelica-one-death.armed");
            if (captureDelay == 0 && java.nio.file.Files.exists(armed)) {
                try { java.nio.file.Files.writeString(armed.resolveSibling("probe-pelica-one-death.request"), "ready"); }
                catch (java.io.IOException e) { throw new IllegalStateException(e); }
                deathArmed = true;
            }
            if (deathArmed && !java.nio.file.Files.exists(armed)) {
                if (client.screen instanceof net.minecraft.client.gui.screens.inventory.InventoryScreen || client.screen instanceof net.minecraft.client.gui.screens.PauseScreen)
                    client.setScreen(null);
                int tick = ++afterDeath;
                if (tick == 20 || tick == 65 || tick == 110 || tick == 160 || tick == 220 || tick == 300 || tick == 380) {
                    net.minecraft.client.Screenshot.grab(client.gameDirectory, client.getMainRenderTarget(),
                        msg -> ExampleMod.LOGGER.info("After death tick {} screenshot {}", tick, msg.getString()));
                }
            }
        }
        if (Boolean.getBoolean("ysm.corpseSmoke") && !initialRespawn && client.player.isDeadOrDying() && joinedTicks < 100) {
            initialRespawn = true;
            client.player.respawn();
        }
        if (Boolean.getBoolean("ysm.corpseSmoke") && joinedTicks >= 5200) { client.stop(); return; }
        if (++joinedTicks == 100) {
            ExampleMod.LOGGER.info("YSM full-port joined world {}, player={}, entities={}", client.level.dimension().location(), client.player.getUUID(), client.level.getEntityCount());
            if (!Boolean.getBoolean("ysm.corpseSmoke")) client.stop();
        }
    }
}
