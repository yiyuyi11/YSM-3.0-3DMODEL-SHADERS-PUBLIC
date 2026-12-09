package com.ysmguard.pack;

import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.catalog.content.AssetRef;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.ysmguard.server.Ownership;
import com.ysmguard.server.ServerSecret;
import net.minecraft.server.level.ServerPlayer;

/**
 * Server side of the pack key protocol. A key is granted under exactly the rule that decides whether the server would
 * send that model's chunks to this player right now (ServerAssetTransfers#accept for a chunk request, including
 * ysmguard's {@code ContentPolicy}): an active session with a committed publication, the model published to it with the
 * requested container, YSM's {@code canRequest(CHUNK, RestrictedAuth)} and {@link Ownership#allowChunk}.
 */
public final class PackGrants {
    private PackGrants() {}

    /** {@code key_c} for the player, or null; call on the server thread. */
    public static byte[] grant(ServerPlayer player, String modelIdText, byte[] containerIdBytes) {
        if (player == null || !ModelId.isValid(modelIdText))
            return null;
        var modelId = ModelId.parse(modelIdText);
        var containerId = new Hash256(containerIdBytes);
        var session = ServerModelService.current().flatMap(service -> service.session(player)).orElse(null);
        if (session == null)
            return null;
        var record = session.findModel(modelId).orElse(null);
        if (record == null || !(record.binding().content() instanceof ManagedContainer content)
            || !content.representation().containerId().equals(containerId))
            return null;
        if (!session.canRequest(modelId, AssetRef.Kind.CHUNK, ServerConfig.RESTRICTED_AUTH.get())
            || !Ownership.allowChunk(session, player, modelId))
            return null;
        return ServerSecret.packKey(containerIdBytes);
    }
}
