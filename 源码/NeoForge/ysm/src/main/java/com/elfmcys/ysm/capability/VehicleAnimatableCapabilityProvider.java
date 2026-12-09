package com.elfmcys.ysm.capability;

import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

@OnlyIn(Dist.CLIENT)
public class VehicleAnimatableCapabilityProvider {
    private VehicleAnimatableCapability instance;
    private Entity entity;

    public VehicleAnimatableCapabilityProvider(Entity entity) {
        this.entity = entity;
    }

    public VehicleAnimatableCapability initialize() {
        if (this.instance == null) {
            this.instance = new VehicleAnimatableCapability(entity);
            this.entity = null;
        }
        return instance;
    }

    public static java.util.Optional<VehicleAnimatableCapability> find(net.minecraft.world.entity.Entity entity) {
        return ClientLazyCapabilityProvider.find(entity)
            .map(ClientLazyCapability::getVehicleAnimatableCapabilityProvider)
            .map(provider -> provider.instance);
    }
}
