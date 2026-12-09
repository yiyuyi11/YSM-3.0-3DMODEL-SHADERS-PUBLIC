package com.ysmguard.server;
import com.mojang.logging.LogUtils;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

public final class GhostPlayers {
    private static final Set<ServerPlayer> disconnected = Collections.newSetFromMap(new IdentityHashMap<>());
    public static void stopped(ServerStoppedEvent event) { disconnected.clear(); }
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        if (server.getTickCount() % 20 != 0) return;
        var list = server.getPlayerList();
        for (var level : server.getAllLevels()) {
            for (var player : List.copyOf(level.players())) {
                if (!(player instanceof FakePlayer) && list.getPlayer(player.getUUID()) != player) {
                    LogUtils.getLogger().warn("ysmguard: removing ghost player {} from {}", player.getUUID(), level.dimension().location());
                    level.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
                }
            }
        }
        Set<ServerPlayer> current = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var player : List.copyOf(list.getPlayers())) {
            if (player instanceof FakePlayer || !player.hasDisconnected()) continue;
            if (disconnected.contains(player)) {
                LogUtils.getLogger().warn("ysmguard: removing disconnected ghost player {}", player.getUUID());
                list.remove(player);
            } else current.add(player);
        }
        disconnected.clear();
        disconnected.addAll(current);
    }
}
