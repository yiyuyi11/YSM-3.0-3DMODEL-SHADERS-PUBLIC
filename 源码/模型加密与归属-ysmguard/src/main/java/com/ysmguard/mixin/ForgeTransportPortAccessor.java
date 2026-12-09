package com.ysmguard.mixin;

import com.elfmcys.ysm.network.forge.ForgeTransportPort;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ForgeTransportPort.class, remap = false)
public interface ForgeTransportPortAccessor {
    @Accessor("connection")
    Connection ysmguard$connection();
}
