package com.elfmcys.ysm.capability;

import java.util.Optional;
import net.minecraft.world.entity.Entity;
import net.minecraft.client.player.AbstractClientPlayer;
import com.elfmcys.ysm.YesSteveModel;
import net.minecraft.world.entity.player.Player;

public final class PlayerAnimatableCapabilityProvider {
    public static Optional<PlayerAnimatableCapability> find(Entity entity) {
        if (!YesSteveModel.isAvailable() || !(entity instanceof AbstractClientPlayer)) return Optional.empty();
        return Optional.of(entity.getData(ClientLazyCapabilityProvider.PLAYER));
    }

    /** Retires the player's capability when it exists; never creates one just to retire it. */
    public static void retireExisting(Player player) {
        if (player instanceof AbstractClientPlayer && player.hasData(ClientLazyCapabilityProvider.PLAYER))
            player.getData(ClientLazyCapabilityProvider.PLAYER).retire();
    }
}
