package com.elfmcys.ysm.capability;

import net.minecraft.core.Direction;
import net.minecraft.world.entity.projectile.Projectile;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;

@OnlyIn(Dist.CLIENT)
public class ProjectileAnimatableCapabilityProvider {
    private ProjectileAnimatableCapability instance;
    private Projectile projectile;

    public ProjectileAnimatableCapabilityProvider(Projectile projectile) {
        this.projectile = projectile;
    }

    public ProjectileAnimatableCapability initialize() {
        if (this.instance == null) {
            this.instance = new ProjectileAnimatableCapability(projectile);
            this.projectile = null;
        }
        return this.instance;
    }

    public static java.util.Optional<ProjectileAnimatableCapability> find(net.minecraft.world.entity.Entity entity) {
        return ClientLazyCapabilityProvider.find(entity)
            .map(ClientLazyCapability::getProjectileAnimatableCapabilityProvider)
            .map(provider -> provider.instance);
    }
}
