package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.client.lod.MeshLodRuntime;
import com.elfmcys.ysm.client.model.locator.PlayerLocator;
import com.elfmcys.ysm.model.resource.client.PlayerModelVariant;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import com.elfmcys.ysm.model.resource.client.data.CommonAssetData;
import com.elfmcys.ysm.model.resource.client.SoundSource;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.model.resource.client.data.ModelRenderTargetBuildInput;
import com.elfmcys.ysm.model.resource.client.data.PlayerModelData;
import com.elfmcys.ysm.model.resource.client.data.ProjectileModelData;
import com.elfmcys.ysm.model.resource.client.data.RenderTargetData;
import com.elfmcys.ysm.model.resource.client.data.VehicleModelData;
import com.elfmcys.ysm.client.texture.GpuTextureFormats;
import com.elfmcys.ysm.client.texture.SharedModelTextures;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.AssetFileConstant;
import com.elfmcys.ysm.format.schema.file.AssetFileView;
import com.elfmcys.ysm.format.schema.file.Bc7TextureChunk;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.views.RenderTargetView;
import com.elfmcys.ysm.geckolib3.file.AnimationControllerFile;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.format.schema.model.ModelManifestLookup;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.util.FifoHashMap;
import com.elfmcys.ysm.util.ResourceTransaction;
import com.elfmcys.ysm.util.ProtoUtil;
import com.mojang.blaze3d.platform.NativeImage;
import us.hebi.quickbuf.ProtoSource;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import net.minecraft.client.player.AbstractClientPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * Builds the current Java model render target from a model container view.
 */
public final class ModelRenderTargetLoader implements AutoCloseable {
    private static final int CURRENT_RAW_UV_VERSION = 29;
    /** Longest wait of a warm job for a bake's cache write. */
    private static final long STORE_WAIT_NANOS = 30_000_000_000L;

    private final DefaultBuildStage buildStage;
    private final ConsumerStage consumerStage;
    private final BakeProfile bakeProfile;
    private final RenderTargetExpressionModuleFactory expressionModules;
    private final boolean pbrTexturesSupported;

    public ModelRenderTargetLoader(BakedModelCache bakedModels, RenderTargetExpressionModuleFactory expressionModules,
        ClientResourceScheduler scheduler, DefaultAnimationRuntime defaultAnimations) {
        this(bakedModels, expressionModules, scheduler, defaultAnimations, false);
    }

    public ModelRenderTargetLoader(BakedModelCache bakedModels, RenderTargetExpressionModuleFactory expressionModules,
        ClientResourceScheduler scheduler, DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported) {
        this(null, bakedModels, expressionModules, scheduler, defaultAnimations, pbrTexturesSupported);
    }

    public ModelRenderTargetLoader(RegionalBakeStores regions, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations) {
        this(regions, scheduler, defaultAnimations, false);
    }

    public ModelRenderTargetLoader(RegionalBakeStores regions, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported) {
        this(regions, regions.local().models(), regions.local().modules(), scheduler, defaultAnimations,
            pbrTexturesSupported);
    }

    private ModelRenderTargetLoader(RegionalBakeStores regions, BakedModelCache bakedModels,
        RenderTargetExpressionModuleFactory expressionModules, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported) {
        this.expressionModules = java.util.Objects.requireNonNull(expressionModules, "expressionModules");
        this.pbrTexturesSupported = pbrTexturesSupported;
        this.buildStage = new DefaultBuildStage(regions, bakedModels, expressionModules, scheduler, defaultAnimations);
        this.consumerStage = buildStage::build;
        this.bakeProfile = new BakeProfile(
            bakedModels.profileKey() + "/" + BakedAnimationCache.profileKey() + "/raw-uv-" + CURRENT_RAW_UV_VERSION);
    }

    public BakeProfile bakeProfile() {
        return bakeProfile;
    }

    public ExpressionBinding expressionBinding() {
        return expressionModules.expressionBinding();
    }

    public ExpressionBinding expressionBinding(Class<?> subjectType) {
        return expressionBinding(false, subjectType);
    }

    public ExpressionBinding expressionBinding(boolean defaultModel) {
        return expressionModules.expressionBinding(defaultModel);
    }

    public ExpressionBinding expressionBinding(boolean defaultModel, Class<?> subjectType) {
        if (subjectType == AbstractClientPlayer.class)
            return buildStage.playerBinding(defaultModel);
        return subjectType == null ? expressionBinding(defaultModel)
            : expressionModules.expressionBinding(defaultModel, subjectType);
    }

    public ExpressionBinding linkInterpreterBinding(boolean defaultModel, Class<?> subjectType) {
        return expressionModules.forDefaultModel(defaultModel)
            .linkInterpreterBinding(expressionBinding(defaultModel, subjectType));
    }

    public TextureSelection selectTexture(ModelFileView view, RenderTargetKey key) {
        var manifest = view.getManifest();
        var target = ModelManifestLookup.target(manifest, key.targetId());
        var name = ModelManifestLookup.chooseTexture(manifest, target, key.selectedTexture());
        var declared = target.textures().get(name);
        var components = pbrTexturesSupported || !hasPbr(declared) ? declared
            : declared.toBuilder().clearNormal().clearSpecular().build();
        return new TextureSelection(name, declared, components);
    }

    /** The declared texture controls geometry. The selected components control every texture read. */
    public record TextureSelection(String name, PBRTextureSetProto declared, PBRTextureSetProto components) {
    }

    /** A completed candidate transfers directly to the receiver, including when its Flight has already retired. */
    public Runnable load(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, boolean defaultModel, Object workOwner, Object detached, ModelResourceFailures failures,
        BiConsumer<LoadResult, Throwable> completion) {
        return load(cancelled, dispatch, content, key, null, defaultModel, workOwner, detached, failures, completion);
    }

    /** A remote caller supplies the same selection it used to prepare this content's chunks. */
    public Runnable load(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, @Nullable TextureSelection selection, boolean defaultModel, Object workOwner,
        Object detached, ModelResourceFailures failures, BiConsumer<LoadResult, Throwable> completion) {
        return load(cancelled, dispatch, content, key, selection, defaultModel, workOwner, detached, failures,
            new LoadTrace(System.nanoTime(), content.modelId().toString(),
                key.targetId() + "/" + key.selectedTexture(), key.purpose(), "direct"),
            completion);
    }

    /**
     * @param loadTrace this load's stage timings, logged as one INFO line when its target is published
     */
    public Runnable load(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, @Nullable TextureSelection selection, boolean defaultModel, Object workOwner,
        Object detached, ModelResourceFailures failures, LoadTrace loadTrace,
        BiConsumer<LoadResult, Throwable> completion) {
        Objects.requireNonNull(loadTrace, "loadTrace");
        try {
            requireActive(cancelled);
            var inputs = content.retainPreparationInputs();
            try {
                var request = loadRequest(inputs.content(), key, selection, defaultModel, failures, loadTrace);
                var retained = inputs.content();
                var stopped = new AtomicBoolean();
                BooleanSupplier inactive = () -> stopped.get() || cancelled.getAsBoolean();
                var withdraw = new AtomicReference<Runnable>();
                var interest = buildStage.prepare(request, retained, workOwner, detached, dispatch, (pin, failure) -> {
                    if (failure != null) {
                        inputs.close();
                        completeFailure(completion, failure);
                        return;
                    }
                    final ClientResourceScheduler.QueuedTask queued;
                    try {
                        queued = dispatch.enqueue(() -> {
                            final ModelCandidate candidate;
                            try (var ignored = StorageTrace.use(request.trace())) {
                                requireActive(inactive);
                                candidate = consumerStage.build(inactive, request, pin);
                            } catch (Throwable rejected) {
                                rejectBuild(completion, rejected, pin, inputs);
                                return;
                            }
                            inputs.close();
                            completion.accept(new LoadResult.Ready(candidate), null);
                        });
                    } catch (Throwable rejected) {
                        rejectBuild(completion, rejected, pin, inputs);
                        return;
                    }
                    Runnable cancelBuild = () -> {
                        if (queued.withdraw()) {
                            rejectBuild(completion, new CancellationException("Target build withdrawn"), pin, inputs);
                        }
                    };
                    withdraw.set(cancelBuild);
                    if (stopped.get())
                        cancelBuild.run();
                });
                return () -> {
                    stopped.set(true);
                    interest.run();
                    var cancelBuild = withdraw.get();
                    if (cancelBuild != null)
                        cancelBuild.run();
                };
            } catch (Throwable rejected) {
                inputs.close();
                throw rejected;
            }
        } catch (Throwable rejected) {
            completeFailure(completion, rejected);
            return () -> {
            };
        }
    }

    private LoadRequest loadRequest(ModelContent retained, RenderTargetKey key, @Nullable TextureSelection selection,
        boolean defaultModel, ModelResourceFailures failures, LoadTrace loadTrace) throws IOException {
        var representation = retained.representation();
        var view = representation.view();
        var target = view.requireRenderTarget(key.targetId());
        var texture = selection == null ? selectTexture(view, key) : selection;
        var images = view.getFileView().textureSources(retained.chunks(), texture.components());
        return new LoadRequest(representation, view, target, texture.declared(), images, key.targetId(), texture.name(),
            key.expressionBinding(), key.purpose(), defaultModel, failures, key.stateKey(), retained,
            ResourceTrace.current(), textureKey(view, texture.components()), loadTrace);
    }

    /**
     * Warm-only preparation for the preloader: makes sure the geometry cache holds the target's bakes (baking a miss and
     * waiting for its write) and prepares its texture set: each image the set uploads as a BC7 copy has that copy read
     * and verified (never decoded), every other image is decoded into the decoded-image cache. It first offers the
     * animation work to the same shared preparation as a foreground load of the same work owner, so a switch can join
     * it before geometry warming starts. Neither stage creates a render target or does GL work. With
     * {@code animationsOnly} it stops after the animation preparation (compiled expressions persisted, nothing baked or
     * decoded).
     */
    public CompletableFuture<WarmResult> warmAsync(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch,
        ModelContent content, RenderTargetKey key, Object workOwner, boolean animationsOnly) {
        var started = System.nanoTime();
        var result = new CompletableFuture<WarmResult>();
        final ModelContent.PreparationInputs inputs;
        try {
            requireActive(cancelled);
            inputs = content.retainPreparationInputs();
        } catch (IOException | RuntimeException failure) {
            result.completeExceptionally(failure);
            return result;
        }
        try {
            var queued = dispatch.enqueue(() -> {
                try {
                    BooleanSupplier stopped = () -> result.isCancelled() || cancelled.getAsBoolean();
                    requireActive(stopped);
                    var trace = new LoadTrace(System.nanoTime(),
                        inputs.content().representation().containerId().toString(), key.targetId(), key.purpose(),
                        "warm");
                    var request = loadRequest(inputs.content(), key, null, false, ModelResourceFailures.none(), trace);
                    long preparationStarted = System.nanoTime();
                    var cancelPreparation = buildStage.prepare(request, inputs.content(), workOwner, null, dispatch,
                        (pin, failure) -> {
                            if (failure != null) {
                                inputs.close();
                                result.completeExceptionally(failure);
                                return;
                            }
                            try (pin) {
                                requireActive(stopped);
                            } catch (Throwable rejected) {
                                inputs.close();
                                result.completeExceptionally(rejected);
                                return;
                            }
                            long preparationMs = (System.nanoTime() - preparationStarted) / 1_000_000L;
                            if (animationsOnly) {
                                inputs.close();
                                result.complete(
                                    new WarmResult(0, 0, 0, 0, 0, preparationMs, 0, 0, millisSince(started)));
                                return;
                            }
                            try {
                                dispatch.enqueue(() -> {
                                    try (inputs) {
                                        requireActive(stopped);
                                        var warmed = buildStage.warmNow(stopped, request, preparationMs, started);
                                        YesSteveModel.LOGGER.debug(
                                            "Model warm: container={} target={} animationMs={} bakeMs={} textureMs={} "
                                                + "elapsedMs={} bakes={} baked={} decoded={} bc7={} cached={}",
                                            request.representation().containerId(), key.targetId(),
                                            warmed.animationMs(), warmed.bakeMs(), warmed.textureMs(),
                                            warmed.elapsedMillis(), warmed.bakesChecked(), warmed.baked(),
                                            warmed.decoded(), warmed.bc7(), warmed.cached());
                                        result.complete(warmed);
                                    } catch (Throwable rejected) {
                                        result.completeExceptionally(rejected);
                                    }
                                });
                            } catch (RuntimeException rejected) {
                                inputs.close();
                                result.completeExceptionally(rejected);
                            }
                        });
                    result.whenComplete((ignored, failure) -> {
                        if (result.isCancelled())
                            cancelPreparation.run();
                    });
                } catch (Throwable failure) {
                    inputs.close();
                    result.completeExceptionally(failure);
                }
            });
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled() && queued.withdraw())
                    inputs.close();
            });
        } catch (RuntimeException rejected) {
            inputs.close();
            result.completeExceptionally(rejected);
        }
        return result;
    }

    private static void rejectBuild(BiConsumer<LoadResult, Throwable> completion, Throwable failure, AutoCloseable pin,
        ModelContent.PreparationInputs inputs) {
        try {
            pin.close();
        } catch (Throwable cleanup) {
            if (failure != cleanup)
                failure.addSuppressed(cleanup);
        } finally {
            inputs.close();
        }
        completeFailure(completion, failure);
    }

    private static void completeFailure(BiConsumer<LoadResult, Throwable> completion, Throwable cause) {
        if (cause instanceof Error) {
            completion.accept(null, cause);
            return;
        }
        if (cause instanceof RejectedExecutionException)
            cause = AssetLoadException.access("Model render target worker admission failed", cause);
        else if (!(cause instanceof AssetLoadException) && !(cause instanceof CancellationException))
            cause = AssetLoadException.content("Failed to prepare model render target", cause);
        completion.accept(failure(cause), null);
    }

    public static LoadResult.Failed failure(Throwable cause) {
        final ResourceFailure.Kind kind;
        if (cause instanceof CancellationException) {
            kind = ResourceFailure.Kind.TRANSIENT;
        } else if (cause instanceof AssetLoadException asset) {
            kind = asset.reason() == AssetLoadException.Reason.CONTENT ? ResourceFailure.Kind.DETERMINISTIC
                : ResourceFailure.Kind.TRANSIENT;
        } else {
            throw new IllegalArgumentException("Unclassified asset failure", cause);
        }
        return new LoadResult.Failed(new ResourceFailure(kind, cause));
    }

    private static StringDataProto readCommonStrings(BooleanSupplier cancelled, ModelFileView view,
        ChunkDataSource chunks) throws IOException {
        var common = view.getManifest().commonAssets();
        if (common.stringsBlobId() > 0) {
            return view.getCommon().readStringData(cancelled, chunks);
        }
        return null;
    }

    private static ChunkDataSource.ReadPhase openTargetInputs(BooleanSupplier cancelled, LoadRequest request,
        ChunkDataSource chunks) throws IOException {
        requireActive(cancelled);
        try {
            return chunks.openReadPhase();
        } catch (IOException | RuntimeException | Error failure) {
            reportTargetInputFailure(request, failure);
            throw failure;
        }
    }

    private static void reportTargetInputFailure(LoadRequest request, Throwable failure) {
        if (!(failure instanceof CancellationException)) {
            ResourceTrace.error(request.trace(), "target_input_load",
                request.representation().containerId() + "/" + request.targetId(), failure);
        }
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Model render target load was cancelled");
        }
    }

    static <T extends AutoCloseable> T publishCandidate(BooleanSupplier cancelled, ResourceTransaction resources,
        T candidate) {
        resources.commit();
        try {
            requireActive(cancelled);
            return candidate;
        } catch (RuntimeException | Error error) {
            try {
                candidate.close();
            } catch (Exception closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    @Override
    public void close() {
        buildStage.prepared.close();
    }

    private static void closeResources(AutoCloseable... resources) {
        Throwable failure = null;
        for (var resource : resources) {
            if (resource == null)
                continue;
            try {
                resource.close();
            } catch (Throwable cleanup) {
                if (failure == null)
                    failure = cleanup;
                else if (failure != cleanup)
                    failure.addSuppressed(cleanup);
            }
        }
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw new IllegalStateException("Failed to close render-target resources", failure);
    }

    public sealed interface LoadResult {
        enum Missing implements LoadResult {
            INSTANCE
        }

        record Ready(ModelCandidate candidate) implements LoadResult {
            public Ready {
                java.util.Objects.requireNonNull(candidate, "candidate");
            }
        }

        record Failed(ResourceFailure failure) implements LoadResult {
            public Failed {
                java.util.Objects.requireNonNull(failure, "failure");
            }
        }
    }

    /**
     * @param textureKey the texture set's content key for the shared texture table and the decoded-image cache, or null
     * @param loadTrace the load's stage timings (the fork's INFO line), beside upstream's trace context
     */
    record LoadRequest(ModelRepresentation representation, ModelFileView view, RenderTargetView target,
        PBRTextureSetProto textureProto, PBRImageSources textureSources, String targetId, String selectedTexture,
        ExpressionBinding expressionBinding, ModelResourcePurpose purpose, boolean defaultModel,
        ModelResourceFailures resourceFailures, RenderTargetKey.StateKey stateKey, ModelContent content,
        TraceContext trace, @Nullable TextureIdentity.SetKey textureKey, LoadTrace loadTrace) {
    }

    /**
     * What a warm-only preparation did.
     *
     * @param bakesChecked base geometry bakes the target uses
     * @param baked base or LOD bakes that were missing, now baked and stored
     * @param decoded images decoded into the decoded-image cache: those without a BC7 copy the set uploads (or every
     * image where the GPU does not sample BC7)
     * @param bc7 images the set uploads as their BC7 copy, read and verified (not decoded)
     * @param cached images the decoded-image cache held already
     * @param animationMs the wait for the shared animation preparation
     * @param bakeMs geometry: checking the bakes and baking the missing ones (a bake's base decode included when the
     * base uploads its BC7 copy)
     * @param textureMs reading and verifying BC7 copies, decoding images into the cache
     * @param elapsedMillis the whole warm, from its request
     */
    public record WarmResult(int bakesChecked, int baked, int decoded, int bc7, int cached, long animationMs,
        long bakeMs, long textureMs, long elapsedMillis) {
    }

    private static long millisSince(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }

    /**
     * The texture set's content key for sharing and the decoded-image cache, or null when an image has no usable chunk
     * identity. Where the GPU samples BC7, the base and the specular map upload the BC7 copies the container carries,
     * and the key names them.
     */
    static TextureIdentity.SetKey textureKey(ModelFileView view, PBRTextureSetProto texture) {
        return textureKey(view.getFileView(), texture, GpuTextureFormats.bc7());
    }

    /** @param bc7 whether the GPU samples BC7 */
    static TextureIdentity.SetKey textureKey(AssetFileView file, PBRTextureSetProto texture, boolean bc7) {
        var base = TextureIdentity.of(file, texture.uv());
        var normal = texture.hasNormal() ? TextureIdentity.of(file, texture.normalUnsafe()) : null;
        var specular = texture.hasSpecular() ? TextureIdentity.of(file, texture.specularUnsafe()) : null;
        if (base == null || texture.hasNormal() && normal == null || texture.hasSpecular() && specular == null) {
            return null;
        }
        return TextureIdentity.SetKey.of(base, bc7 ? bc7Hash(file, texture.uv()) : null, normal, specular,
            bc7 && specular != null ? bc7Hash(file, texture.specularUnsafe()) : null);
    }

    private static @Nullable Hash256 bc7Hash(AssetFileView file, ImageProto image) {
        var chunk = Bc7TextureChunk.find(file.getAssetView(), image.blobId());
        return chunk == null ? null : new Hash256(chunk.hash());
    }

    private record PreparationKey(Hash256 containerId, RenderTargetKey.StateKey stateKey, Object region) {
        @Override
        public String toString() {
            return containerId + "/" + stateKey.targetId() + "/" + stateKey.purpose() + "/" + stateKey.role();
        }
    }

    @FunctionalInterface
    private interface ConsumerStage {
        ModelCandidate build(BooleanSupplier cancelled, LoadRequest request,
            PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin) throws IOException;
    }

    private record PreparedSet(AnimationStore animationStore,
        DefaultAnimationRuntime.Source defaultSource) implements AutoCloseable {
        @Override
        public void close() {
            animationStore.close();
        }
    }

    private record PreparedTarget(ModelDataProto definition, PreparedSet main, PreparedSet arm,
        Map<String, DefaultAnimationRuntime.Source> defaultSources, TargetSoundResources sounds,
        Object identityToken) implements AutoCloseable {
        @Override
        public void close() {
            closeResources(arm, main, sounds);
        }
    }

    private static final class DefaultBuildStage {
        private final BakedModelCache bakedModels;
        private final RegionalBakeStores regions;

        private RenderTargetExpressionModuleFactory modules(ModelContent content) {
            return regions == null ? expressionModules : regions.forRegion(content.storageBinding().region()).modules();
        }

        private BakedModelCache models(ModelContent content) {
            return regions == null ? bakedModels : regions.forRegion(content.storageBinding().region()).models();
        }

        private final RenderTargetExpressionModuleFactory expressionModules;
        private final DefaultAnimationRuntime defaultAnimations;
        private final PreparedTargetCache<PreparationKey, PreparedTarget> prepared;
        private final SharedModelTextures sharedTextures = SharedModelTextures.INSTANCE;
        private final DecodedImageCache decodedImages = DecodedImageCache.production();
        private ExpressionBinding playerBinding;
        private ExpressionBinding defaultPlayerBinding;

        private DefaultBuildStage(RegionalBakeStores regions, BakedModelCache bakedModels,
            RenderTargetExpressionModuleFactory expressionModules, ClientResourceScheduler scheduler,
            DefaultAnimationRuntime defaultAnimations) {
            this.regions = regions;
            this.bakedModels = bakedModels;
            this.expressionModules = expressionModules;
            this.defaultAnimations = defaultAnimations;
            prepared = new PreparedTargetCache<>(scheduler);
        }

        private synchronized ExpressionBinding playerBinding(boolean defaultModel) {
            if (defaultModel) {
                if (defaultPlayerBinding == null)
                    defaultPlayerBinding = expressionModules.expressionBinding(true, AbstractClientPlayer.class);
                return defaultPlayerBinding;
            }
            if (playerBinding == null)
                playerBinding = expressionModules.expressionBinding(AbstractClientPlayer.class);
            return playerBinding;
        }

        private Runnable prepare(LoadRequest request, ModelContent content, Object workOwner, Object detached,
            ClientResourceScheduler.Dispatch dispatch,
            BiConsumer<PreparedTargetCache<PreparationKey, PreparedTarget>.Pin, Throwable> completion) {
            var key = new PreparationKey(request.representation().containerId(), request.stateKey(), models(content));
            return prepared.acquire(key, workOwner, detached, dispatch, () -> {
                var retained = content.retainPreparationInputs();
                return new PreparedTargetCache.Producer<PreparedTarget>() {
                    @Override
                    public PreparedTarget produce(BooleanSupplier cancelled) throws Exception {
                        var started = System.nanoTime();
                        try (var resources = new ResourceTransaction()) {
                            final ModelDataProto definition;
                            final long read;
                            final StringDataProto strings;
                            final TargetSoundResources sounds;
                            try (var phase = openTargetInputs(cancelled, request, retained.content().chunks())) {
                                try {
                                    definition = request.target().readDefinition(cancelled, phase);
                                    read = System.nanoTime();
                                    request.loadTrace().definition(read - started);
                                    strings = readCommonStrings(cancelled, request.view(), phase);
                                } catch (IOException | RuntimeException | Error failure) {
                                    reportTargetInputFailure(request, failure);
                                    throw failure;
                                }
                                sounds = resources
                                    .own(TargetSoundResources.prepare(cancelled, request.representation().identity(),
                                        request.view().getCommon().sounds(), phase, request.stateKey().role()));
                            }
                            request.loadTrace().commonPreparation(System.nanoTime() - read);
                            var result = prepareNow(cancelled, request, definition, strings, sounds);
                            request.loadTrace().preparation(System.nanoTime() - read);
                            resources.commit();
                            supersedeWhenCompiled(key, result);
                            return result;
                        }
                    }

                    @Override
                    public void close() {
                        retained.close();
                    }
                };
            }, completion);
        }

        /**
         * An interpreter-first preparation leaves the cache once the AOT artifacts of all its sets are in the expression
         * store, so the next load of its key (the consumers' handoff away from the provisional target) prepares on them.
         */
        private void supersedeWhenCompiled(PreparationKey key, PreparedTarget target) {
            var futures = new ArrayList<CompletableFuture<Void>>();
            for (var set : new PreparedSet[] {target.main(), target.arm()}) {
                var compiled = set == null ? null : set.animationStore().compiled();
                if (compiled != null)
                    futures.add(compiled);
            }
            if (!futures.isEmpty())
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .thenRun(() -> prepared.supersede(key, target));
        }

        private ModelCandidate build(BooleanSupplier cancelled, LoadRequest request,
            PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin) throws IOException {
            try (var ignored = request.loadTrace().bind()) {
                return buildNow(models(request.content()), cancelled, request.representation(), request.view(),
                    request.target(), request.textureProto(), request.textureSources(), request.targetId(),
                    request.selectedTexture(), pin.value(), pin, request.defaultModel(), request.resourceFailures(),
                    new ModelRenderTarget.StateIdentity(request.representation().identity(), request.stateKey(),
                        pin.value().identityToken()),
                    request.textureKey(), request.loadTrace());
            }
        }

        private PreparedTarget prepareNow(BooleanSupplier cancelled, LoadRequest request, ModelDataProto definition,
            StringDataProto strings, TargetSoundResources sounds) throws IOException {
            try (var resources = new ResourceTransaction()) {
                var started = System.nanoTime();
                var main = resources.own(prepareSet(cancelled, request, definition, strings, ExpressionSet.MAIN));
                var mainFinished = System.nanoTime();
                var arm = request.target().kind() == com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER
                    && request.purpose() == ModelResourcePurpose.FULL
                        ? resources.own(prepareSet(cancelled, request, definition, strings, ExpressionSet.FP_ARM))
                        : null;
                request.loadTrace().animationPreparation(mainFinished - started,
                    arm == null ? -1 : System.nanoTime() - mainFinished);
                var union = new java.util.HashSet<>(main.animationStore().roamingFields());
                if (arm != null)
                    union.addAll(arm.animationStore().roamingFields());
                if (union.size() > com.elfmcys.ysm.network.protocol.ProtocolLimits.MAX_ROAMING_VARIABLES)
                    throw AssetLoadException.content("Combined roaming layout exceeds wire capacity");
                var sources = new LinkedHashMap<String, DefaultAnimationRuntime.Source>();
                if (request.defaultModel()) {
                    sources.put(DefaultAnimationKey.domain(request.target().descriptor(), "main"),
                        main.defaultSource());
                    if (arm != null)
                        sources.put(DefaultAnimationKey.domain(request.target().descriptor(), "fp_arm"),
                            arm.defaultSource());
                }
                return publishCandidate(cancelled, resources,
                    new PreparedTarget(definition, main, arm, Map.copyOf(sources), sounds, new Object()));
            }
        }

        private PreparedSet prepareSet(BooleanSupplier cancelled, LoadRequest request, ModelDataProto definition,
            StringDataProto strings, ExpressionSet set) throws IOException {
            try (var resources = new ResourceTransaction()) {
                var local = set.select(definition);
                var domain = DefaultAnimationKey.domain(request.target().descriptor(), set.id());
                var defaults = request.defaultModel() ? null : defaultAnimations.borrowedSource(domain);
                if (!request.defaultModel() && defaults == null)
                    throw AssetLoadException.access("Default animation source is unavailable: " + domain);
                var settings = request.view().getMetadata().getSettings();
                var roaming = set == ExpressionSet.MAIN && request.purpose() == ModelResourcePurpose.FULL
                    ? new RenderTargetExpressionModuleFactory.MainRoaming(request.target().roamingFields(),
                        request.defaultModel() ? request.target().roamingFields()
                            : defaultAnimations.effectiveMain(
                                com.elfmcys.ysm.model.domain.PublishedModelId.model(request.content().modelId()),
                                request.target()))
                    : null;
                var factory = modules(request.content()).forDefaultModel(request.defaultModel());
                var store = resources
                    .own(factory.createStore(cancelled, request.representation().containerId(), request.targetId(), set,
                        request.expressionBinding(), local, strings, settings, ProtoUtil.serializeToArray(settings),
                        request.purpose(), request.view().getMetadata().expressionOptions(), roaming, defaults));
                DefaultAnimationRuntime.Source source;
                try (var preparation = store.prepare()) {
                    var binder = preparation.programBinder();
                    var fallback = defaults == null ? null
                        : preparation.borrowedAnimations(defaults.source().animations(), defaults.namespace());
                    var animations =
                        request.defaultModel()
                            ? BakedAnimationCache.bindResident(local.animationFiles().object2ObjectEntrySet(), binder,
                                (animation, bound) -> defaultAnimations.requireCurrent(request.target().descriptor(),
                                    set.id(), animation),
                                domain)
                            : preparation.animations(local.animationFiles().keySet());
                    var controllers = controllerFiles(local, binder);
                    var localEvents = new java.util.HashSet<String>();
                    if (strings != null)
                        strings.userFunctions().forEach(function -> localEvents.add(function.name()));
                    preparation.initialize(animations, fallback, controllers, strings, localEvents);
                    source = request.defaultModel()
                        ? new DefaultAnimationRuntime.Source(request.representation().containerId(), request.targetId(),
                            set, local, strings, preparation.animationInputs())
                        : null;
                }
                var result = new PreparedSet(store, source);
                resources.commit();
                return result;
            }
        }

        private ModelCandidate buildNow(BakedModelCache bakedModels, BooleanSupplier cancelled,
            ModelRepresentation representation, ModelFileView view, RenderTargetView target,
            PBRTextureSetProto textureProto, PBRImageSources textureSources, String targetId, String selectedTexture,
            PreparedTarget prepared, AutoCloseable preparedOwner, boolean defaultModel,
            ModelResourceFailures resourceFailures, ModelRenderTarget.StateIdentity stateIdentity,
            @Nullable TextureIdentity.SetKey textureKey, LoadTrace trace) throws IOException {
            try (var resources = new ResourceTransaction()) {
                resources.own(preparedOwner);
                try (var mainUse = prepared.main().animationStore().prepare();
                    var armUse = prepared.arm() == null ? null : prepared.arm().animationStore().prepare()) {
                    var definition = prepared.definition();
                    var soundResources = resources.own(prepared.sounds().acquire());
                    var textureResource = targetId + "/" + selectedTexture + "/";
                    var textures = resources.own(new PreparedTextureSet(textureSources, textureResource,
                        resourceFailures, PreparedTextureSet::decodeSource, textureKey, sharedTextures, decodedImages));
                    var textureHash = textureHash(view, textureProto.uv());
                    var store = prepared.main().animationStore();
                    final RenderTargetData targetData;
                    switch (target.kind()) {
                        case PLAYER -> {
                            var main = resources.own(bakeModel(bakedModels, representation,
                                targetId + "/" + selectedTexture + "/main", textureHash, geoModel(definition, "main"),
                                textures, target, textureProto, defaultModel));
                            var arm = prepared.arm() == null ? null
                                : resources.own(bakeModel(bakedModels, representation,
                                    targetId + "/" + selectedTexture + "/arm", textureHash, geoModel(definition, "arm"),
                                    textures, target, textureProto, defaultModel));
                            var animations = store.view(name -> resourceFailures.animation(targetId + "/main/" + name));
                            var firstPersonAnimations =
                                prepared.arm() == null ? AnimationStore.emptyView() : prepared.arm().animationStore()
                                    .view(name -> resourceFailures.animation(targetId + "/fp_arm/" + name));
                            var variants = new FifoHashMap<>(new String[] {selectedTexture},
                                new PlayerModelVariant[] {new PlayerModelVariant(main, arm)});
                            targetData = new PlayerModelData(variants, animations, firstPersonAnimations);
                        }
                        case PROJECTILE, VEHICLE -> {
                            var baked = resources.own(
                                bakeModel(bakedModels, representation, targetId + "/" + selectedTexture, textureHash,
                                    geoModel(definition, "main"), textures, target, textureProto, defaultModel));
                            var animations = store.view(name -> resourceFailures.animation(targetId + "/main/" + name));
                            targetData =
                                target.kind() == com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE
                                    ? new ProjectileModelData(baked, animations)
                                    : new VehicleModelData(baked, animations);
                        }
                        default -> throw AssetLoadException.content("Unsupported render target kind: " + target.kind());
                    }

                    var common = commonAssets(view, soundResources);
                    var armCommon = prepared.arm() == null ? null : commonAssets(view, soundResources);
                    var data = new ModelRenderTargetBuildInput(targetId, targetData, common, store, view.getMetadata(),
                        armCommon, prepared.arm() == null ? null : prepared.arm().animationStore(), preparedOwner,
                        prepared.defaultSources(), stateIdentity);
                    textures.prepare(cancelled);
                    trace.textures(textures.textureNanos(), textures.sourcesDescription());
                    final ModelRenderTarget targetResult;
                    try {
                        targetResult = resources.own(ModelRenderTargetAssembler.build(representation.modelId(), data));
                    } catch (java.io.UncheckedIOException error) {
                        throw AssetLoadException.access("Failed to close animation read phase: " + targetId,
                            error.getCause());
                    } catch (IllegalArgumentException error) {
                        throw AssetLoadException.content("Invalid assembled model render target: " + targetId, error);
                    }
                    return publishCandidate(cancelled, resources, new ModelCandidate(targetResult, textures, trace));
                }
            }
        }

        private static CommonAssetData commonAssets(ModelFileView view, TargetSoundResources soundResources)
            throws IOException {
            var sounds = new LinkedHashMap<String, SoundSource>();
            for (var entry : view.getCommon().sounds().entrySet()) {
                sounds.put(entry.getKey(), soundResources.bind(entry.getValue()));
            }
            return new CommonAssetData(sounds, soundResources);
        }

        private static Map<String, AnimationControllerFile> controllerFiles(ModelDataProto source,
            AnimationProtoMapper.ProgramBinder programBinder) throws IOException {
            var result = new LinkedHashMap<String, AnimationControllerFile>();
            if (!source.animationControllers().isEmpty()) {
                for (var entry : source.animationControllers().object2ObjectEntrySet()) {
                    try {
                        result.put(entry.getKey(),
                            AnimationProtoMapper.controllerFile(entry.getValue(), entry.getKey(), programBinder));
                    } catch (RuntimeException error) {
                        throw AssetLoadException.content("Invalid animation controller: " + entry.getKey(), error);
                    }
                }
            }
            return result;
        }

        /**
         * Bakes (or reads) one geometry. MeshLodRuntime calls this same method reflectively (nine parameters) for the
         * mesh LOD levels of a main geometry, under {@code <resource>#lod<N>}.
         */
        private GeoModel bakeModel(BakedModelCache bakedModels, ModelRepresentation representation, String resourceName,
            byte[] textureHash, GeoModelProto geo, BakedModelCache.TexturePixelsSupplier texturePixels,
            RenderTargetView target, PBRTextureSetProto textureProto, boolean defaultModel) throws IOException {
            var trace = LoadTrace.current();
            var started = System.nanoTime();
            GeoModel model;
            var hit = false;
            if (defaultModel) {
                model = BakedModelCache.bakeResident(geo, resourceName, texturePixels, CURRENT_RAW_UV_VERSION,
                    target.descriptor().settings().forceCulling(), false, hasPbr(textureProto), PlayerLocator.get());
            } else {
                model = bakedModels.loadExisting(representation.containerId(), resourceName, textureHash,
                    PlayerLocator.get());
                hit = model != null;
                if (model == null) {
                    model = bakedModels.bakeAndStore(representation.containerId(), resourceName, textureHash, geo,
                        texturePixels, CURRENT_RAW_UV_VERSION, target.descriptor().settings().forceCulling(), false,
                        hasPbr(textureProto), PlayerLocator.get()).model();
                }
            }
            if (trace != null) {
                trace.bake(hit, System.nanoTime() - started);
                trace.enterLod();
            }
            var lodStarted = System.nanoTime();
            try {
                // The mesh LOD levels of a main geometry bake through this same method under "<resource>#lod<N>".
                return MeshLodRuntime.afterBake(model, this, bakedModels, representation, resourceName, textureHash,
                    geo, texturePixels, target, textureProto, defaultModel);
            } finally {
                if (trace != null)
                    trace.exitLod(System.nanoTime() - lodStarted);
            }
        }

        /**
         * Ensures base and LOD bakes exist and warms the texture set (WarmTextures): BC7 copies read and verified, the
         * other images decoded into the shared decoded-image cache.
         *
         * @param started when the warm was requested
         */
        private WarmResult warmNow(BooleanSupplier cancelled, LoadRequest request, long animationMs, long started)
            throws IOException {
            var content = request.content();
            var representation = request.representation();
            var view = request.view();
            var target = request.target();
            var selectedTexture = request.selectedTexture();
            var textureProto = request.textureProto();
            // Resource name to geometry, as buildNow bakes them.
            var bakes = new LinkedHashMap<String, String>();
            var prefix = request.targetId() + "/" + selectedTexture;
            switch (target.kind()) {
                case PLAYER -> {
                    bakes.put(prefix + "/main", "main");
                    if (request.purpose() == ModelResourcePurpose.FULL)
                        bakes.put(prefix + "/arm", "arm");
                }
                case PROJECTILE, VEHICLE -> bakes.put(prefix, "main");
                default -> throw AssetLoadException.content("Unsupported render target kind: " + target.kind());
            }
            var bakedModels = models(content);
            var textureHash = textureHash(view, textureProto.uv());
            var baked = 0;
            try (var pixels = new WarmTextures(decodedImages, request.textureKey(), request.textureSources(),
                PreparedTextureSet::decodeSource)) {
                var bakeStarted = System.nanoTime();
                BakedModelCache.TexturePixelsSupplier uv = pixels::base;
                ModelDataProto definition = null;
                for (var bake : bakes.entrySet()) {
                    requireActive(cancelled);
                    var cached = bakedModels.isCached(representation.containerId(), bake.getKey(), textureHash);
                    if (cached && !"main".equals(bake.getValue()))
                        continue;
                    if (definition == null) {
                        try (var phase = content.chunks().openReadPhase()) {
                            definition = target.readDefinition(cancelled, phase);
                        }
                    }
                    var geo = geoModel(definition, bake.getValue());
                    if (!cached && ensureWarmBake(cancelled, request, bake.getKey(), textureHash, geo, uv))
                        baked++;
                    baked += MeshLodRuntime.warmLevels(geo, bake.getKey(),
                        (name, level) -> ensureWarmBake(cancelled, request, name, textureHash, level, uv));
                }
                // A decode a bake caused for the cache counts as texture time.
                var bakeNanos = System.nanoTime() - bakeStarted - pixels.textureNanos;
                pixels.warm(cancelled);
                return new WarmResult(bakes.size(), baked, pixels.decoded, pixels.bc7, pixels.cached, animationMs,
                    bakeNanos / 1_000_000L, pixels.textureNanos / 1_000_000L, millisSince(started));
            }
        }

        private boolean ensureWarmBake(BooleanSupplier cancelled, LoadRequest request, String name,
            byte[] textureHash, GeoModelProto geometry, BakedModelCache.TexturePixelsSupplier pixels)
            throws IOException {
            requireActive(cancelled);
            var cache = models(request.content());
            var containerId = request.representation().containerId();
            if (cache.isCached(containerId, name, textureHash))
                return false;
            var stored = cache.bakeAndStore(containerId, name, textureHash, geometry, pixels,
                CURRENT_RAW_UV_VERSION, request.target().descriptor().settings().forceCulling(), false,
                hasPbr(request.textureProto()), PlayerLocator.get());
            stored.model().close();
            awaitStored(cancelled, stored.write());
            requireActive(cancelled);
            if (!cache.isCached(containerId, name, textureHash))
                throw AssetLoadException.access("Geometry cache did not store " + name);
            return true;
        }

        /** Waits for a bake's cache write, so a load right after the warm job reads the bake instead of baking. */
        private static void awaitStored(BooleanSupplier cancelled,
            com.elfmcys.ysm.model.storage.DerivedStorageWork.Job write) {
            if (write == null)
                return;
            var deadline = System.nanoTime() + STORE_WAIT_NANOS;
            while (write.outcome() == null && !cancelled.getAsBoolean() && System.nanoTime() - deadline < 0)
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
        }

    }

    static GeoModelProto geoModel(ModelDataProto source, String name) throws IOException {
        for (var entry : source.geoModels().object2ObjectEntrySet()) {
            if (entry.getKey().equals(name)) {
                try {
                    return MeshLodRuntime.registerGeo(GeoModelProto.parseFrom(ProtoSource.newInstance(entry.getValue())),
                        source, name);
                } catch (IOException error) {
                    throw AssetLoadException.content("Invalid geo model named " + name, error);
                }
            }
        }
        throw AssetLoadException.content("Model data contains no geo model named " + name);
    }

    private static byte[] textureHash(ModelFileView view, ImageProto image) throws IOException {
        var chunk =
            view.getFileView().getAssetView().getChunkInfo(AssetFileConstant.BLOB_CHUNK_PREFIX + image.blobId());
        if (chunk == null || chunk.hash() == null || chunk.hash().length != Hash256.SIZE) {
            throw AssetLoadException.content("Texture chunk contains no content hash");
        }
        return chunk.hash();
    }

    private static boolean hasPbr(PBRTextureSetProto texture) {
        return texture.hasNormal() || texture.hasSpecular();
    }

    /**
     * A warm job's texture work. An image the set uploads as its BC7 copy (the key names the copy) has that copy read
     * and verified, never decoded; every other image is decoded into the decoded-image cache unless the cache holds it.
     * A missing bake needs the base's pixels as well (it reads their alpha): from the cache, or decoded and put there,
     * except when the base uploads its BC7 copy, whose bake decode stays out of the cache and counts as bake work.
     */
    static final class WarmTextures implements AutoCloseable {
        private final DecodedImageCache cache;
        private final @Nullable TextureIdentity.SetKey key;
        private final PBRImageSources sources;
        private final PreparedTextureSet.Decoder decoder;
        private NativeImage base;
        /** Whether the base pixels came from the cache or went into it. */
        private boolean baseCached;
        int decoded;
        int bc7;
        int cached;
        long textureNanos;

        WarmTextures(DecodedImageCache cache, @Nullable TextureIdentity.SetKey key, PBRImageSources sources,
            PreparedTextureSet.Decoder decoder) {
            this.cache = cache;
            this.key = key;
            this.sources = sources;
            this.decoder = decoder;
        }

        /** The base image for a bake, borrowed until close. */
        NativeImage base() throws IOException {
            if (base != null) {
                return base;
            }
            var identity = key == null || !cache.enabled() ? null : key.base();
            var forCache = identity != null && !(key.bc7Base() != null && sources.uvBc7() != null);
            var started = System.nanoTime();
            var hit = identity == null ? null : cache.get(identity);
            if (hit != null) {
                base = hit;
                baseCached = true;
                if (forCache) {
                    cached++;
                }
            } else {
                base = decoder.decode(sources.uv());
                if (forCache) {
                    decoded++;
                    cache.putPrefetched(identity, base);
                    baseCached = true;
                }
            }
            if (forCache) {
                textureNanos += System.nanoTime() - started;
            }
            return base;
        }

        /** Reads and verifies the BC7 copies the set uploads and puts its other images into the cache. */
        void warm(BooleanSupplier cancelled) throws IOException {
            if (key == null) {
                return;
            }
            image(cancelled, sources.uv(), key.base(), sources.uvBc7(), key.bc7Base(), true);
            if (key.normal() != null) {
                image(cancelled, Objects.requireNonNull(sources.normal()), key.normal(), null, null, false);
            }
            if (key.specular() != null) {
                image(cancelled, Objects.requireNonNull(sources.specular()), key.specular(), sources.specularBc7(),
                    key.bc7Specular(), false);
            }
        }

        private void image(BooleanSupplier cancelled, ImageSource source, TextureIdentity identity,
            @Nullable Bc7TextureChunk.Source copy, @Nullable Hash256 keyedCopy, boolean isBase) throws IOException {
            requireActive(cancelled);
            var started = System.nanoTime();
            try {
                if (copy != null && keyedCopy != null && verified(copy, cancelled)) {
                    bc7++;
                    return;
                }
                if (!cache.enabled()) {
                    return;
                }
                if (isBase && base != null) {
                    // A bake took the base already; when it was decoded for the bake only, the load needs it now.
                    if (!baseCached) {
                        cache.putPrefetched(identity, base);
                        baseCached = true;
                        decoded++;
                    }
                    return;
                }
                if (cache.contains(identity)) {
                    cached++;
                    return;
                }
                try (var image = decoder.decode(source)) {
                    decoded++;
                    cache.putPrefetched(identity, image);
                }
            } finally {
                textureNanos += System.nanoTime() - started;
            }
        }

        /** Reads a BC7 copy as the load will (hash, header, every mip level's size); false when it is unreadable. */
        private static boolean verified(Bc7TextureChunk.Source copy, BooleanSupplier cancelled) {
            try {
                copy.read(cancelled);
                return true;
            } catch (CancellationException cancellation) {
                throw cancellation;
            } catch (IOException | RuntimeException unreadable) {
                YesSteveModel.LOGGER.warn("BC7 copy of a model texture is unreadable; warming the decoded image instead",
                    unreadable);
                return false;
            }
        }

        @Override
        public void close() {
            if (base != null) {
                base.close();
                base = null;
            }
        }
    }

    public static final class ModelCandidate implements AutoCloseable {
        private final ModelRenderTarget target;
        private final PreparedTextureSet textures;
        private final @Nullable LoadTrace trace;
        private final AtomicBoolean closed = new AtomicBoolean();
        private boolean published;
        private HostTexturePublisher.PublishedTextureBinding binding;

        ModelCandidate(ModelRenderTarget target, PreparedTextureSet textures) {
            this(target, textures, null);
        }

        ModelCandidate(ModelRenderTarget target, PreparedTextureSet textures, @Nullable LoadTrace trace) {
            this.target = java.util.Objects.requireNonNull(target, "target");
            this.textures = textures;
            this.trace = trace;
        }

        static ModelCandidate testing(ModelRenderTarget target) {
            return new ModelCandidate(target, null);
        }

        public ModelRenderTarget publish() throws Exception {
            return publish(HostTexturePublisher.production());
        }

        ModelRenderTarget publish(HostTexturePublisher publisher) throws Exception {
            if (closed.get() || published) {
                throw new IllegalStateException("Model candidate is no longer publishable");
            }
            if (textures == null) {
                published = true;
                return target;
            }
            var binding = publisher.publish(textures);
            try {
                target.adoptTexture(binding.base(), binding);
            } catch (Throwable error) {
                binding.close();
                throw error;
            }
            this.binding = binding;
            published = true;
            return target;
        }

        /** The published target's video memory, for the cache's budget; none for a target without textures. */
        java.util.List<HostTexturePublisher.TextureCharge> charges() {
            return binding == null ? java.util.List.of() : binding.charges();
        }

        /** Logs the load's trace once the target is published. */
        void tracePublished(long publishNanos) {
            if (trace != null && published) {
                trace.published(publishNanos, binding == null ? 0 : binding.uploadedBytes(),
                    binding == null ? 0 : binding.gpuBytes());
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeResources(textures, target);
        }

        void reject(java.util.function.Consumer<ModelRenderTarget> rejectedTargetCloser) {
            if (textures == null) {
                if (closed.compareAndSet(false, true)) {
                    rejectedTargetCloser.accept(target);
                }
            } else {
                close();
            }
        }
    }
}
