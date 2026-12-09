package com.ysmnpr.endfield.mixin;

import java.util.Map;
import java.util.Queue;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The live particles by render type (ParticleEngine#particles, f_107289_), for ParticleOverdraw: the vanilla sheets'
 * particles are drawn a second time over the NPR characters drawn after them. SRG name, remap = false: this jar is
 * built without a refmap.
 */
@Mixin(ParticleEngine.class)
public interface ParticleEngineAccessor {
    @Accessor(value = "f_107289_", remap = false)
    Map<ParticleRenderType, Queue<Particle>> endfieldNpr$particles();
}
