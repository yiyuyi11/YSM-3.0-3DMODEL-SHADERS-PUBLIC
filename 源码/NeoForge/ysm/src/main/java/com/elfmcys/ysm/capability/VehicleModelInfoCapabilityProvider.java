package com.elfmcys.ysm.capability;
import java.util.Optional;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import com.elfmcys.ysm.YesSteveModel;

public final class VehicleModelInfoCapabilityProvider {
    public static Optional<VehicleModelInfoCapability> find(Entity entity) {
        if (!YesSteveModel.isAvailable() || !(!(entity instanceof Player || entity instanceof Projectile) && !entity.level().isClientSide)) return Optional.empty();
        return Optional.of(entity.getData(YsmAttachments.VEHICLE_MODEL_ID));
    }
}
