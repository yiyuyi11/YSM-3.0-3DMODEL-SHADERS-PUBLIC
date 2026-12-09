package com.elfmcys.ysm.mixin.client;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.OutlineBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * What a glowing entity's GPU draw (GpuDraw) takes from OutlineBufferSource: the main buffers it hands a type's body
 * to, and the team colour it tints the outline type with (LevelRenderer sets it before each glowing entity).
 */
@Mixin(OutlineBufferSource.class)
public interface OutlineBufferSourceAccessor {
    @Accessor("bufferSource")
    MultiBufferSource.BufferSource ysm$bufferSource();

    @Accessor("teamR")
    int ysm$teamR();

    @Accessor("teamG")
    int ysm$teamG();

    @Accessor("teamB")
    int ysm$teamB();

    @Accessor("teamA")
    int ysm$teamA();
}
