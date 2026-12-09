package com.elfmcys.ysm.init;

import com.elfmcys.ysm.YesSteveModel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.neoforged.neoforge.registries.DeferredRegister;

public class ModSounds {
    public static final DeferredRegister<SoundEvent> SOUNDS =
        DeferredRegister.create(net.minecraft.core.registries.Registries.SOUND_EVENT, YesSteveModel.MOD_ID);

    public static final SoundEvent CUSTOM = registerSound("custom");

    private static SoundEvent registerSound(String name) {
        var ev = SoundEvent.createFixedRangeEvent(ResourceLocation.fromNamespaceAndPath(YesSteveModel.MOD_ID, name), 16.0F);
        SOUNDS.register(name, () -> ev);
        return ev;
    }
}
