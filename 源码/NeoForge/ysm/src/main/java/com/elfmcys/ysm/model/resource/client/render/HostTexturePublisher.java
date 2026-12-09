package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.client.texture.SharedModelTextures;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

@FunctionalInterface
interface HostTexturePublisher {
    PublishedTextureBinding publish(PreparedTextureSet prepared) throws Exception;

    static HostTexturePublisher production() {
        return MinecraftHostTexturePublisher.INSTANCE;
    }

    /**
     * The video memory one published target holds: an identity counted once however many targets hold it (a shared
     * texture set is one identity), and its bytes.
     */
    record TextureCharge(Object identity, long bytes) {
        public TextureCharge {
            Objects.requireNonNull(identity, "identity");
            if (bytes < 0) {
                throw new IllegalArgumentException("Negative texture size");
            }
        }
    }

    /** One target's hold on its published textures; closing it lets them go once. */
    final class PublishedTextureBinding implements AutoCloseable {
        private final ResourceLocation base;
        private final Runnable release;
        private final List<TextureCharge> charges;
        private final long uploadedBytes;
        private final Object identity;
        private final TraceContext trace = ResourceTrace.current();
        private final AtomicBoolean released = new AtomicBoolean();

        /** An unshared base mapping without accounted memory, released from the host on close. */
        PublishedTextureBinding(ResourceLocation base, TextureManager textureManager) {
            this(base, textureManager, base);
        }

        /** The same, traced under the texture's identity. */
        PublishedTextureBinding(ResourceLocation base, TextureManager textureManager, Object identity) {
            this(base, releasing(textureManager, List.of(base)), List.of(), 0, identity);
        }

        private PublishedTextureBinding(ResourceLocation base, Runnable release, List<TextureCharge> charges,
            long uploadedBytes, Object identity) {
            this.base = Objects.requireNonNull(base, "base");
            this.release = Objects.requireNonNull(release, "release");
            this.charges = List.copyOf(charges);
            this.uploadedBytes = uploadedBytes;
            this.identity = Objects.requireNonNull(identity, "identity");
        }

        /** A reference to a shared texture set, which accounts its memory under the handle's identity. */
        static PublishedTextureBinding shared(SharedModelTextures table, SharedModelTextures.Handle handle,
            long uploadedBytes) {
            Objects.requireNonNull(table, "table");
            return new PublishedTextureBinding(handle.location(), () -> table.release(handle),
                List.of(new TextureCharge(handle, handle.bytes())), uploadedBytes, handle.location());
        }

        /** Textures only this target uses, registered under {@code mappings} and accounted on their own. */
        static PublishedTextureBinding unshared(ResourceLocation base, TextureManager textureManager,
            List<ResourceLocation> mappings, long bytes) {
            return new PublishedTextureBinding(base, releasing(textureManager, mappings),
                List.of(new TextureCharge(new Object(), bytes)), bytes, base);
        }

        ResourceLocation base() {
            return base;
        }

        /** What the target accounts toward the video memory budget. */
        List<TextureCharge> charges() {
            return charges;
        }

        /** Video memory this publication uploaded; zero when it took an uploaded set. */
        long uploadedBytes() {
            return uploadedBytes;
        }

        long gpuBytes() {
            var bytes = 0L;
            for (var charge : charges) {
                bytes += charge.bytes();
            }
            return bytes;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                TextureTrace.RETIRED.report(trace, identity);
                release.run();
            }
        }

        private static Runnable releasing(TextureManager textureManager, List<ResourceLocation> mappings) {
            Objects.requireNonNull(textureManager, "textureManager");
            var owned = List.copyOf(mappings);
            return () -> {
                RuntimeException failure = null;
                for (var index = owned.size() - 1; index >= 0; index--) {
                    try {
                        textureManager.release(owned.get(index));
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
            };
        }
    }
}

/**
 * Publishes model textures into the host TextureManager through the shared texture table: a set with a content key
 * that is uploaded already (pinned while the target prepared, or published by another target since) is taken as it is;
 * otherwise the set is registered and uploaded here and installed in the table.
 *
 * <p>
 * With a shader pack loader (Iris/Oculus) the base texture is registered and Oculus adopts the normal and specular maps
 * into its PBR holder for the base texture's GL name. That holder lives until the base texture is deleted, which the
 * table does once for every target sharing it, so sharing the whole set with its PBR maps is what Oculus expects: one
 * base texture, one holder. Only the base texture is registered (as upstream does): without a shader pack loader the
 * normal and specular maps stay unuploaded until the toon shader asks for the specular map
 * ({@code CustomPBRTextureSet.toonSpecular}).
 */
final class MinecraftHostTexturePublisher implements HostTexturePublisher {
    static final MinecraftHostTexturePublisher INSTANCE =
        new MinecraftHostTexturePublisher(SharedModelTextures.INSTANCE);
    private final SharedModelTextures table;
    private long nextId;

    private MinecraftHostTexturePublisher(SharedModelTextures table) {
        this.table = table;
    }

    /** The table that published sets go to; the loader pins sets in it while targets prepare. */
    SharedModelTextures table() {
        return table;
    }

    @Override
    public PublishedTextureBinding publish(PreparedTextureSet prepared) {
        RenderSystem.assertOnRenderThread();
        var pinnedTable = prepared.sharedTable();
        var pinned = prepared.takePinned();
        if (pinned != null) {
            return PublishedTextureBinding.shared(pinnedTable, pinned, 0);
        }
        var key = prepared.sharedKey();
        if (key != null && prepared.sharedTable() == table) {
            var uploaded = table.acquire(key);
            if (uploaded != null) {
                prepared.close();
                return PublishedTextureBinding.shared(table, uploaded, 0);
            }
        } else {
            key = null;
        }
        var bytes = prepared.uploadBytes();
        var manager = Minecraft.getInstance().getTextureManager();
        var base = nextId();
        var hostOwned = new ArrayList<AbstractTexture>(3);
        var texture = prepared.transfer();
        try {
            manager.register(base, texture);
            if (manager.getTexture(base, null) != texture) {
                throw new IllegalStateException("Host substituted model texture mapping: " + base);
            }
            hostOwned.add(texture);
            if (IrisCompat.isInstalled()) {
                IrisCompat.requirePbrTextures(texture, hostOwned::add);
            }
            texture.report(TextureTrace.PUBLISHED);
            if (key != null) {
                return PublishedTextureBinding.shared(table, table.install(key, texture, List.of(base), bytes), bytes);
            }
            return PublishedTextureBinding.unshared(base, manager, List.of(base), bytes);
        } catch (RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException) && !texture.failedLoad())
                TextureTrace.Failure.REGISTER.report(ResourceTrace.current(), prepared.baseIdentity(), failure);
            try {
                var registered = manager.getTexture(base, null);
                if (registered == texture && !hostOwned.contains(texture)) {
                    hostOwned.add(texture);
                }
                if (registered != null) {
                    manager.release(base);
                }
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure)
                    failure.addSuppressed(cleanupFailure);
            }
            try {
                texture.closeUnregistered(hostOwned);
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure)
                    failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @SuppressWarnings("removal")
    private ResourceLocation nextId() {
        return ResourceLocation.fromNamespaceAndPath(YesSteveModel.MOD_ID, "model-textures/" + ++nextId + "/base");
    }
}
