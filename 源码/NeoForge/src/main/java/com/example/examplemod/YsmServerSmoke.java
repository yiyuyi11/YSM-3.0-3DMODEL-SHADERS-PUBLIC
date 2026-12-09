package com.example.examplemod;

import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder("examplemod")
@PrefixGameTestTemplate(false)
public final class YsmServerSmoke {
    @GameTest(template = "empty")
    public static void loadedWithNativeRuntime(GameTestHelper test) throws ReflectiveOperationException {
        var ysm = Class.forName("com.elfmcys.ysm.YesSteveModel");
        test.assertTrue(Boolean.TRUE.equals(ysm.getMethod("isAvailable").invoke(null)), "YSM native runtime unavailable");
        var commands = test.getLevel().getServer().getCommands().getDispatcher().getRoot();
        test.assertTrue(commands.getChild("ysm") != null, "YSM commands did not register");
        test.succeed();
    }

    @GameTest(template = "empty")
    public static void roomsAreAvailable(GameTestHelper test) throws ReflectiveOperationException {
        var server = test.getLevel().getServer();
        for (int room = 0; room <= 32; room++) {
            String path = room == 0 ? "hub" : "room_%02d".formatted(room);
            var id = net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("gd656conquest", path);
            var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, id);
            test.assertTrue(server.getResourceManager().getResource(id.withPath("dimension/" + path + ".json")).isPresent(), "Missing room definition " + path);
        }
        var rooms = Class.forName("org.mods.gd656conquest.server.room.entry.RoomCoreRuntimeManager");
        var manager = rooms.getMethod("of", net.minecraft.server.MinecraftServer.class).invoke(null, server);
        test.assertTrue(Boolean.TRUE.equals(rooms.getMethod("isInitialized").invoke(manager)), "Room service did not initialize");
        test.assertTrue(server.getCommands().getDispatcher().getRoot().getChild("ysmguard") != null, "Missing encrypted pack command");
        test.succeed();
    }

    @GameTest(template = "empty")
    public static void fourthLoadoutSlot(GameTestHelper test) throws ReflectiveOperationException {
        var dataType = Class.forName("org.mods.gd656conquest.server.data.equipment.EquipmentDataModel");
        var entryType = Class.forName(dataType.getName() + "$EquipmentEntry");
        var slotType = Class.forName("org.mods.gd656conquest.server.loadout.domain.CustomLoadoutSlot");
        var service = Class.forName("org.mods.gd656conquest.server.loadout.application.CustomLoadoutService");
        var data = dataType.getConstructor().newInstance();
        var entry = entryType.getConstructor().newInstance();
        entryType.getMethod("setId", String.class).invoke(entry, "slot_probe");
        entryType.getMethod("setSlot", int.class).invoke(entry, 4);
        entryType.getMethod("setItemSnbt", String.class).invoke(entry, "{id:'superbwarfare:example'}");
        dataType.getMethod("setEquipmentById", java.util.Map.class).invoke(data, java.util.Map.of("slot_probe", entry));
        var list = service.getMethod("listEntriesBySlot", dataType, slotType);
        var gadget = slotType.getField("GADGET_1").get(null);
        var primary = slotType.getField("PRIMARY_WEAPON").get(null);
        test.assertTrue(((java.util.List<?>)list.invoke(null, data, gadget)).contains(entry), "Missing slot-four candidate");
        test.assertTrue(((java.util.List<?>)list.invoke(null, data, primary)).isEmpty(), "Slot-four entry leaked into primary list");
        test.succeed();
    }
}
