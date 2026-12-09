package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import com.elfmcys.ysm.client.texture.GpuTextureFormats;
import com.elfmcys.ysm.client.texture.SharedModelTextures;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.mojang.blaze3d.platform.NativeImage;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * One candidate's model texture set before host publication.
 *
 * <p>
 * With a content key, preparation first takes a reference to the set in the shared texture table: an uploaded set
 * needs no pixels at all, and the reference passes to the publication (or is dropped with this set). Otherwise the base
 * and the specular map are read as their BC7 copies where they have one and the GPU samples BC7 (no decode), and each
 * other image comes from the decoded-image cache (L2), or is decoded and then put there. A bake still decodes the base
 * (it reads its alpha); with a BC7 copy that decode stays out of the cache, as the upload never uses it.
 */
final class PreparedTextureSet implements BakedModelCache.TexturePixelsSupplier, AutoCloseable {
    private static final int UV = 0;
    private static final int NORMAL = 1;
    private static final int SPECULAR = 2;
    private static final String[] COMPONENTS = {"uv", "normal", "specular"};

    private final PBRImageSources sources;
    private final ModelResourceFailureGate uvFailure;
    private final ModelResourceFailureGate normalFailure;
    private final ModelResourceFailureGate specularFailure;
    private final Decoder decoder;
    private final @Nullable TextureIdentity.SetKey key;
    private final @Nullable SharedModelTextures shared;
    private final @Nullable DecodedImageCache decoded;
    private final String[] origins = new String[3];
    private final TraceContext trace;
    private final String resourcePrefix;
    private NativeImage uv;
    private @Nullable Bc7TextureChunk.Chain uvBc7;
    private NativeImage normal;
    private NativeImage specular;
    private @Nullable Bc7TextureChunk.Chain specularBc7;
    private SharedModelTextures.Handle pinned;
    private long textureNanos;
    private boolean transferred;

    PreparedTextureSet(PBRImageSources sources, String resourcePrefix, ModelResourceFailures failures) {
        this(sources, resourcePrefix, failures, PreparedTextureSet::decodeSource);
    }

    PreparedTextureSet(PBRImageSources sources, String resourcePrefix, ModelResourceFailures failures,
        Decoder decoder) {
        this(sources, resourcePrefix, failures, decoder, null, null, null);
    }

    /**
     * @param key the set's content key, or null to neither share nor cache it
     * @param shared the shared texture table, or null
     * @param decoded the decoded-image cache, or null
     */
    PreparedTextureSet(PBRImageSources sources, String resourcePrefix, ModelResourceFailures failures, Decoder decoder,
        @Nullable TextureIdentity.SetKey key, @Nullable SharedModelTextures shared,
        @Nullable DecodedImageCache decoded) {
        this.sources = Objects.requireNonNull(sources, "sources");
        trace = ResourceTrace.current();
        this.resourcePrefix = Objects.requireNonNull(resourcePrefix, "resourcePrefix");
        Objects.requireNonNull(failures, "failures");
        uvFailure = failures.texture(resourcePrefix + "uv");
        normalFailure = failures.texture(resourcePrefix + "normal");
        specularFailure = failures.texture(resourcePrefix + "specular");
        this.decoder = Objects.requireNonNull(decoder, "decoder");
        if (key != null && ((sources.normal() == null) != (key.normal() == null)
            || (sources.specular() == null) != (key.specular() == null))) {
            throw new IllegalArgumentException("Texture key and sources describe different components");
        }
        this.key = key;
        this.shared = shared;
        this.decoded = decoded;
    }

    @Override
    public NativeImage get() throws IOException {
        requireOwned();
        if (uv == null) {
            uv = decode(sources.uv(), key == null ? null : key.base(), uvFailure, UV,
                !bc7Wanted(sources.uvBc7(), key == null ? null : key.bc7Base()));
        }
        return uv;
    }

    void prepare(BooleanSupplier cancelled) throws IOException {
        requireActive(cancelled);
        if (pinned == null && shared != null && key != null) {
            pinned = shared.acquire(key);
            if (pinned != null) {
                // Uploaded already: the pixels a bake needed are not published.
                close(uv, "uv");
                uv = null;
                origins[UV] = "table";
                origins[NORMAL] = sources.normal() == null ? null : "table";
                origins[SPECULAR] = sources.specular() == null ? null : "table";
                return;
            }
        }
        if (uvBc7 == null && bc7Wanted(sources.uvBc7(), key == null ? null : key.bc7Base())) {
            uvBc7 = readBc7(Objects.requireNonNull(sources.uvBc7()), UV, cancelled);
            if (uvBc7 != null) {
                // A bake's pixels are not uploaded.
                close(uv, "uv");
                uv = null;
            }
        }
        if (uvBc7 == null) {
            get();
        }
        requireActive(cancelled);
        if (sources.normal() != null) {
            normal = decode(sources.normal(), key == null ? null : key.normal(), normalFailure, NORMAL, true);
            requireActive(cancelled);
        }
        if (sources.specular() != null) {
            if (specularBc7 == null && bc7Wanted(sources.specularBc7(), key == null ? null : key.bc7Specular())) {
                specularBc7 = readBc7(Objects.requireNonNull(sources.specularBc7()), SPECULAR, cancelled);
            }
            if (specularBc7 == null) {
                specular = decode(sources.specular(), key == null ? null : key.specular(), specularFailure, SPECULAR,
                    true);
            }
            requireActive(cancelled);
        }
    }

    /**
     * Whether an image uploads its BC7 copy: it has one, and the key says so (it names the copy's hash) or, without a
     * key, the GPU samples BC7.
     */
    private boolean bc7Wanted(@Nullable Bc7TextureChunk.Source copy, @Nullable Hash256 keyed) {
        return copy != null && (key != null ? keyed != null : GpuTextureFormats.bc7());
    }

    /** Reads an image's BC7 copy, or returns null when it is unreadable: the image then decodes instead. */
    private @Nullable Bc7TextureChunk.Chain readBc7(Bc7TextureChunk.Source copy, int component,
        BooleanSupplier cancelled) {
        var started = System.nanoTime();
        try {
            var chain = copy.read(cancelled);
            origins[component] = "bc7";
            return chain;
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (IOException | RuntimeException unreadable) {
            YesSteveModel.LOGGER.warn("BC7 copy of the model texture {} is unreadable; decoding the image instead",
                COMPONENTS[component], unreadable);
            return null;
        } finally {
            textureNanos += System.nanoTime() - started;
        }
    }

    /** The set's key for the shared texture table, or null when it is not shared. */
    @Nullable
    TextureIdentity.SetKey sharedKey() {
        return shared == null ? null : key;
    }

    @Nullable
    SharedModelTextures sharedTable() {
        return shared;
    }

    /**
     * Hands the table reference taken by {@link #prepare} to the caller, which must release it.
     *
     * @return the uploaded set, or null when this set prepared pixels instead
     */
    @Nullable
    SharedModelTextures.Handle takePinned() {
        requireOwned();
        var result = pinned;
        if (result != null) {
            pinned = null;
            transferred = true;
        }
        return result;
    }

    /** Video memory the prepared images take once uploaded (a BC7 copy's where the image uploads it). */
    long uploadBytes() {
        if (uv == null && uvBc7 == null && key != null) {
            return key.gpuBytes();
        }
        return (uvBc7 != null ? uvBc7.gpuBytes() : bytes(uv)) + bytes(normal)
            + (specularBc7 != null ? specularBc7.gpuBytes() : bytes(specular));
    }

    /** Time spent obtaining pixels, and where each component came from, for the load trace. */
    long textureNanos() {
        return textureNanos;
    }

    String sourcesDescription() {
        var description = new StringBuilder();
        for (var index = 0; index < origins.length; index++) {
            if (origins[index] != null) {
                if (description.length() > 0) {
                    description.append(' ');
                }
                description.append(COMPONENTS[index]).append('=').append(origins[index]);
            }
        }
        return description.length() == 0 ? "none" : description.toString();
    }

    String baseIdentity() {
        return resourcePrefix + "uv";
    }

    CustomPBRTextureSet transfer() {
        requireOwned();
        if ((uv == null && uvBc7 == null) || (sources.normal() != null && normal == null)
            || (sources.specular() != null && specular == null && specularBc7 == null)) {
            throw new IllegalStateException("Model texture set is not completely prepared");
        }
        var result = new CustomPBRTextureSet(sources, uvBc7 == null ? uv : null, uvBc7, normal, specular, specularBc7,
            uvFailure, normalFailure, specularFailure, trace, resourcePrefix);
        if (uvBc7 != null) {
            close(uv, "uv");
        }
        uv = null;
        uvBc7 = null;
        normal = null;
        specular = null;
        specularBc7 = null;
        transferred = true;
        return result;
    }

    /** @param store whether a decoded image goes into the decoded-image cache */
    private NativeImage decode(ImageSource source, @Nullable TextureIdentity identity,
        ModelResourceFailureGate failureGate, int component, boolean store) throws IOException {
        var previous = failureGate.failure().orElse(null);
        if (previous != null) {
            throw AssetLoadException.content("Model texture component previously failed: " + COMPONENTS[component],
                previous);
        }
        var started = System.nanoTime();
        try {
            var cached = cached(identity);
            if (cached != null) {
                origins[component] = "l2";
                return cached;
            }
            final NativeImage image;
            try {
                image = decoder.decode(source);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (IOException | RuntimeException error) {
                failureGate.fail(error);
                TextureTrace.decodeFailed(trace, resourcePrefix + COMPONENTS[component], error);
                if (error instanceof IOException io) {
                    throw AssetLoadException.content(
                        "Failed to decode model texture component: " + COMPONENTS[component], io);
                }
                throw error;
            } catch (Error error) {
                TextureTrace.decodeFailed(trace, resourcePrefix + COMPONENTS[component], error);
                throw error;
            }
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.COLD_DECODE.report(trace, resourcePrefix + COMPONENTS[component]);
            origins[component] = "decode";
            if (store) {
                cache(identity, image);
            }
            return image;
        } finally {
            textureNanos += System.nanoTime() - started;
        }
    }

    private @Nullable NativeImage cached(@Nullable TextureIdentity identity) {
        if (decoded == null || identity == null) {
            return null;
        }
        try {
            return decoded.get(identity);
        } catch (RuntimeException failure) {
            // The cache only saves work; the decode below stands in for it.
            YesSteveModel.LOGGER.warn("Decoded model texture cache read failed for {}", identity, failure);
            return null;
        }
    }

    private void cache(@Nullable TextureIdentity identity, NativeImage image) {
        if (decoded == null || identity == null) {
            return;
        }
        try {
            decoded.put(identity, image);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Decoded model texture cache write failed for {}", identity, failure);
        }
    }

    static NativeImage decodeSource(ImageSource source) throws IOException {
        try (var image = source.open()) {
            return image.decode();
        }
    }

    private static long bytes(@Nullable NativeImage image) {
        return image == null ? 0 : CustomPBRTextureSet.uploadedBytes(image.getWidth(), image.getHeight());
    }

    private void requireOwned() {
        if (transferred) {
            throw new IllegalStateException("Prepared model texture set was already transferred");
        }
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Model texture preparation was cancelled");
        }
    }

    @Override
    public void close() {
        close(uv, "uv");
        close(normal, "normal");
        close(specular, "specular");
        uv = null;
        uvBc7 = null;
        normal = null;
        specular = null;
        specularBc7 = null;
        var reference = pinned;
        pinned = null;
        if (reference != null) {
            shared.release(reference);
        }
    }

    private void close(NativeImage image, String component) {
        if (image != null) {
            image.close();
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.IMAGE_FREED.report(trace, resourcePrefix + component);
        }
    }

    @FunctionalInterface
    interface Decoder {
        NativeImage decode(ImageSource source) throws IOException;
    }
}
