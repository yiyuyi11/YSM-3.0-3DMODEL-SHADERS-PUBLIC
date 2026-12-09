package com.ysmguard.net;

import com.mojang.logging.LogUtils;
import com.ysmguard.cache.CacheKeys;
import com.ysmguard.server.ServerSecret;
import io.netty.channel.Channel;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.UUIDUtil;
import org.slf4j.Logger;

/**
 * Single player cache key (client only). While the client side of the memory connection to this game's integrated
 * server is open (single player, also while the world is open to LAN), cache files are written under the key that
 * integrated server sends this player when he joins it over the network: {@link ServerSecret#cacheKey} of the same
 * {@code config/ysmguard/server-secret.bin}. Both ends live in this process, so no handshake carries it. Like a
 * protected server's key it is held in memory only and durable: the next launch derives it again, so single player
 * downloads, bakes and previews survive restarts instead of being deleted by the start-up purge.
 *
 * <p>Installed from {@code Connection#channelActive} ({@link GuardNet#install}), before the connection reads any
 * packet, so YSM's session, bound on the login packet, writes under it; dropped when the channel closes. The UUID is
 * the one the integrated server logs the local player in with: its single player profile is the client user's
 * ({@code IntegratedServer}'s constructor), {@code ServerLoginPacketListenerImpl#handleHello} takes that profile for
 * the client's (same) user name, and {@code handleAcceptedLogin} replaces a missing id (the launcher passed no valid
 * UUID) by {@link UUIDUtil#createOfflinePlayerUUID} of the name. If the secret cannot be read or created, writes keep
 * the process key.
 */
final class LocalCacheKey {
    private static final Logger LOG = LogUtils.getLogger();

    private LocalCacheKey() {}

    static void begin(Channel channel) {
        try {
            CacheKeys.begin(ServerSecret.cacheKey(localPlayer()), channel);
        } catch (RuntimeException failure) {
            LOG.warn("ysmguard: no single player cache key ({}); its YSM cache files are deleted at the next start",
                failure.toString());
            return;
        }
        channel.closeFuture().addListener(closed -> CacheKeys.end(channel));
        LOG.info("ysmguard: single player; YSM cache files use this game's durable key");
    }

    private static UUID localPlayer() {
        var user = Minecraft.getInstance().getUser();
        var id = user.getProfileId();
        return id != null ? id : UUIDUtil.createOfflinePlayerUUID(user.getName());
    }
}
