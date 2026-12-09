package com.ysmguard.mixin;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.session.server.RestrictedModelPolicy;
import com.ysmguard.server.Ownership;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * RestrictedModelPolicy#classify gives every published catalog its access classes (RestrictedModelList matches and
 * player uploads AUTHORIZED, the rest PUBLIC, built-in models always PUBLIC). With ProtectBuiltinModels, built-in
 * models other than the default become AUTHORIZED too, so YSM's own grant checks cover them.
 */
@Mixin(value = RestrictedModelPolicy.class, remap = false)
public abstract class RestrictedModelPolicyMixin {
    @Inject(method = "classify", at = @At("RETURN"), cancellable = true)
    private static void ysmguard$protectBuiltins(CatalogSnapshot source, RestrictedModelPolicy policy,
        CallbackInfoReturnable<CatalogSnapshot> cir) {
        var classified = cir.getReturnValue();
        var protectedCatalog = Ownership.protectBuiltins(classified);
        if (protectedCatalog != classified)
            cir.setReturnValue(protectedCatalog);
    }
}
