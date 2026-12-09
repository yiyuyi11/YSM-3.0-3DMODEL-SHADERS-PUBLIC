package com.ysmguard.mixin;

import com.elfmcys.ysm.capability.AuthModelsCapability;
import com.elfmcys.ysm.command.sub.ModelCommand;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.ServerCatalog;
import com.elfmcys.ysm.model.catalog.source.ModelSelector;
import com.elfmcys.ysm.model.domain.ModelId;
import com.ysmguard.server.Ownership;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * {@code /ysm model set} pre-checks a restricted model against the target's /ysm auth grants and own uploads only (the
 * per-target lambda of ModelCommand#set), before the session's grant check that already includes ysmguard's admin
 * grants. Let admin targets pass that pre-check too ({@code AdminsUseAllModels}). The handler captures the lambda's
 * leading arguments: (resolution, catalog, model id, model, target player).
 */
@Mixin(value = ModelCommand.class, remap = false)
public abstract class ModelCommandMixin {
    @Redirect(method = "lambda$set$2(Lcom/elfmcys/ysm/model/catalog/source/ModelSelector$Result;Lcom/elfmcys/ysm/model/catalog/snapshot/ServerCatalog;Lcom/elfmcys/ysm/model/domain/ModelId;Lcom/elfmcys/ysm/model/catalog/content/ManagedContainer;Lnet/minecraft/server/level/ServerPlayer;Lcom/mojang/brigadier/context/CommandContext;Ljava/lang/String;Lcom/elfmcys/ysm/capability/ModelInfoCapability;Ljava/lang/String;Lcom/elfmcys/ysm/capability/AuthModelsCapability;)V",
        at = @At(value = "INVOKE",
            target = "Lcom/elfmcys/ysm/capability/AuthModelsCapability;containModel(Lcom/elfmcys/ysm/model/domain/ModelId;)Z"))
    private static boolean ysmguard$adminHolds(AuthModelsCapability auth, ModelId model, ModelSelector.Result resolution,
        ServerCatalog catalog, ModelId hash, ManagedContainer handle, ServerPlayer target) {
        return auth.containModel(model) || Ownership.holdsAll(target);
    }
}
