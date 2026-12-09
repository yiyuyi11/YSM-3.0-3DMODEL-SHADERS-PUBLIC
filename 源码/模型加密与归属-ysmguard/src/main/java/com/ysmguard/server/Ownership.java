package com.ysmguard.server;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.model.upload.PlayerUploads;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;
import com.elfmcys.ysm.util.CommandUtil;
import com.mojang.logging.LogUtils;
import com.ysmguard.GuardConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;

/**
 * Server policy on top of YSM's own model authorization (which already decides every selection server-side from the
 * session's grants: GUI picks and raw selection packets alike):
 * <ul>
 * <li>an admin's grants are the whole catalog ({@link #addAdminGrants}), re-evaluated on op/deop;</li>
 * <li>which models of ysm/model need a grant is YSM's RestrictedModelList (player uploads always do); built-in models
 * stay public unless {@code ProtectBuiltinModels} makes those other than {@code default} need one too
 * ({@link #protectBuiltins});</li>
 * <li>a non-owner may download a restricted model's runtime content only while someone online wears it
 * ({@link #allowChunk}).</li>
 * </ul>
 * Ownership itself is YSM's: an upload lives under {@code model/uploads/<uploader uuid>/}, so the owner is the folder.
 */
public final class Ownership {
    private static final Logger LOG = LogUtils.getLogger();
    private static volatile Set<ModelId> worn = Set.of();

    private Ownership() {}

    public static boolean isAdmin(ServerPlayer player) {
        return CommandUtil.hasPermission(player, 2);
    }

    /** {@code AdminsUseAllModels}: an admin holds every model as if granted. */
    public static boolean holdsAll(ServerPlayer player) {
        return GuardConfig.adminsUseAllModels() && isAdmin(player);
    }

    /** Owner UUID of a published address, empty for admin-owned (server) models. */
    public static Optional<UUID> owner(CatalogLocation location) {
        return PlayerUploads.owner(location);
    }

    /**
     * Mixin hook on {@code RestrictedModelPolicy.classify}, which keeps every built-in model public: with
     * {@code ProtectBuiltinModels} all of them but the built-in/intrinsic default become AUTHORIZED.
     */
    public static CatalogSnapshot protectBuiltins(CatalogSnapshot catalog) {
        if (!GuardConfig.protectBuiltinModels())
            return catalog;
        var intrinsic = catalog.intrinsicDefault();
        var records = new LinkedHashMap<ModelId, CatalogRecord>();
        var changed = false;
        for (var entry : catalog.byModelId().entrySet()) {
            var record = entry.getValue();
            var location = record.location();
            if (record.entry().access() == CatalogAccess.PUBLIC && location.rootKind() == CatalogRootKind.BUILTIN
                && !location.equals(CatalogLocation.BUILTIN_DEFAULT)
                && (intrinsic == null || !intrinsic.entry().modelId().equals(entry.getKey()))) {
                var published = record.entry();
                record = new CatalogRecord(new CatalogEntry(published.modelId(), published.path(),
                    CatalogAccess.AUTHORIZED, published.presentation()), location, record.binding(), record.source());
                changed = true;
            }
            records.put(entry.getKey(), record);
        }
        return changed
            ? new CatalogSnapshot(records, intrinsic, catalog.packs(), catalog.report(), catalog.confirmsAbsence())
            : catalog;
    }

    /** Mixin hook on {@code PlayerUploads.grants}: YSM's only source of a session's grants besides /ysm auth. */
    public static void addAdminGrants(CatalogSnapshot catalog, UUID playerId, Set<ModelId> grants) {
        if (!GuardConfig.adminsUseAllModels())
            return;
        var server = ServerLifecycleHooks.getCurrentServer();
        var player = server == null ? null : server.getPlayerList().getPlayer(playerId);
        if (player != null && isAdmin(player))
            grants.addAll(catalog.byModelId().keySet());
    }

    /** Mixin hook after the server sent a player's permission level (login, /op, /deop). */
    public static void onPermissionChanged(ServerPlayer player) {
        var active = ServerModelService.current().flatMap(service -> service.session(player))
            .filter(ServerModelSession::active).isPresent();
        if (active)
            SessionProtocolHandler.refreshGrants(player);
    }

    /** Extra admission for a runtime-content (chunk) request that YSM itself already allowed. */
    public static boolean allowChunk(ServerModelSession session, ServerPlayer requester, ModelId modelId) {
        if (GuardConfig.contentPolicy() == GuardConfig.ContentPolicy.OPEN)
            return true;
        var record = session.findModel(modelId).orElse(null);
        if (record == null || record.entry().access() == CatalogAccess.PUBLIC || session.grants().contains(modelId))
            return true;
        if (session.selection() instanceof Selection.Model selected && selected.modelId().equals(modelId))
            return true;
        if (requester != null && isAdmin(requester))
            return true;
        return worn.contains(modelId);
    }

    /** The model a player wears, the intrinsic default resolved to its model; empty if unknown. */
    public static Optional<ModelId> wornModel(ServerPlayer player) {
        return player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).resolve()
            .map(ModelInfoCapability::getContentModelId);
    }

    /** Models worn by online players, refreshed every server tick on the main thread. */
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END)
            return;
        var next = new HashSet<ModelId>();
        for (var player : event.getServer().getPlayerList().getPlayers()) {
            player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).ifPresent(capability -> {
                // The intrinsic default is public; only real model selections matter here.
                if (!capability.isDisabled() && capability.getModelId() instanceof PublishedModelId.Model model)
                    next.add(model.hash());
            });
        }
        if (!next.equals(worn))
            worn = Set.copyOf(next);
    }

    /** One line describing which models need a grant and who may download them. */
    public static String policySummary() {
        List<String> rules;
        boolean restrictedAuth;
        try {
            rules = ServerConfig.RESTRICTED_MODEL_LIST.get();
            restrictedAuth = ServerConfig.RESTRICTED_AUTH.get();
        } catch (RuntimeException notLoaded) {
            return "YSM server config not loaded";
        }
        return "RestrictedModelList=" + (ServerConfig.modelPolicy() == null ? "INVALID " : "") + rules
            + " ProtectBuiltinModels=" + GuardConfig.protectBuiltinModels() + " AdminsUseAllModels="
            + GuardConfig.adminsUseAllModels() + " ContentPolicy=" + GuardConfig.contentPolicy() + " RestrictedAuth="
            + restrictedAuth;
    }

    /** Logs the restriction policy and warns about models left in the folders YSM stopped reading. */
    public static void onServerStarted(ServerStartedEvent event) {
        LOG.info("ysmguard: {}", policySummary());
        try {
            if (ServerConfig.modelPolicy() == null)
                LOG.warn("ysmguard: YSM has no valid RestrictedModelList (see ysm-server.toml); it publishes only built-in "
                    + "models until the list is fixed");
            else if (ServerConfig.RESTRICTED_MODEL_LIST.get().isEmpty())
                LOG.warn("ysmguard: RestrictedModelList is empty, so every model in ysm/model except player uploads is "
                    + "public (any player may select it); set RestrictedModelList = [\"path:*\"] in ysm-server.toml to "
                    + "require grants");
        } catch (RuntimeException notLoaded) {
            LOG.warn("ysmguard: cannot read YSM's server config: {}", notLoaded.toString());
        }
        final AssetPaths paths;
        try {
            paths = ModelRuntime.paths();
        } catch (RuntimeException unavailable) {
            return; // YSM did not start (e.g. its natives are missing); it reports that itself.
        }
        for (var legacy : List.of("auth", "custom", "models")) {
            var directory = paths.gameModelsRoot().resolve(legacy);
            try (var entries = Files.list(directory)) {
                if (!entries.findAny().isPresent())
                    continue;
                if (legacy.equals("models"))
                    // YSM 826336ae+ moves ysm/models into ysm/model on its first start and leaves (and logs) the
                    // entries whose name already exists there.
                    LOG.warn("ysmguard: YSM no longer reads {}; it moved the models from there into {} on its first "
                        + "start, and what is left has a name that already exists there (see YSM's log): merge it by "
                        + "hand", directory, paths.modelsRoot());
                else
                    LOG.warn("ysmguard: YSM no longer reads {}; move its models into {} (auth/uploads/<uuid> becomes "
                        + "model/uploads/<uuid>)", directory, paths.modelsRoot());
            } catch (IOException absent) {
                // Nothing left behind.
            }
        }
    }
}
