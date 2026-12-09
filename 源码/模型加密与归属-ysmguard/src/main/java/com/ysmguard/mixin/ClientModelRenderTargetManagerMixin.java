package com.ysmguard.mixin;

import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.ysmguard.pack.PackClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * YSM binds each connection's network chunk fetcher here (ClientModelService#beginRemoteActivation, on login); the
 * session's render targets, sounds and previews fetch missing chunks through it. Wrap it so chunks held by the local
 * model pack are decrypted locally with keys the server grants ({@link PackClient#wrap}). Client only.
 */
@Mixin(value = ClientModelRenderTargetManager.class, remap = false)
public abstract class ClientModelRenderTargetManagerMixin {
    @ModifyVariable(method = "bindRemoteFetcher", at = @At("HEAD"), argsOnly = true)
    private RemoteChunkFetcher ysmguard$packFetcher(RemoteChunkFetcher fetcher) {
        return PackClient.wrap(fetcher);
    }
}
