package com.example.examplemod;

import org.slf4j.Logger;

import com.mojang.logging.LogUtils;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

// The value here should match an entry in the META-INF/neoforge.mods.toml file
@Mod(ExampleMod.MODID)
public class ExampleMod {
    // Define mod id in a common place for everything to reference
    public static final String MODID = "examplemod";
    // Directly reference a slf4j logger
    public static final Logger LOGGER = LogUtils.getLogger();
    // Create a Deferred Register to hold Blocks which will all be registered under the "examplemod" namespace
    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MODID);
    // Create a Deferred Register to hold Items which will all be registered under the "examplemod" namespace
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MODID);
    // Create a Deferred Register to hold CreativeModeTabs which will all be registered under the "examplemod" namespace
    public static final DeferredRegister<CreativeModeTab> CREATIVE_MODE_TABS = DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MODID);

    // Creates a new Block with the id "examplemod:example_block", combining the namespace and path
    public static final DeferredBlock<Block> EXAMPLE_BLOCK = BLOCKS.registerSimpleBlock("example_block", BlockBehaviour.Properties.of().mapColor(MapColor.STONE));
    // Creates a new BlockItem with the id "examplemod:example_block", combining the namespace and path
    public static final DeferredItem<BlockItem> EXAMPLE_BLOCK_ITEM = ITEMS.registerSimpleBlockItem("example_block", EXAMPLE_BLOCK);

    // Creates a new food item with the id "examplemod:example_id", nutrition 1 and saturation 2
    public static final DeferredItem<Item> EXAMPLE_ITEM = ITEMS.registerSimpleItem("example_item", new Item.Properties().food(new FoodProperties.Builder()
            .alwaysEdible().nutrition(1).saturationModifier(2f).build()));

    // Creates a creative tab with the id "examplemod:example_tab" for the example item, that is placed after the combat tab
    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> EXAMPLE_TAB = CREATIVE_MODE_TABS.register("example_tab", () -> CreativeModeTab.builder()
            .title(Component.translatable("itemGroup.examplemod")) //The language key for the title of your CreativeModeTab
            .withTabsBefore(CreativeModeTabs.COMBAT)
            .icon(() -> EXAMPLE_ITEM.get().getDefaultInstance())
            .displayItems((parameters, output) -> {
                output.accept(EXAMPLE_ITEM.get());// Add the example item to the tab. For your own tabs, this method is preferred over the event
            }).build());

    // The constructor for the mod class is the first code that is run when your mod is loaded.
    // FML will recognize some parameter types like IEventBus or ModContainer and pass them in automatically.
    public ExampleMod(IEventBus modEventBus, ModContainer modContainer) {
        // Register the commonSetup method for modloading
        modEventBus.addListener(this::commonSetup);

        // Register the Deferred Register to the mod event bus so blocks get registered
        BLOCKS.register(modEventBus);
        // Register the Deferred Register to the mod event bus so items get registered
        ITEMS.register(modEventBus);
        // Register the Deferred Register to the mod event bus so tabs get registered
        CREATIVE_MODE_TABS.register(modEventBus);

        // Register ourselves for server and other game events we are interested in.
        // Note that this is necessary if and only if we want *this* class (ExampleMod) to respond directly to events.
        // Do not add this line if there are no @SubscribeEvent-annotated functions in this class, like onServerStarting() below.
        NeoForge.EVENT_BUS.register(this);

        // Register the item to a creative tab
        modEventBus.addListener(this::addCreative);

        // Register our mod's ModConfigSpec so that FML can create and load the config file for us
        modContainer.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        // Some common setup code
        LOGGER.info("HELLO FROM COMMON SETUP");

        if (Config.LOG_DIRT_BLOCK.getAsBoolean()) {
            LOGGER.info("DIRT BLOCK >> {}", BuiltInRegistries.BLOCK.getKey(Blocks.DIRT));
        }

        LOGGER.info("{}{}", Config.MAGIC_NUMBER_INTRODUCTION.get(), Config.MAGIC_NUMBER.getAsInt());

        Config.ITEM_STRINGS.get().forEach((item) -> LOGGER.info("ITEM >> {}", item));
    }

    // Add the example block item to the building blocks tab
    private void addCreative(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey() == CreativeModeTabs.BUILDING_BLOCKS) {
            event.accept(EXAMPLE_BLOCK_ITEM);
        }
    }

    // You can use SubscribeEvent and let the Event Bus discover methods to call
    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        // Do something when the server starts
        LOGGER.info("HELLO from server starting");
    }

    private int corpseTicks;
    private boolean deathTriggered;
    private int deathTick;
    @SubscribeEvent
    public void exerciseCorpse(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (!Boolean.getBoolean("ysm.corpseSmoke")) return;
        var server = event.getServer();
        if (server.getTickCount() > 5500) { server.halt(false); return; }
        var actor = server.getPlayerList().getPlayerByName("ProbeActor");
        var observer = server.getPlayerList().getPlayerByName("ProbeObserver");
        if (actor == null || observer == null) return;
        var source = server.createCommandSourceStack();
        if (++corpseTicks == 180) {
            for (String cmd : java.util.List.of("gamerule doMobSpawning false", "fill 115 101 100 126 106 111 minecraft:air", "fill 115 100 100 126 100 111 minecraft:stone", "tp ProbeActor 120.5 101 103.5 0 0", "tp ProbeObserver 120.5 101 106.5 180 7", "time set noon", "ysm model set ProbeActor local:pelica -")) {
                server.getCommands().performPrefixedCommand(source, cmd);
            }
            try {
                var armed = java.nio.file.Path.of("../probe-pelica-one-death.armed");
                if (java.nio.file.Files.exists(armed))
                    java.nio.file.Files.writeString(armed, "selected");
            } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
            LOGGER.info("Corpse probe selected remote pelica");
        }
        var ready = java.nio.file.Path.of("../probe-pelica-one-death.request").toAbsolutePath().normalize();
        var armed = ready.resolveSibling("probe-pelica-one-death.armed");
        if (!deathTriggered && corpseTicks > 180 && actor.isAlive() && java.nio.file.Files.exists(armed) && java.nio.file.Files.exists(ready)) {
            try {
                java.nio.file.Files.delete(armed);
                java.nio.file.Files.delete(ready);
            } catch (java.io.IOException e) { throw new IllegalStateException(e); }
            server.getCommands().performPrefixedCommand(source, "tp ProbeObserver 123.0 101 103.5 90 31");
            deathTriggered = true; deathTick=corpseTicks;
            server.getCommands().performPrefixedCommand(source, "kill ProbeActor");
            LOGGER.info("One-shot Pelica death: health={}", actor.getHealth());
        }
        if(deathTriggered){
            int elapsed=corpseTicks-deathTick;
            if(elapsed==180) server.getCommands().performPrefixedCommand(source, "tp ProbeObserver 120.5 101 106 180 31");
            if(elapsed==260) server.getCommands().performPrefixedCommand(source, "tp ProbeObserver 118.6 101 105.4 -135 31");
            if(elapsed==340) server.getCommands().performPrefixedCommand(source, "tp ProbeObserver 118.6 101 101.6 -45 31");
        }
        if (corpseTicks == 3200) server.halt(false);
    }
    @SubscribeEvent
    public void verifyDedicatedRooms(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        var server = event.getServer();
        if (Boolean.getBoolean("ysm.joinSmoke") && server.getTickCount() > 6000) {
            server.halt(false);
            return;
        }
        if (!Boolean.getBoolean("ysm.roomSmoke") || server.getTickCount() != 30) return;
        var missing = new java.util.ArrayList<String>();
        for (int i = 0; i <= 32; i++) {
            String path = i == 0 ? "hub" : "room_%02d".formatted(i);
            var id = net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("gd656conquest", path);
            if (server.getLevel(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, id)) == null) missing.add(path);
        }
        LOGGER.info("Dedicated room check: missing={}, overworld generator={}", missing, server.overworld().getChunkSource().getGenerator().getClass().getName());
        server.halt(false);
    }

    private int botTicks;
    @SubscribeEvent
    public void verifyBots(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (!Boolean.getBoolean("ysm.botSmoke")) return;
        var server = event.getServer();
        var player = server.getPlayerList().getPlayerByName("ProbeObserver");
        if (player == null) {
            if (botTicks > 0 || server.getTickCount() > 8000) server.halt(false);
            return;
        }
        var commands = server.getCommands();
        var src = server.createCommandSourceStack();
        switch (++botTicks) {
            case 60 -> {
                for (String cmd : new String[]{"time set noon","weather clear","gamerule doDaylightCycle false","fill 95 199 95 105 199 108 stone","fill 95 200 95 105 204 108 air","gamemode creative ProbeObserver","tp ProbeObserver 100.5 200 105 180 4","execute positioned 100.5 200 101 run ysmbots spawn 1 2","tp ysmbot_01 100.5 200 101 0 0","ysmbots list"})
                    commands.performPrefixedCommand(src, cmd);
            }
            case 260 -> commands.performPrefixedCommand(src, "ysmbots model ysmbot_01 local:pelica");
            case 280 -> commands.performPrefixedCommand(src, "ysmbots list");
            case 1800 -> { commands.performPrefixedCommand(src,"ysmbots clear"); server.halt(false); }
        }
    }

    private int crowdTicks;
    @SubscribeEvent
    public void crowd(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) throws Exception {
        if (!Boolean.getBoolean("ysm.crowd")) return;
        var server = event.getServer();
        var observer = server.getPlayerList().getPlayerByName("ProbeObserver");
        if (observer == null) {
            if (crowdTicks > 0 || server.getTickCount() > 24000) server.halt(false);
            return;
        }
        if (++crowdTicks == 20) {
            for(int cx=4;cx<=7;cx++) for(int cz=4;cz<=7;cz++) server.overworld().getChunk(cx,cz);

            for (String cmd : new String[]{"op ProbeObserver","gamerule doWeatherCycle false","weather clear","time set noon","gamerule doDaylightCycle false","gamerule doMobSpawning false","fill 78 199 78 122 199 124 stone","gamemode creative ProbeObserver","tp ProbeObserver 100.5 201 116 180 9"})
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),cmd);
        }
        if (crowdTicks % 20 != 0) return;
        var rows = new java.util.ArrayList<String>();
        for (var player : server.getPlayerList().getPlayers()) {
            if (!player.getScoreboardName().startsWith("ysmbot_")) continue;
            var provider = Class.forName("com.elfmcys.ysm.capability.ModelInfoCapabilityProvider");
            var cap = ((java.util.Optional<?>)provider.getMethod("find",net.minecraft.world.entity.Entity.class).invoke(null,player)).orElseThrow();
            var describe = Class.forName("com.ysmtest.bots.YsmModels").getDeclaredMethod("describe",net.minecraft.server.level.ServerPlayer.class);
            describe.setAccessible(true);
            rows.add(String.join("\t",player.getUUID().toString(),player.getScoreboardName(),String.valueOf(cap.getClass().getMethod("getModelId").invoke(cap)),String.valueOf(describe.invoke(null,player))));
        }
        java.nio.file.Files.write(java.nio.file.Path.of("crowd-models.tsv"),rows);
        if (crowdTicks > 24000) server.halt(false);
    }
}
