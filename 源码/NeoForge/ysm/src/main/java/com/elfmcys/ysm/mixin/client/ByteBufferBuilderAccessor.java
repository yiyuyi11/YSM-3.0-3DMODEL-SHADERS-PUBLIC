package com.elfmcys.ysm.mixin.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ByteBufferBuilder.class)
public interface ByteBufferBuilderAccessor {
    @Accessor("pointer") long ysm$pointer();
    @Accessor("writeOffset") int ysm$writeOffset();
    @Invoker("ensureCapacity") void ysm$ensureCapacity(int totalBytes);
}
