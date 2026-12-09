package com.elfmcys.ysm.capability;

import java.util.Optional;
import java.util.function.Supplier;
import com.elfmcys.ysm.YesSteveModel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.player.Player;
import net.minecraft.client.player.AbstractClientPlayer;
import net.neoforged.neoforge.attachment.AttachmentType;

public final class ClientLazyCapabilityProvider {
    static final Supplier<AttachmentType<PlayerAnimatableCapability>> PLAYER =
        YsmAttachments.TYPES.register("animatable", () -> AttachmentType.builder(holder ->
            new PlayerAnimatableCapability((AbstractClientPlayer) holder)).build());
    private static final Supplier<AttachmentType<ClientLazyCapability>> OTHER =
        YsmAttachments.TYPES.register("client_lazy", () -> AttachmentType.builder(holder -> {
            Entity entity = (Entity) holder;
            return new ClientLazyCapability(new VehicleAnimatableCapabilityProvider(entity),
                entity instanceof Projectile p ? new ProjectileAnimatableCapabilityProvider(p) : null);
        }).build());
    public static void register() { /* Static initialization registers the two attachment factories. */ }
    public static Optional<ClientLazyCapability> find(Entity entity) {
        if (!YesSteveModel.isAvailable() || !entity.level().isClientSide || entity instanceof Player)
            return Optional.empty();
        return Optional.of(entity.getData(OTHER));
    }
}
