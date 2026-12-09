package com.ysmguard.server;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.TickEvent;
import org.slf4j.Logger;

/**
 * Removes "ghost" players: a ServerPlayer some mod's respawn or dimension move left behind without a removal reason
 * (AllTheLeaks: "Cannot have null removal reason on Clone event!"). A ghost that stays in a level shares its UUID with
 * the player's live entity, so other players never get that entity (no model, no hitbox); one that stays in the player
 * list after its connection closed makes vanilla hold every new login with that UUID until it leaves, so the player
 * times out. Once a second, at the end of the server tick (no respawn or teleport is half done then):
 * <ul>
 * <li>a player in a level that is not the player list's entry for its UUID is removed from that level;</li>
 * <li>a listed player that has disconnected and is still listed on the next check is removed from the list.</li>
 * </ul>
 * Forge fake players are skipped. Every removal is logged.
 */
public final class GhostPlayers {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int PERIOD_TICKS = 20;
    private static final HashSet<UUID> DISCONNECTED_LAST_CHECK = new HashSet<>();
    private static int ticks;

    private GhostPlayers() {}

    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || ++ticks % PERIOD_TICKS != 0) {
            return;
        }
        var server = event.getServer();
        var list = server.getPlayerList();
        var listed = new HashMap<UUID, ServerPlayer>();
        for (var player : list.getPlayers()) {
            listed.put(player.getUUID(), player);
        }
        for (ServerLevel level : server.forgeGetWorldMap().values()) {
            for (var player : new ArrayList<>(level.players())) {
                if (player instanceof FakePlayer || listed.get(player.getUUID()) == player) {
                    continue;
                }
                LOG.warn("ysmguard: removing ghost player {} ({}, entity id {}) from {}: not the player list's entity",
                    player.getGameProfile().getName(), player.getUUID(), player.getId(), level.dimension().location());
                level.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
            }
        }
        var disconnected = new HashSet<UUID>();
        for (var player : new ArrayList<>(list.getPlayers())) {
            if (player instanceof FakePlayer || !player.hasDisconnected()) {
                continue;
            }
            if (DISCONNECTED_LAST_CHECK.contains(player.getUUID())) {
                LOG.warn("ysmguard: removing ghost player {} ({}) from the player list: disconnected but still listed",
                    player.getGameProfile().getName(), player.getUUID());
                list.remove(player);
            } else {
                disconnected.add(player.getUUID());
            }
        }
        DISCONNECTED_LAST_CHECK.clear();
        DISCONNECTED_LAST_CHECK.addAll(disconnected);
    }
}
