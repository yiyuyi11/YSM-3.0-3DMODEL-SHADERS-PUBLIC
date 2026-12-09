package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.info.type.PBRTextureType;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.Reference;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL42C;

/** Target-bound texture objects whose loads complete synchronously on the render owner. */
public final class CustomPBRTextureSet extends ResourceTexture implements PBRTextureSet {
    private static final String DEFAULT_PREFIX = "model-texture/";

    private final ImageSource source;
    /** The base's BC7 copy, read again when a reload finds the upload it made gone. */
    private final @Nullable Bc7TextureChunk.Source bc7Source;
    private final ModelResourceFailureGate failureGate;
    private final TextureIO textureIO;
    private final @Nullable ComponentTexture normal;
    private final @Nullable ComponentTexture specular;
    private final Map<PBRTextureType, AbstractTexture> pbrTextures;
    private NativeImage prepared;
    private @Nullable Bc7TextureChunk.Chain preparedBc7;
    /** Whether the last load uploaded the base as BC7. */
    private boolean bc7Uploaded;
    /**
     * Whether this set uploaded the specular map for the toon shader itself: 0 not, 1 uploaded (this set closes it), 2
     * failed.
     */
    private int toonSpecularState;
    private boolean closed;
    private boolean failedLoad;

    public CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure) {
        this(sources, Objects.requireNonNull(uv, "uv"), null, normal, specular, null, uvFailure, normalFailure,
            specularFailure, TextureIO.PRODUCTION, ResourceTrace.current(), DEFAULT_PREFIX);
    }

    public CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TraceContext trace, String resourcePrefix) {
        this(sources, Objects.requireNonNull(uv, "uv"), null, normal, specular, null, uvFailure, normalFailure,
            specularFailure, TextureIO.PRODUCTION, trace, resourcePrefix);
    }

    /**
     * A set whose base and specular map are each either decoded pixels or their BC7 copy ({@code uvBc7},
     * {@code specularBc7}); exactly one of each is given (of the specular map only when the sources have one).
     */
    public CustomPBRTextureSet(PBRImageSources sources, @Nullable NativeImage uv,
        @Nullable Bc7TextureChunk.Chain uvBc7, @Nullable NativeImage normal, @Nullable NativeImage specular,
        @Nullable Bc7TextureChunk.Chain specularBc7, ModelResourceFailureGate uvFailure,
        ModelResourceFailureGate normalFailure, ModelResourceFailureGate specularFailure, TraceContext trace,
        String resourcePrefix) {
        this(sources, uv, uvBc7, normal, specular, specularBc7, uvFailure, normalFailure, specularFailure,
            TextureIO.PRODUCTION, trace, resourcePrefix);
    }

    CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TextureIO textureIO) {
        this(sources, Objects.requireNonNull(uv, "uv"), null, normal, specular, null, uvFailure, normalFailure,
            specularFailure, textureIO, ResourceTrace.current(), DEFAULT_PREFIX);
    }

    CustomPBRTextureSet(PBRImageSources sources, @Nullable NativeImage uv, @Nullable Bc7TextureChunk.Chain uvBc7,
        @Nullable NativeImage normal, @Nullable NativeImage specular, @Nullable Bc7TextureChunk.Chain specularBc7,
        ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TextureIO textureIO) {
        this(sources, uv, uvBc7, normal, specular, specularBc7, uvFailure, normalFailure, specularFailure, textureIO,
            ResourceTrace.current(), DEFAULT_PREFIX);
    }

    private CustomPBRTextureSet(PBRImageSources sources, @Nullable NativeImage uv,
        @Nullable Bc7TextureChunk.Chain uvBc7, @Nullable NativeImage normal, @Nullable NativeImage specular,
        @Nullable Bc7TextureChunk.Chain specularBc7, ModelResourceFailureGate uvFailure,
        ModelResourceFailureGate normalFailure, ModelResourceFailureGate specularFailure, TextureIO textureIO,
        TraceContext trace, String resourcePrefix) {
        super(trace, resourcePrefix + "uv");
        Objects.requireNonNull(sources, "sources");
        if ((uv == null) == (uvBc7 == null)) {
            throw new IllegalArgumentException("Exactly one of the decoded base and its BC7 copy");
        }
        if (sources.specular() != null && (specular == null) == (specularBc7 == null)) {
            throw new IllegalArgumentException("Exactly one of the decoded specular map and its BC7 copy");
        }
        source = sources.uv();
        bc7Source = sources.uvBc7();
        prepared = uv;
        preparedBc7 = uvBc7;
        failureGate = Objects.requireNonNull(uvFailure, "uvFailure");
        this.textureIO = Objects.requireNonNull(textureIO, "textureIO");
        this.normal = sources.normal() == null ? null
            : new ComponentTexture(sources.normal(), null, Objects.requireNonNull(normal, "normal"), null,
                Objects.requireNonNull(normalFailure, "normalFailure"), textureIO, trace, resourcePrefix + "normal");
        this.specular = sources.specular() == null ? null
            : new ComponentTexture(sources.specular(), sources.specularBc7(), specular, specularBc7,
                Objects.requireNonNull(specularFailure, "specularFailure"), textureIO, trace,
                resourcePrefix + "specular");
        var textures = new EnumMap<PBRTextureType, AbstractTexture>(PBRTextureType.class);
        if (this.normal != null) {
            textures.put(PBRTextureType.NORMAL, this.normal);
        }
        if (this.specular != null) {
            textures.put(PBRTextureType.SPECULAR, this.specular);
        }
        pbrTextures = Collections.unmodifiableMap(textures);
    }

    @Override
    public void load(ResourceManager resourceManager) throws IOException {
        var pixels = prepared;
        prepared = null;
        var chain = preparedBc7;
        preparedBc7 = null;
        try {
            bc7Uploaded = load(source, pixels, chain, bc7Uploaded ? bc7Source : null, failureGate, this, textureIO);
        } catch (IOException failure) {
            failedLoad = true;
            if (pixels == null && chain == null)
                throw failure;
            // TextureManager would otherwise install its shared missing texture under this candidate's name.
            throw new UncheckedIOException(failure);
        } catch (RuntimeException | Error failure) {
            failedLoad = true;
            throw failure;
        }
    }

    public void loadPbr(ResourceManager resourceManager) throws IOException {
        try {
            if (normal != null) {
                normal.load(resourceManager);
            }
            if (specular != null) {
                specular.load(resourceManager);
            }
        } catch (IOException | RuntimeException | Error failure) {
            failedLoad = true;
            throw failure;
        }
    }

    public boolean failedLoad() {
        return failedLoad;
    }

    public @Nullable AbstractTexture getNormal() {
        return normal;
    }

    public @Nullable AbstractTexture getSpecular() {
        return specular;
    }

    /**
     * The specular map for the model's own toon shader. Publication uploads it already (registered beside the base
     * texture, or adopted by a shader pack's PBR loader), and that owner closes it, so this returns the uploaded map.
     * Only when it is not uploaded (a shader pack dropped its PBR textures) does this set upload it again (its BC7 copy
     * when the last upload was one, else decoded), owning that upload and closing it with itself.
     *
     * @return the uploaded map, or null without one or after its upload failed
     */
    public @Nullable AbstractTexture toonSpecular() {
        if (specular == null || closed) {
            return null;
        }
        if (specular.uploaded()) {
            return specular;
        }
        if (toonSpecularState == 2) {
            return null;
        }
        try {
            specular.load(null);
            toonSpecularState = 1;
        } catch (IOException | RuntimeException failure) {
            toonSpecularState = 2;
            ResourceDiagnostics.log("toon specular upload failed: {}", failure.toString());
            return null;
        }
        return specular;
    }

    @Override
    public Map<PBRTextureType, ? extends AbstractTexture> getPBRTextures() {
        return pbrTextures;
    }

    /** Releases objects that have not crossed a validated host ownership boundary. */
    public void closeUnregistered() {
        closeUnregistered(List.of());
    }

    public void closeUnregistered(Collection<? extends AbstractTexture> hostOwned) {
        Throwable failure = null;
        for (var texture : new AbstractTexture[] {normal, specular, this}) {
            if (texture == null || hostOwned.contains(texture))
                continue;
            try {
                texture.close();
            } catch (RuntimeException | Error next) {
                failure = appendFailure(failure, next);
            }
            try {
                texture.releaseId();
            } catch (RuntimeException | Error next) {
                failure = appendFailure(failure, next);
            }
        }
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
    }

    private static Throwable appendFailure(Throwable failure, Throwable next) {
        if (failure == null)
            return next;
        if (failure != next)
            failure.addSuppressed(next);
        return failure;
    }

    @Override
    public void close() {
        closed = true;
        prepared = close(prepared, textureIO, this);
        preparedBc7 = null;
        if (toonSpecularState == 1 && specular != null) {
            // Only the upload this set made itself; the registered or adopted one belongs to its host owner.
            specular.close();
            specular.releaseId();
        }
        super.close();
    }

    /**
     * The production upload's parameters, part of a shared texture's key: RGBA8 storage, {@link #mipLevels} generated
     * mip levels, nearest filtering and repeat wrap as the host leaves them (no setFilter).
     */
    public static final String UPLOAD_PROFILE =
        "rgba8;mips=min(" + TextureIO.MIP_LEVELS + ",log2);generated;nearest;repeat";
    /** The same for an image uploaded from its BC7 copy, whose mip levels the converter made (Bc7TextureChunk). */
    public static final String UPLOAD_PROFILE_BC7 =
        "bc7;mips=min(" + TextureIO.MIP_LEVELS + ",log2);prebuilt;nearest;repeat";

    /** Mip levels below the base that the production upload allocates for a texture of this size. */
    public static int mipLevels(int width, int height) {
        return Bc7TextureChunk.mipLevels(width, height);
    }

    /** Video memory of one texture after the production upload: RGBA8 over levels 0 to {@link #mipLevels}. */
    public static long uploadedBytes(int width, int height) {
        var bytes = 0L;
        var levels = mipLevels(width, height);
        for (var level = 0; level <= levels; level++) {
            bytes += (long)Math.max(1, width >> level) * Math.max(1, height >> level) * 4L;
        }
        return bytes;
    }

    /**
     * Uploads one texture: its BC7 copy when one is prepared or, on a reload after a BC7 upload, reads again; otherwise
     * its decoded pixels, decoded from the source when none are prepared.
     *
     * @param reread the BC7 copy to read again when nothing is prepared, or null
     * @return whether the texture uploaded as BC7
     */
    private static boolean load(ImageSource source, @Nullable NativeImage prepared,
        @Nullable Bc7TextureChunk.Chain chain, @Nullable Bc7TextureChunk.Source reread,
        ModelResourceFailureGate failureGate, ResourceTexture texture, TextureIO textureIO) throws IOException {
        if (chain == null && prepared == null && reread != null) {
            // A reload: the BC7 copy again, else the decoded image.
            try {
                chain = reread.read(() -> false);
            } catch (IOException | RuntimeException unavailable) {
                ResourceDiagnostics.log("BC7 model texture reload fell back to decoding: {}", unavailable.toString());
            }
        }
        if (chain == null) {
            load(source, prepared, failureGate, texture, textureIO);
            return false;
        }
        var previous = failureGate.failure().orElse(null);
        if (previous != null) {
            throw new IOException("Model texture component previously failed", previous);
        }
        try (var ignored = StorageTrace.use(texture.trace)) {
            textureIO.uploadBc7(texture, chain);
            texture.report(TextureTrace.UPLOADED);
        } catch (RuntimeException | Error error) {
            if (!(error instanceof Error)) {
                failureGate.fail(error);
            }
            TextureTrace.Failure.UPLOAD.report(texture.trace, texture.identity, error);
            throw error;
        }
        return true;
    }

    private static void load(ImageSource source, NativeImage prepared, ModelResourceFailureGate failureGate,
        ResourceTexture texture, TextureIO textureIO) throws IOException {
        var previous = failureGate.failure().orElse(null);
        if (previous != null) {
            var failure = new IOException("Model texture component previously failed", previous);
            try {
                close(prepared, textureIO, texture);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        NativeImage pixels = prepared;
        boolean uploading = prepared != null;
        try (var ignored = StorageTrace.use(texture.trace)) {
            if (pixels == null) {
                try (var image = source.open()) {
                    pixels = image.decode();
                }
                texture.report(TextureTrace.RELOAD_DECODE);
            }
            uploading = true;
            textureIO.upload(texture, pixels);
            texture.report(TextureTrace.UPLOADED);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException | Error error) {
            if (!(error instanceof Error)) {
                failureGate.fail(error);
            }
            if (uploading)
                TextureTrace.Failure.UPLOAD.report(texture.trace, texture.identity, error);
            else
                TextureTrace.decodeFailed(texture.trace, texture.identity, error);
            throw error;
        } finally {
            close(pixels, textureIO, texture);
        }
    }

    private static NativeImage close(NativeImage image, TextureIO textureIO, ResourceTexture texture) {
        if (image != null) {
            textureIO.close(image);
            texture.report(TextureTrace.IMAGE_FREED);
        }
        return null;
    }

    /**
     * Uploads a BC7 chain as it is: the levels TextureUtil.prepareImage would allocate, each from the converter's
     * blocks, and the filters NativeImage.upload sets for a mipmapped texture (nearest within a level).
     */
    static void uploadBc7Production(AbstractTexture texture, Bc7TextureChunk.Chain chain) {
        RenderSystem.assertOnRenderThreadOrInit();
        var levels = chain.levels();
        GlStateManager._bindTexture(texture.getId());
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, levels);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD, 0);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD, levels);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_LOD_BIAS, 0.0F);
        try {
            for (var level = 0; level <= levels; level++) {
                GL13C.nglCompressedTexImage2D(GL11.GL_TEXTURE_2D, level, GL42C.GL_COMPRESSED_RGBA_BPTC_UNORM,
                    Math.max(1, chain.width() >> level), Math.max(1, chain.height() >> level), 0,
                    chain.levelBytes(level), chain.levelAddress(level));
            }
        } finally {
            Reference.reachabilityFence(chain);
        }
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
            levels > 0 ? GL11.GL_NEAREST_MIPMAP_LINEAR : GL11.GL_NEAREST);
        GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
    }

    @FunctionalInterface
    interface TextureIO {
        /** Mip levels below the base: coarser levels would mix neighbouring atlas regions. */
        int MIP_LEVELS = Bc7TextureChunk.MIP_LEVELS;
        /**
         * With mipmaps: without them fine painted detail (lace, weave, pinstripes) showed whichever texel a pixel
         * centre hit and flickered into noise at a distance. Nearest within a level, so up close the texture looks as
         * before.
         */
        TextureIO PRODUCTION = (texture, pixels) -> {
            var levels = mipLevels(pixels.getWidth(), pixels.getHeight());
            TextureUtil.prepareImage(texture.getId(), levels, pixels.getWidth(), pixels.getHeight());
            pixels.upload(0, 0, 0, 0, 0, pixels.getWidth(), pixels.getHeight(), false, false, levels > 0, false);
            if (levels > 0) {
                org.lwjgl.opengl.GL30.glGenerateMipmap(org.lwjgl.opengl.GL11.GL_TEXTURE_2D);
            }
        };

        void upload(AbstractTexture texture, NativeImage pixels);

        /** Uploads an image's BC7 copy, mip levels included. */
        default void uploadBc7(AbstractTexture texture, Bc7TextureChunk.Chain chain) {
            uploadBc7Production(texture, chain);
        }

        default void close(NativeImage pixels) {
            pixels.close();
        }
    }

    private static final class ComponentTexture extends ResourceTexture {
        private final ImageSource source;
        /** The map's BC7 copy, read again when a reload finds the upload it made gone. */
        private final @Nullable Bc7TextureChunk.Source bc7Source;
        private final ModelResourceFailureGate failureGate;
        private final TextureIO textureIO;
        private NativeImage prepared;
        private @Nullable Bc7TextureChunk.Chain preparedBc7;
        /** Whether the last load uploaded the map as BC7. */
        private boolean bc7Uploaded;
        /** Whether this texture's GL name holds the uploaded map, from a successful load until its name is released. */
        private boolean uploaded;

        private ComponentTexture(ImageSource source, @Nullable Bc7TextureChunk.Source bc7Source,
            @Nullable NativeImage prepared, @Nullable Bc7TextureChunk.Chain preparedBc7,
            ModelResourceFailureGate failureGate, TextureIO textureIO, TraceContext trace, String identity) {
            super(trace, identity);
            this.source = source;
            this.bc7Source = bc7Source;
            this.prepared = prepared;
            this.preparedBc7 = preparedBc7;
            this.failureGate = failureGate;
            this.textureIO = textureIO;
        }

        boolean uploaded() {
            return uploaded;
        }

        @Override
        public void load(ResourceManager resourceManager) throws IOException {
            var pixels = prepared;
            prepared = null;
            var chain = preparedBc7;
            preparedBc7 = null;
            uploaded = false;
            bc7Uploaded = CustomPBRTextureSet.load(source, pixels, chain, bc7Uploaded ? bc7Source : null, failureGate,
                this, textureIO);
            uploaded = true;
        }

        @Override
        void released() {
            uploaded = false;
        }

        @Override
        public void close() {
            prepared = CustomPBRTextureSet.close(prepared, textureIO, this);
            preparedBc7 = null;
            super.close();
            if (ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.TEXTURE, this) != null) {
                report(TextureTrace.HOST_CLOSED);
            }
        }
    }
}
