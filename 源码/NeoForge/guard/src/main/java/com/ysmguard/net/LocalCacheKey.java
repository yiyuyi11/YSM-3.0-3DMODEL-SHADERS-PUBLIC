package com.ysmguard.net;
import com.mojang.logging.LogUtils;
import com.ysmguard.cache.CacheKeys;
import com.ysmguard.server.ServerSecret;
import io.netty.channel.Channel;
import net.minecraft.client.Minecraft;
import net.minecraft.core.UUIDUtil;

final class LocalCacheKey {
    static void begin(Channel channel) {
        var user = Minecraft.getInstance().getUser();
        var id = user.getProfileId();
        try {
            CacheKeys.begin(ServerSecret.cacheKey(id != null ? id : UUIDUtil.createOfflinePlayerUUID(user.getName())), channel);
            channel.closeFuture().addListener(ignored -> CacheKeys.end(channel));
        } catch (RuntimeException failure) {
            LogUtils.getLogger().warn("ysmguard: single-player durable cache key unavailable", failure);
        }
    }
}
