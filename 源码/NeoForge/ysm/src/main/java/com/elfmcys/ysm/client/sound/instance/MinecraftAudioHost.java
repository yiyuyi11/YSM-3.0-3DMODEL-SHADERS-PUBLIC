package com.elfmcys.ysm.client.sound.instance;

import com.elfmcys.ysm.client.sound.stream.CustomAudioStream;
import com.elfmcys.ysm.init.ModSounds;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.sound.PlaySoundSourceEvent;
import net.neoforged.neoforge.client.event.sound.PlayStreamingSourceEvent;
import net.neoforged.neoforge.client.event.sound.SoundEvent.SoundSourceEvent;
import org.jetbrains.annotations.Nullable;

/** Public Minecraft interfaces only; it owns no decoder, cursor, or playback registry. */
@EventBusSubscriber(value = Dist.CLIENT)
public final class MinecraftAudioHost implements AudioHost {
    // NeoForge's bus rejects listeners on the abstract SoundSourceEvent (Forge delivered both subclasses to it).
    @SubscribeEvent
    public static void onSourceStarted(PlaySoundSourceEvent event) {
        sourceStarted(event);
    }

    @SubscribeEvent
    public static void onStreamingSourceStarted(PlayStreamingSourceEvent event) {
        sourceStarted(event);
    }

    private static void sourceStarted(SoundSourceEvent event) {
        if (event.getSound() instanceof MinecraftSoundInstance instance)
            instance.sourceStarted(event.getChannel());
    }

    @Override
    public void execute(Runnable task) {
        Minecraft.getInstance().execute(task);
    }

    @Override
    public boolean paused() {
        return Minecraft.getInstance().isPaused();
    }

    @Override
    public @Nullable HostPlayback submit(CustomAudioStream stream, PlaybackControl control) {
        if (!(control instanceof SoundControl minecraftControl)) {
            throw new IllegalArgumentException("Minecraft audio requires a Minecraft sound control");
        }
        var instance = new CustomSoundInstance(ModSounds.CUSTOM, stream, minecraftControl);
        minecraftControl.apply(instance);
        var sounds = Minecraft.getInstance().getSoundManager();
        sounds.play(instance);
        return sounds.isActive(instance) ? instance : null;
    }
}
