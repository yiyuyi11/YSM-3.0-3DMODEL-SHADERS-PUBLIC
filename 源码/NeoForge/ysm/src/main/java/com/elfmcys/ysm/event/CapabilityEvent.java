package com.elfmcys.ysm.event;

import net.neoforged.fml.common.EventBusSubscriber;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.AuthModelsCapability;
import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.ClientLazyCapabilityProvider;
import com.elfmcys.ysm.capability.EntityModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleModelInfoCapabilityProvider;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.forge.PlayerStateHandler;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;

import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.neoforged.api.distmarker.Dist;
import java.util.Optional;


import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;

@EventBusSubscriber
@SuppressWarnings("removal")
public final class CapabilityEvent {
    @SubscribeEvent
    public static void onPlayerCloned(PlayerEvent.Clone event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        getModelInfoCap(event.getEntity())
            .ifPresent(target -> getModelInfoCap(event.getOriginal()).ifPresent(target::moveFrom));
        getAuthModelsCap(event.getEntity())
            .ifPresent(target -> getAuthModelsCap(event.getOriginal()).ifPresent(target::copyFrom));
    }

    @SubscribeEvent
    public static void onTrackingPlayer(PlayerEvent.StartTracking event) {
        if (!YesSteveModel.isAvailable() || !(event.getEntity() instanceof ServerPlayer observer)
            || !(event.getTarget() instanceof ServerPlayer subject))
            return;
        ServerModelService.current().ifPresent(service -> service.startPlayerTracking(subject, observer));
    }

    @SubscribeEvent
    public static void onStopTracking(PlayerEvent.StopTracking event) {
        if (YesSteveModel.isAvailable() && event.getEntity() instanceof ServerPlayer observer)
            ServerModelService.current().ifPresent(service -> service.stopModelTracking(event.getTarget(), observer));
    }

    @SubscribeEvent
    public static void onEntityJoinWorld(EntityJoinLevelEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            getModelInfoCap(serverPlayer).ifPresent(modelInfoCap -> {
                if (!NetworkHandler.isPlayerChannelPresent(serverPlayer) && !modelInfoCap.isMandatory()) {
                    modelInfoCap.consumeDirty();
                    return;
                }
                modelInfoCap.stopAnimation(serverPlayer);
                PlayerStateHandler.sendEntityInitial(serverPlayer);
                PlayerStateHandler.sendFlags(serverPlayer, serverPlayer);
            });
        }
    }

    public static void onServerEntityTick(Entity entity) {
        if (!YesSteveModel.isAvailable())
            return;
        if (entity instanceof ServerPlayer player) {
            SessionProtocolHandler.onPlayerEntityTick(player);
            return;
        }
        var capability = EntityModelInfoCapability.find(entity);
        if (capability == null || !(capability.getOwnerModelId() instanceof PublishedModelId.Model))
            return;
        ServerModelService.current().ifPresent(service -> {
            if (capability.recover(service.catalog().orElseThrow().catalog()))
                service.broadcastEntityModel(entity);
        });
    }

    /**
     * 同步客户端服务端数据
     */
    @SubscribeEvent
    public static void onServerTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        {
            var players = event.getServer().getPlayerList().getPlayers();
            var lowBandwidthUsage = ServerConfig.LOW_BANDWIDTH_USAGE.get();
            for (ServerPlayer player : players) {
                getModelInfoCap(player).ifPresent(cap -> {
                    if (!NetworkHandler.isPlayerChannelPresent(player) && !cap.isMandatory()) {
                        cap.consumeDirty();
                        return;
                    }
                    if (cap.consumeDirty())
                        PlayerStateHandler.publishSelection(player);
                    if (cap.consumeFlagsDirty())
                        PlayerStateHandler.broadcastFlags(player);
                    cap.getPropertiesTracker().tick(player, true, lowBandwidthUsage);
                });
            }
            ServerModelService.current().ifPresent(service -> {
                if (FMLEnvironment.dist == Dist.DEDICATED_SERVER) {
                    var system = ModelRuntime.system();
                    system.tickCatalog();
                    system.tickStorage();
                    system.tickServerRuntime();
                }
                service.tick();
            });
        }
    }

    public static void onProjectileSetOwner(Projectile projectile, ServerPlayer owner) {
        ProjectileModelInfoCapabilityProvider.find(projectile)
            .ifPresent(capability -> assignEntityModel(projectile, owner, capability));
    }

    public static void onVehicleSetModel(Entity vehicle, ServerPlayer owner) {
        VehicleModelInfoCapabilityProvider.find(vehicle)
            .ifPresent(capability -> assignEntityModel(vehicle, owner, capability));
    }

    private static void assignEntityModel(Entity entity, ServerPlayer owner, EntityModelInfoCapability capability) {
        var service = ServerModelService.current().orElse(null);
        var source = getModelInfoCap(owner).orElse(null);
        if (service == null || source == null || source.selection() == null
            || !NetworkHandler.isPlayerChannelPresent(owner) && !source.isMandatory())
            return;
        var model = source.getModelId();
        CatalogLocation location = null;
        if (model instanceof PublishedModelId.Model ordinary) {
            var record = service.catalog().orElseThrow().catalog().byModelId().get(ordinary.hash());
            // A published removal can precede the owner's next entity tick.
            location = record == null ? source.selectionLocation() : record.location();
        }
        if (capability.assign(model, location, source.getMolangVars().orElseThrow()))
            service.broadcastEntityModel(entity);
    }

    private static Optional<ModelInfoCapability> getModelInfoCap(Player player) {
        return ModelInfoCapabilityProvider.find(player);
    }

    private static Optional<AuthModelsCapability> getAuthModelsCap(Player player) {
        return AuthModelsCapabilityProvider.find(player);
    }

}
