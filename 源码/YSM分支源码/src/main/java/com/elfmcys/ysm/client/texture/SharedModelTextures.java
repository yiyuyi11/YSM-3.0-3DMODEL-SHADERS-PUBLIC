package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.model.resource.client.DelayedReleaseQueue;
import com.elfmcys.ysm.model.resource.client.ResourceRetentionPolicy;
import com.mojang.blaze3d.systems.RenderSystem;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

/**
 * Uploaded model texture sets shared by content. Every published render target whose texture set has the same content
 * key (the images' chunk hashes, roles, sizes and upload parameters; never a path or a target) takes one reference to
 * the same handle, so the GUI and FULL targets of a model and a target published again upload once. A handle keeps its
 * textures registered in the host TextureManager under one stable location and accounts their video memory once.
 *
 * <p>
 * The last reference's release does not delete: the handle waits in a {@link DelayedReleaseQueue} (ticked from
 * {@link CustomTextureManager#tick()}), and taking it again before then revives it. Deletion releases the host
 * registrations on the render thread only.
 *
 * <p>
 * Execution: {@link #acquire} and {@link #release} are thread-safe, so a worker can pin a handle while it prepares a
 * target and a rejected candidate can drop that pin anywhere; {@link #install}, {@link #tick()} and deletion run on the
 * render thread.
 */
public final class SharedModelTextures {
    public static final SharedModelTextures INSTANCE =
        new SharedModelTextures(new MinecraftHost(), new DelayedReleaseQueue<>(ResourceRetentionPolicy.RELEASE_DELAY_TICKS));

    private final Host host;
    private final DelayedReleaseQueue<Handle> deletions;
    private final Map<Object, Handle> handles = new HashMap<>();
    private long nextSerial;

    public SharedModelTextures(Host host, DelayedReleaseQueue<Handle> deletions) {
        this.host = Objects.requireNonNull(host, "host");
        this.deletions = Objects.requireNonNull(deletions, "deletions");
    }

    /**
     * Takes a reference to the handle for {@code key}, reviving one that waits for deletion.
     *
     * @return the handle, now owing one {@link #release}, or null when none is installed
     */
    public synchronized @Nullable Handle acquire(Object key) {
        var handle = handles.get(Objects.requireNonNull(key, "key"));
        if (handle == null) {
            return null;
        }
        if (handle.references++ == 0) {
            deletions.cancel(handle);
        }
        return handle;
    }

    /**
     * Installs a texture set the caller registered (and so uploaded) under {@code registrations}, the first being the
     * location renderers bind. The table owns those registrations from here on.
     *
     * @return the new handle, holding the caller's reference
     * @throws IllegalStateException if a handle for the key is installed already (callers acquire first)
     */
    public synchronized Handle install(Object key, AbstractTexture texture, List<ResourceLocation> registrations,
        long bytes) {
        RenderSystem.assertOnRenderThread();
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(texture, "texture");
        if (registrations.isEmpty() || bytes < 0) {
            throw new IllegalArgumentException("A shared model texture needs a location and a size");
        }
        if (handles.containsKey(key)) {
            throw new IllegalStateException("Shared model texture is installed already");
        }
        var handle = new Handle(key, texture, List.copyOf(registrations), bytes, ++nextSerial);
        handles.put(key, handle);
        return handle;
    }

    /** Drops one reference; the last one schedules deletion. */
    public synchronized void release(Handle handle) {
        if (handle.references <= 0 || handles.get(handle.key) != handle) {
            throw new IllegalStateException("Shared model texture released more often than acquired");
        }
        if (--handle.references == 0) {
            var generation = ++handle.idleGeneration;
            deletions.schedule(handle, () -> delete(handle, generation));
            ResourceDiagnostics.log("shared texture idle: serial={} bytes={}", handle.serial, handle.bytes);
        }
    }

    /** Render thread, once per client tick: deletes the handles whose delay has passed. */
    public void tick() {
        deletions.tick();
    }

    public synchronized Stats stats() {
        var bytes = 0L;
        var shared = 0;
        var idle = 0;
        for (var handle : handles.values()) {
            bytes += handle.bytes;
            if (handle.references > 1) {
                shared++;
            } else if (handle.references == 0) {
                idle++;
            }
        }
        return new Stats(handles.size(), bytes, shared, idle);
    }

    private void delete(Handle handle, long generation) {
        synchronized (this) {
            // Revived (and maybe let go again) after this release left the queue.
            if (handle.references > 0 || handle.idleGeneration != generation || handles.get(handle.key) != handle) {
                return;
            }
            handles.remove(handle.key);
        }
        RuntimeException failure = null;
        for (var index = handle.registrations.size() - 1; index >= 0; index--) {
            try {
                host.release(handle.registrations.get(index));
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = error;
                } else {
                    failure.addSuppressed(error);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        ResourceDiagnostics.log("shared texture deleted: serial={} bytes={}", handle.serial, handle.bytes);
    }

    /** The host's texture registry: releasing a location closes its texture and frees its GL name. */
    @FunctionalInterface
    public interface Host {
        void release(ResourceLocation location);
    }

    /** Table totals: handles, their video memory, how many more than one target uses, and how many wait to go. */
    public record Stats(int count, long bytes, int shared, int idle) {
    }

    /** One uploaded texture set; everything but its reference count is fixed. */
    public static final class Handle {
        private final Object key;
        private final AbstractTexture texture;
        private final List<ResourceLocation> registrations;
        private final long bytes;
        private final long serial;
        private int references = 1;
        private long idleGeneration;

        private Handle(Object key, AbstractTexture texture, List<ResourceLocation> registrations, long bytes,
            long serial) {
            this.key = key;
            this.texture = texture;
            this.registrations = registrations;
            this.bytes = bytes;
            this.serial = serial;
        }

        /** The location renderers bind; stable for the handle's life. */
        public ResourceLocation location() {
            return registrations.get(0);
        }

        public AbstractTexture texture() {
            return texture;
        }

        /** Video memory of every uploaded texture in the set, mip levels included. */
        public long bytes() {
            return bytes;
        }

        @Override
        public String toString() {
            return "shared model texture #" + serial + " " + location();
        }
    }

    private static final class MinecraftHost implements Host {
        @Override
        public void release(ResourceLocation location) {
            Minecraft.getInstance().getTextureManager().release(location);
        }
    }
}
