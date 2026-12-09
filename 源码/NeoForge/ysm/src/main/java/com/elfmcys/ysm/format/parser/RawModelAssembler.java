package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.format.parser.pojo.controller.AnimationControllerFile;
import com.elfmcys.ysm.format.parser.pojo.manifest.ModelManifest;
import com.elfmcys.ysm.format.parser.pojo.manifest.metadata.ModelAuthor;
import com.elfmcys.ysm.format.parser.pojo.manifest.metadata.ModelMetadata;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.PBRTextureSet;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.PlayerModelFiles;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.ReplacedModelFiles;
import com.elfmcys.ysm.format.parser.pojo.manifest.settings.ModelProperties;
import com.elfmcys.ysm.format.media.SoundMediaGeneration;
import com.elfmcys.ysm.format.media.SupportedAudioProbe;
import com.elfmcys.ysm.format.parser.pojo.model.GeoModel;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.common.SoundProto;
import com.elfmcys.ysm.proto.mixel.common.StringPairProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.LanguageFileProto;
import com.elfmcys.ysm.util.Closeable;
import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.util.ResourceTransaction;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.WritableByteChannel;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.function.Consumer;

final class RawModelAssembler implements Closeable {
    private static final String MANIFEST_FILE_NAME = "ysm.json";

    static final String[] PLAYER_MAIN_ANIMATION_TYPES = {"main", "arm", "fp_arm", "extra", "tac", "carryon", "parcool",
        "swem", "slashblade", "tlm", "immersive_melodies", "irons_spell_books"};

    private final Gson gson = new Gson();
    private final MolangFrontend frontend;
    private final RawModelSource source;
    private final boolean dryRun;
    private final DefaultAnimationFilter defaultAnimationFilter;
    private final boolean recompressImages;
    @Nullable
    private final Path dstDir;
    @Nullable
    private final WritableByteChannel memoryOutput;
    @Nullable
    private final ModelFileWriter writer;
    @Nullable
    private final RawImageCompressor imageCompressor;
    private final List<RawModelDiagnostic> diagnostics = new ArrayList<>();
    private final java.util.Map<String, HumanoidImport> humanoids = new java.util.HashMap<>();
    private final java.util.Set<String> capturedHumanoids = new java.util.HashSet<>();
    /** Work on built humanoid imports that runs beside this thread ({@link #startHumanoidStages}). */
    private final ConversionStages stages = new ConversionStages();
    /** The started stages of each humanoid model file, by normalized path. */
    private final java.util.Map<String, HumanoidStages> humanoidStages = new java.util.HashMap<>();
    /**
     * Shipped animation files by path and generated sets by import, each parsed once (the motion steps of
     * writePlayerModel each read them): kept as parsed, every caller gets its own copy ({@link #shippedJson},
     * {@link #generatedJson}).
     */
    private final java.util.Map<String, com.google.gson.JsonElement> shippedJson = new java.util.HashMap<>();
    private final java.util.Map<HumanoidImport, com.google.gson.JsonElement> generatedJson =
        new java.util.IdentityHashMap<>();

    private ModelProperties activeProperties;
    private String originVer = ModelOriginVersion.CURRENT_RELEASE;
    private boolean historicalInstructions;

    void originVer(String version) {
        originVer = Objects.requireNonNull(version, "originVer");
    }

    RawModelAssembler(RawModelSource source, @Nullable Path dstDir, boolean dryRun,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages) {
        this(source, dstDir, dryRun, defaultAnimationFilter, recompressImages, MolangFrontend.memoizing());
    }

    RawModelAssembler(RawModelSource source, @Nullable Path dstDir, boolean dryRun,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages, MolangFrontend frontend) {
        this.source = Objects.requireNonNull(source, "source");
        this.frontend = Objects.requireNonNull(frontend, "frontend");
        this.dryRun = dryRun;
        this.defaultAnimationFilter = Objects.requireNonNull(defaultAnimationFilter, "defaultAnimationFilter");
        this.recompressImages = recompressImages;
        this.dstDir = dryRun ? null : Objects.requireNonNull(dstDir, "dstDir");
        this.memoryOutput = null;
        this.writer = dryRun ? null : new ModelFileWriter();
        this.imageCompressor = dryRun || !recompressImages ? null : new RawImageCompressor();
    }

    RawModelAssembler(RawModelSource source, WritableByteChannel memoryOutput,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages, MolangFrontend frontend) {
        this.source = Objects.requireNonNull(source, "source");
        this.frontend = Objects.requireNonNull(frontend, "frontend");
        this.dryRun = false;
        this.defaultAnimationFilter = Objects.requireNonNull(defaultAnimationFilter, "defaultAnimationFilter");
        this.recompressImages = recompressImages;
        this.dstDir = null;
        this.memoryOutput = Objects.requireNonNull(memoryOutput, "memoryOutput");
        this.writer = new ModelFileWriter();
        this.imageCompressor = recompressImages ? new RawImageCompressor() : null;
    }

    Result parse() {
        try {
            var sourceManifest = readManifest();
            activeProperties = sourceManifest.properties;
            if (activeProperties.originVer != null && !activeProperties.originVer.isBlank()) {
                originVer = activeProperties.originVer;
            }
            historicalInstructions = ModelOriginVersion.hasMajorVersionBelow3(originVer);

            var manifest = dryRun ? null : ManifestProto.newBuilder();
            var targets = new ArrayList<TargetPayload>();
            writePlayerModel(targets, sourceManifest.files.player, sourceManifest.properties);
            var info = ModelInfoBuilder.buildInfo(!dryRun, sourceManifest, this::readImageBlob, frontend,
                this::reportMolangSyntax);
            writeReplacedModels(targets, sourceManifest);
            try (var common = writeCommonAssets(info, sourceManifest)) {
                writeContainerImages(info, sourceManifest.properties);

                var declared = sourceManifest.declaredModelId();
                var modelHash = declared == null ? ModelId.fromHash(new Hash256(source.aggregateHash())) : declared;
                if (dryRun) {
                    return new Result(modelHash, null, List.copyOf(diagnostics), originVer);
                }
                var hashId = ModelHashing.blake3(modelHash.bytes()).toString();
                ModelInfoBuilder.setProperties(Objects.requireNonNull(info, "info"), sourceManifest.properties,
                    originVer, modelHash);
                var modelInfo = info.build();
                Objects.requireNonNull(manifest, "manifest").setInfo(modelInfo);
                // Process complete targets here so the VFS read order still defines the same source identity.
                for (var target : targets) {
                    var fields = RoamingFieldsClosure.selfMain(target.id(), target.definition(), common.strings(),
                        modelInfo.settings());
                    manifest.addRenderTargets(target.descriptor().addAllRoamingFields(fields).build());
                }
                installSounds(manifest, common);
                writer().setManifest(manifest.build());
                if (memoryOutput != null) {
                    writer().write(memoryOutput);
                    return new Result(modelHash, null, List.copyOf(diagnostics), originVer);
                }
                Files.createDirectories(Objects.requireNonNull(dstDir, "dstDir"));
                var output = dstDir.resolve(hashId + ".mxc");
                try (var channel = StorageFileChannel.open(output, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    writer().write(channel);
                }
                return new Result(modelHash, output, List.copyOf(diagnostics), originVer);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ModelManifest readManifest() throws IOException {
        var manifest =
            source.readJson(MANIFEST_FILE_NAME, "manifest", gson, ModelManifest.class, false).orElseGet(() -> {
                try {
                    var humanoid = mainHumanoidFile();
                    return humanoid != null ? humanoidManifest(humanoid) : LegacyManifestBuilder.build(source, gson);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        manifest.normalize();
        manifest.declaredModelId();
        return manifest;
    }

    /**
     * A directory with root-level humanoid model files (.vrm, .pmx, .pmd, .xps, .mesh, .mesh.ascii) and no legacy
     * main.json is a model of its largest one: MMD downloads ship weapons and props as smaller sibling models. Ties go
     * to the first name in order, so the choice never depends on listing order.
     */
    @Nullable
    private String mainHumanoidFile() throws IOException {
        if (source.hasFile("main.json")) {
            return null;
        }
        var found = new ArrayList<String>();
        for (var extension : HumanoidImport.EXTENSIONS) {
            source.collectFileNames("", extension, false, (name, path) -> found.add(path));
        }
        found.sort(Comparator.naturalOrder());
        String main = null;
        var mainSize = -1L;
        for (var path : found) {
            var size = source.fileSize(path);
            if (size > mainSize) {
                main = path;
                mainSize = size;
            }
        }
        return main;
    }

    private ModelManifest humanoidManifest(String path) throws IOException {
        var manifest = new ModelManifest();
        manifest.files.player = new PlayerModelFiles();
        manifest.files.player.model.put("main", path);
        manifest.files.player.model.put("arm", path);
        // The specular map gives shader packs (and the toon shader) per-surface smoothness, metal and scattering.
        var textures = new PBRTextureSet(path);
        textures.specular = path;
        manifest.files.player.texture.add(textures);
        // Generated finger and eye animations; every other animation is borrowed from the defaults by name.
        manifest.files.player.animation.put("main", path);
        manifest.files.player.animation.put("fp_arm", path);
        if (!dryRun) {
            var meta = humanoid(path, "model").metadata();
            manifest.metadata = new ModelMetadata();
            manifest.metadata.name = meta.name().isBlank() ? removeExtension(baseName(path)) : meta.name();
            if (!meta.license().isBlank()) {
                manifest.metadata.license.type = meta.license();
            }
            for (var author : meta.authors()) {
                manifest.metadata.authors.add(new ModelAuthor(author));
            }
        }
        return manifest;
    }

    /**
     * Imports a humanoid model file once per assembly; every use still reads the file so it enters the source hash.
     * Textures it references resolve relative to its directory and enter the hash as well. The import parses its own
     * copy of the model file ({@link #owned}): the catalog converts a model folder straight over its Directory, whose
     * reads lend one reused buffer, so the texture reads made while parsing overwrote (or freed) the model bytes still
     * being parsed: random "PMX text length out of range" failures and textures swapped between materials.
     */
    private HumanoidImport humanoid(String path, String type) throws IOException {
        var data = source.readFile(path, type, true).orElseThrow();
        var key = normalizePath(path);
        addImporterIdentity(key);
        var cached = humanoids.get(key);
        if (cached == null) {
            cached = HumanoidImport.load(key, owned(data), referencedFile(key, true));
            humanoids.put(key, cached);
        }
        return cached;
    }

    /**
     * A heap copy of a file the source lent (the lent buffer is reused by the source's next read). Heap, not direct:
     * garbage direct buffers hold native memory until a collection the heap itself may not need for a long time.
     */
    private static ByteBuffer owned(NativeBuffer lent) {
        var bytes = lent.nio();
        return ByteBuffer.allocate(bytes.remaining()).order(bytes.order()).put(bytes.duplicate()).flip();
    }

    /**
     * The capture pass reads what the conversion of a humanoid model file will read, so the captured source holds its
     * external textures and humanoid.json; images are read but not decoded.
     */
    private void captureHumanoid(String path) throws IOException {
        var key = normalizePath(path);
        if (!capturedHumanoids.add(key)) {
            return;
        }
        var data = source.readFile(path, "model", true).orElseThrow();
        addImporterIdentity(key);
        HumanoidImport.readReferences(key, owned(data), referencedFile(key, false));
    }

    /**
     * A humanoid model's skeleton, animations and physics are generated, so the importer revision is part of its
     * identity: a changed importer converts the model again instead of reusing a conversion cached under the same mod
     * version.
     */
    private void addImporterIdentity(String key) {
        source.addIdentity("importer", key,
            ("humanoid " + HumanoidImport.REVISION).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    /**
     * Resolves files a humanoid model references relative to its directory, reading them into the source hash. The
     * capture pass gets contents only of the NPR sidecar, which it parses for the PNG files it names. Contents are
     * {@link #owned} copies: the importer holds one file (the sidecar) while it reads others.
     */
    private HumanoidImport.TextureResolver referencedFile(String modelKey, boolean contents) {
        var slash = modelKey.lastIndexOf('/');
        var directory = slash >= 0 ? modelKey.substring(0, slash) : "";
        return relative -> {
            var found = source.findFile(joinPath(directory, relative));
            if (found.isEmpty()) {
                return null;
            }
            var data = source.readFile(found.get(), "texture", false);
            return contents || relative.equals(EndfieldNprPackage.SIDECAR)
                ? data.map(RawModelAssembler::owned).orElse(null) : null;
        };
    }

    private void writePlayerModel(List<TargetPayload> targets, PlayerModelFiles files, ModelProperties properties)
        throws IOException {
        if (files == null) {
            throw new IOException("Missing player model files");
        }
        var mainPath = files.model.get("main");
        if (!dryRun && HumanoidImport.isHumanoidFile(mainPath)) {
            startHumanoidStages(mainPath, files);
        }
        var main = readGeoModel(Objects.requireNonNull(mainPath, "Missing main model path"), true, false).orElse(null);
        var arm = readGeoModel(Objects.requireNonNull(files.model.get("arm"), "Missing arm model path"), true, true)
            .orElse(null);
        var playerData = dryRun ? null : ModelDataProto.newBuilder();

        if (!dryRun) {
            Objects.requireNonNull(playerData, "playerData").putGeoModels("main",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(main, "main").model)));
            playerData.putGeoModels("arm",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(arm, "arm").model)));
            // A VRM's endfield_npr package rides in the player data blob, so clients get it with the model
            // (YSM itself only reads the "main" and "arm" geometry entries).
            if (HumanoidImport.isHumanoidFile(mainPath)) {
                var npr = humanoid(mainPath, "model").nprPackage();
                if (npr != null) {
                    playerData.putGeoModels(EndfieldNprPackage.GEO_KEY, ByteBuffer.wrap(npr));
                }
                // Geometric LOD levels of the main mesh (MeshLod), baked by the patched client as siblings of "main".
                var lod = MeshLod.encode(meshLod(mainPath));
                if (lod != null) {
                    playerData.putGeoModels(MeshLod.GEO_KEY, ByteBuffer.wrap(lod));
                }
            }

            if (properties.heightScale == 0.7f && main.heightScale != 0.7f) {
                properties.heightScale = main.heightScale;
            }
            if (properties.widthScale == 0.7f && main.widthScale != 0.7f) {
                properties.widthScale = main.widthScale;
            }
        }

        var defaultTexture = properties.defaultTexture;

        // User animation overlays beside an imported humanoid model file (AnimationOverlay), by animation set.
        var overlays = new java.util.HashMap<String, AnimationOverlay.File>();
        if (HumanoidImport.isHumanoidFile(files.model.get("main"))) {
            for (var overlay : AnimationOverlay.find(source, normalizePath(files.model.get("main")))) {
                overlays.put(overlay.set(), overlay);
            }
        }
        for (var animationType : PLAYER_MAIN_ANIMATION_TYPES) {
            var path = files.animation.get(animationType);
            var overlay = overlays.get(animationType);
            if (path != null || overlay != null) {
                var animation = path == null ? null
                    : HumanoidImport.isHumanoidFile(path) && !dryRun ? humanoidAnimation(path, animationType)
                        : readAnimation(path, true).orElse(null);
                // The rule clips a repair changed: the shipped overlay's earlier copies of them give way below.
                java.util.Map<String, java.util.Set<String>> repaired = java.util.Map.of();
                if (animationType.equals("main") && path != null && animation != null && !dryRun
                    && HumanoidImport.isHumanoidFile(files.model.get("main"))) {
                    // freeRun first: the transitions may put today's run in place of the shipped one.
                    animation = freeRun(animation, path, files.model.get("main"));
                    // The HumanMega arms before the transitions: those hand off to the stances it puts in place.
                    animation = humanMega(animation, path, files.model.get("main"));
                    animation = locoTransitions(animation, path, files.model.get("main"));
                    animation = slowWalk(animation, path, files.model.get("main"));
                    animation = tacReference(animation, path, files.model.get("main"));
                    animation = proneGunStyle(animation, path, files.model.get("main"));
                    animation = earlierClips(animation, path, files.model.get("main"));
                    animation = idleBreeze(animation, path, files.model.get("main"));
                    // The steps above shared one parse of the shipped and the generated set; nothing reads them now.
                    shippedJson.clear();
                    generatedJson.clear();
                    // The default motion clips (stage clips and the shipped models' overlay forms) where the model
                    // has not its own; its overlay below still applies over them.
                    var rules = motionRules(mainPath);
                    repaired = rules.repaired();
                    animation = ImportMotionDefaults.apply(animation, humanoid(mainPath, "model"), rules, source, path,
                        frontend, this::reportMolangSyntax);
                }
                if (overlay != null) {
                    animation = overlayAnimation(animation, overlay, repaired);
                }
                if (!dryRun) {
                    animation = filterAnimations(com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER,
                        List.of(), animationType, Objects.requireNonNull(animation, "animation"));
                    if (animation.animations().isEmpty()) {
                        continue;
                    }
                    Objects.requireNonNull(playerData, "playerData").putAnimationFiles(animationType,
                        Objects.requireNonNull(animation, "animation"));
                }
            }
        }

        for (var controllerFile : files.animationControllers) {
            var controller = readAnimationController(controllerFile);
            if (!dryRun) {
                var name = fileNameWithoutExtension(controllerFile);
                Objects.requireNonNull(playerData, "playerData").putAnimationControllers(name,
                    Objects.requireNonNull(controller, "controller"));
            }
        }
        var player = dryRun ? null : RenderTargetProto.newBuilder().setTargetId("player")
            .setKind(com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER);
        for (var texture : files.texture) {
            var textureSet = readTextureSet(texture);
            if (!dryRun) {
                var textureName = textureName(texture.uv);
                if (defaultTexture.isEmpty()) {
                    defaultTexture = textureName;
                    properties.defaultTexture = textureName;
                }
                Objects.requireNonNull(player, "player").putTextures(textureName,
                    Objects.requireNonNull(textureSet, "textureSet"));
            }
        }

        if (!dryRun) {
            var definition = Objects.requireNonNull(playerData, "playerData").build();
            Objects.requireNonNull(player, "player").setSettings(ModelInfoBuilder.modelSettings(properties))
                .setStats(Objects.requireNonNull(main, "main").stats.toProto())
                .setBlobId(writer().addProtoBlob(definition, 16));
            targets.add(new TargetPayload(RenderTargetIds.PLAYER, player, definition));
        }
    }

    @SuppressWarnings("deprecation")
    private void writeReplacedModels(List<TargetPayload> targets, ModelManifest sourceManifest) throws IOException {
        var projectileIndex = 0;
        for (var model : sourceManifest.files.projectiles.list) {
            writeReplacedModel(targets, model, "projectile/%04d".formatted(projectileIndex++),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE);
        }
        if (sourceManifest.files.arrow != null) {
            writeReplacedModel(targets, sourceManifest.files.arrow, "projectile/%04d".formatted(projectileIndex),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE);
        }
        var vehicleIndex = 0;
        for (var model : sourceManifest.files.vehicles.list) {
            writeReplacedModel(targets, model, "vehicle/%04d".formatted(vehicleIndex++),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.VEHICLE);
        }
    }

    private void writeReplacedModel(List<TargetPayload> targets, ReplacedModelFiles files, String targetId,
        com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind) throws IOException {
        if (files == null || files.match == null || files.match.isEmpty()) {
            return;
        }
        var geo = readGeoModel(files.model, true, false).orElse(null);
        AnimationFileProto animation = null;
        if (!StringUtils.isBlank(files.animation)) {
            animation = readAnimation(files.animation, true).orElse(null);
        }
        AnimationControllerFileProto controller = null;
        if (!StringUtils.isBlank(files.controller)) {
            controller = readAnimationController(files.controller);
        }

        RenderTargetProto.Builder replaced = null;
        ModelDataProto definition = null;
        if (!dryRun) {
            replaced = RenderTargetProto.newBuilder().setTargetId(targetId).setKind(kind);
            for (var match : files.match) {
                replaced.addMatch(match);
            }
            var data = ModelDataProto.newBuilder();
            data.putGeoModels("main",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(geo, "geo").model)));
            if (animation != null) {
                animation = filterAnimations(kind, files.match, "main", animation);
            }
            if (animation != null && !animation.animations().isEmpty()) {
                data.putAnimationFiles("main", animation);
            }
            if (controller != null) {
                data.putAnimationControllers("main", controller);
            }

            definition = data.build();
            replaced.setBlobId(writer().addProtoBlob(definition, 16))
                .setSettings(ModelInfoBuilder.modelSettings(activeProperties)).setStats(geo.stats.toProto());
        }

        var texture = readTextureSet(files.texture);
        if (dryRun) {
            return;
        }
        Objects.requireNonNull(replaced, "replaced").putTextures("default", Objects.requireNonNull(texture, "texture"));
        targets.add(new TargetPayload(targetId, replaced, Objects.requireNonNull(definition, "definition")));
    }

    private AnimationFileProto filterAnimations(com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind,
        List<String> matches, String animationSet, AnimationFileProto animations) throws IOException {
        return defaultAnimationFilter.apply(kind, matches, animationSet, animations);
    }

    @SuppressWarnings("deprecation")
    private PendingCommon writeCommonAssets(@Nullable InfoProto.Builder info, ModelManifest sourceManifest)
        throws IOException {
        var files = sourceManifest.files;
        final List<RawSoundGroup> sounds;
        if (!StringUtils.isBlank(files.soundPath)) {
            sounds = collectSounds(files.soundPath);
        } else if (files.player != null && !StringUtils.isBlank(files.player.soundPath)) {
            sounds = collectSounds(files.player.soundPath);
        } else {
            sounds = collectSounds("sounds");
        }

        try (var resources = new ResourceTransaction()) {
            sounds.forEach(resources::own);
            var strings = dryRun ? null : StringDataProto.newBuilder();
            writeFunctions(strings, StringUtils.isBlank(files.functionPath) ? "functions" : files.functionPath);
            writeLanguageFiles(info, StringUtils.isBlank(files.languagePath) ? "lang" : files.languagePath);
            var stringData = dryRun ? null : Objects.requireNonNull(strings, "strings").build();
            var common =
                dryRun ? null : CommonProto.newBuilder().setStringsBlobId(writer().addProtoBlob(stringData, 16));
            var pending = new PendingCommon(common, stringData, sounds);
            resources.commit();
            return pending;
        }
    }

    private void writeContainerImages(@Nullable InfoProto.Builder info, ModelProperties properties) throws IOException {
        if (readImage(properties.icon, "icon", false, RawImageCompressor.MODEL_ICON, dryRun ? null : writer()::setIcon)
            && !dryRun) {
            Objects.requireNonNull(info, "info")
                .setIconSource(com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.RAW);
        }
        if (readImage(properties.thumbnail, "thumbnail", false, RawImageCompressor.MODEL_THUMBNAIL,
            dryRun ? null : writer()::setThumbnail) && !dryRun) {
            Objects.requireNonNull(info, "info")
                .setThumbnailSource(com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.RAW);
        }
    }

    /** @param arm selects the first-person arm geometry when the source is a humanoid model file */
    Optional<GeoBuilder.Result> readGeoModel(String fileName, boolean required, boolean arm) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "model", required);
            if (HumanoidImport.isHumanoidFile(fileName)) {
                captureHumanoid(fileName);
            }
            return Optional.empty();
        }
        if (HumanoidImport.isHumanoidFile(fileName)) {
            var humanoid = humanoid(fileName, "model");
            return Optional.of(arm ? humanoid.arm() : humanoid.main());
        }
        return source.readJson(fileName, "model", gson, GeoModel.class, required).map(m -> {
            try {
                return GeoBuilder.build(m);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    @SuppressWarnings("SameParameterValue")
    Optional<AnimationFileProto> readAnimation(String fileName, boolean required) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "animation", required);
            return Optional.empty();
        }
        if (HumanoidImport.isHumanoidFile(fileName)) {
            return Optional.of(humanoidAnimation(fileName, "main"));
        }
        return source
            .readJson(fileName, "animation",
                AnimationFile.createGson(activeProperties != null && activeProperties.mergeMultilineExpr),
                AnimationFile.class, required)
            .map(value -> AnimationBuilder.build(value, frontend, fileName, historicalInstructions,
                this::reportMolangSyntax));
    }

    /** The generated animations of a humanoid model file for one animation set: fp_arm gets only the finger grip. */
    private AnimationFileProto humanoidAnimation(String path, String animationSet) throws IOException {
        var humanoid = humanoid(path, "animation");
        var json = animationSet.equals("fp_arm") ? humanoid.armAnimation() : humanoid.animation();
        var file = AnimationFile.createGson(false).fromJson(json, AnimationFile.class);
        return compileAnimation(file, path);
    }

    /**
     * Compiles animation JSON the importer wrote or ships (current instruction semantics); a program that degrades on
     * a syntax failure is reported as a diagnostic like one of a model's own files.
     */
    private AnimationFileProto compileAnimation(AnimationFile file, String sourceName) {
        return AnimationBuilder.build(file, frontend, sourceName, false, this::reportMolangSyntax);
    }

    /**
     * A shipped animation file as JSON, parsed on its first read (which enters it into the source hash, as every later
     * read did); each caller gets its own copy, as from a parse of its own. A file that does not parse throws again on
     * every call.
     */
    private com.google.gson.JsonElement shippedJson(String path) throws IOException {
        var parsed = shippedJson.get(path);
        if (parsed == null) {
            parsed = JsonParser.parseString(source.readText(path, "animation", true).orElseThrow());
            shippedJson.put(path, parsed);
        }
        return parsed.deepCopy();
    }

    /** A humanoid import's generated animation set ({@link HumanoidImport#animation}) as JSON, parsed once; a copy. */
    private com.google.gson.JsonElement generatedJson(HumanoidImport humanoid) {
        return generatedJson.computeIfAbsent(humanoid, imported -> JsonParser.parseString(imported.animation()))
            .deepCopy();
    }

    /**
     * The HumanMega arms ({@link HumanMegaArms}) of a humanoid model's main animation set, with one log line per model.
     * A generated set already has them. A static set (a shipped main.animation.json) gets each changed stance in memory
     * in place of the shipped one when that is the generated clip as it was before the arms (trunk, head and legs as
     * generated, arms on their free branch); never over a clip its author changed. The file itself is never changed.
     */
    private AnimationFileProto humanMega(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        var generatedSet = HumanoidImport.isHumanoidFile(path);
        var humanoid = generatedSet ? humanoid(path, "animation") : humanoid(modelPath, "model");
        var outcome = humanoid.humanMega();
        var log = "[YSM] humanmega arms, " + normalizePath(modelPath) + ": ";
        if (outcome.skipped() != null) {
            System.out.println(log + "none (" + outcome.skipped() + ")");
            return animation;
        }
        if (generatedSet) {
            System.out.println(log + outcome.classicArms().size() + " clips in the generated animation set");
            return animation;
        }
        com.google.gson.JsonObject shipped;
        try {
            shipped = shippedJson(path).getAsJsonObject()
                .getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            shipped = null;
        }
        if (shipped == null) {
            System.out.println(log + "skipped (" + path + ": no animations object or unreadable as JSON)");
            return animation;
        }
        var generated = generatedJson(humanoid).getAsJsonObject().getAsJsonObject("animations");
        var clips = new com.google.gson.JsonObject();
        var kept = new ArrayList<String>();
        for (var entry : outcome.classicArms().entrySet()) {
            if (!shipped.has(entry.getKey())) {
                continue;
            }
            var reason = HumanMegaArms.mismatch(shipped.get(entry.getKey()), generated.get(entry.getKey()),
                entry.getValue(), outcome.armBones());
            if (reason == null) {
                clips.add(entry.getKey(), generated.get(entry.getKey()));
            } else {
                kept.add(entry.getKey() + " (" + reason + ")");
            }
        }
        System.out.println(log + (clips.size() == 0 ? "none replaced" : "replaced " + String.join(", ", clips.keySet())
            + " (" + clips.toString().length() / 1024 + " KB JSON) in " + path)
            + (kept.isEmpty() ? "" : ", kept its own " + String.join(", ", kept)));
        if (clips.size() == 0) {
            return animation;
        }
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * A static set's clips as the steps after {@link #humanMega} see them: the stances it put in place are the
     * generated ones, so the transitions and slow walks that join them still go in.
     */
    @Nullable
    private com.google.gson.JsonObject humanMegaShipped(String path, String modelPath,
        com.google.gson.@Nullable JsonObject shipped) throws IOException {
        if (shipped == null || HumanoidImport.isHumanoidFile(path)) {
            return shipped;
        }
        var humanoid = humanoid(modelPath, "model");
        var outcome = humanoid.humanMega();
        if (outcome.skipped() != null) {
            return shipped;
        }
        var generated = generatedJson(humanoid).getAsJsonObject().getAsJsonObject("animations");
        var result = shipped.deepCopy();
        for (var entry : outcome.classicArms().entrySet()) {
            if (shipped.has(entry.getKey()) && HumanMegaArms.mismatch(shipped.get(entry.getKey()),
                generated.get(entry.getKey()), entry.getValue(), outcome.armBones()) == null) {
                result.add(entry.getKey(), generated.get(entry.getKey()));
            }
        }
        return result;
    }

    /**
     * The walk and run starts and stops ({@link LocoTransitions}) of a humanoid model's main animation set, with one
     * log line per model. A generated set already has them. A static set (a shipped main.animation.json) gets the
     * generated loco:* clips in memory when its idle, walk and run are the ones they hand off to (legs, trunk and head
     * as generated, arms on their free branch); a run an earlier revision generated ({@link LocoTransitions#EARLIER_RUNS})
     * counts, and today's goes in memory in its place. The file itself is never changed.
     */
    private AnimationFileProto locoTransitions(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        var generatedSet = HumanoidImport.isHumanoidFile(path);
        var humanoid = generatedSet ? humanoid(path, "animation") : humanoid(modelPath, "model");
        var loco = humanoid.loco();
        var log = "[YSM] loco transitions, " + normalizePath(modelPath) + ": ";
        if (loco.joins().isEmpty()) {
            System.out.println(log + "none (" + loco.skipped() + ")");
            return animation;
        }
        if (generatedSet) {
            System.out.println(log + loco.joins().size() + " clips" + (loco.gun().isEmpty() ? ""
                : " and " + loco.gun().size() + " gun-leg clips") + " in the generated animation set");
            return animation;
        }
        String reason;
        com.google.gson.JsonObject shipped = null;
        try {
            shipped = humanMegaShipped(path, modelPath,
                shippedJson(path).getAsJsonObject().getAsJsonObject("animations"));
            reason = shipped == null ? "no animations object" : null;
        } catch (RuntimeException unreadable) {
            reason = "unreadable as JSON";
        }
        var generated = generatedJson(humanoid).getAsJsonObject().getAsJsonObject("animations");
        if (reason == null && shipped.keySet().stream().anyMatch(name -> name.startsWith(LocoTransitions.PREFIX)
            || name.startsWith("tac:" + LocoTransitions.PREFIX))) {
            reason = "it has loco clips of its own";
        }
        // An earlier revision's sprint loop: the transitions hand off to today's, which takes its place.
        var earlierRun = reason == null && LocoTransitions.earlierRun(shipped);
        if (reason == null) {
            reason = LocoTransitions.mismatch(shipped, generated,
                earlierRun ? List.of("idle", "walk") : LocoTransitions.STANCES);
        }
        if (reason != null) {
            System.out.println(log + "skipped (" + path + ": " + reason + ")");
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        if (earlierRun) {
            clips.add("run", generated.get("run"));
        }
        loco.joins().keySet().forEach(name -> clips.add(name, generated.get(name)));
        // The gun legs (TACZ's main channel) when its tac:idle, tac:walk and tac:run are the ones they hand off to.
        var gunReason = loco.gun().isEmpty() ? "none generated"
            : LocoTransitions.mismatch(shipped, generated, LocoTransitions.GUN_STANCES);
        if (gunReason == null) {
            loco.gun().forEach(name -> clips.add(name, generated.get(name)));
        }
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        System.out.println(log + "appended " + clips.size() + " clips (" + clips.toString().length() / 1024
            + " KB JSON) to " + path + (earlierRun ? ", today's run in place of an earlier revision's" : "")
            + (gunReason == null ? ", gun legs included" : ", gun legs skipped (" + gunReason + ")"));
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * The slow walks ({@link EndfieldLocomotion#SLOW_WALKS}) of a humanoid model's main animation set, with one log line
     * per model. A generated set already has them. A static set (a shipped main.animation.json) without a clip of that
     * name gets each in memory when the walk it blends with is the generated one (legs, trunk and head as generated,
     * arms on their free branch); the file itself is never changed.
     */
    private AnimationFileProto slowWalk(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        if (HumanoidImport.isHumanoidFile(path)) {
            return animation;
        }
        var log = "[YSM] slow walk, " + normalizePath(modelPath) + ": ";
        var generated = generatedJson(humanoid(modelPath, "model")).getAsJsonObject()
            .getAsJsonObject("animations");
        if (EndfieldLocomotion.SLOW_WALKS.stream().noneMatch(generated::has)) {
            System.out.println(log + "none generated");
            return animation;
        }
        com.google.gson.JsonObject shipped;
        try {
            shipped = humanMegaShipped(path, modelPath,
                shippedJson(path).getAsJsonObject().getAsJsonObject("animations"));
        } catch (RuntimeException unreadable) {
            shipped = null;
        }
        if (shipped == null) {
            System.out.println(log + "skipped (" + path + ": no animations object or unreadable as JSON)");
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        var skipped = new ArrayList<String>();
        for (var name : EndfieldLocomotion.SLOW_WALKS) {
            if (!generated.has(name)) {
                continue;
            }
            var reason = shipped.has(name) ? "its own" : LocoTransitions.mismatch(shipped, generated,
                List.of(name.replace("walk_slow", "walk")));
            if (reason == null) {
                clips.add(name, generated.get(name));
            } else {
                skipped.add(name + " (" + reason + ")");
            }
        }
        System.out.println(log + (clips.size() == 0 ? "none appended" : "appended " + String.join(", ", clips.keySet())
            + " to " + path) + (skipped.isEmpty() ? "" : ", skipped " + String.join(", ", skipped)));
        if (clips.size() == 0) {
            return animation;
        }
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * Generated clips whose form changed since an earlier revision, in a humanoid model's main animation set, with one
     * log line per model: the finger layer (parallel2: a hand that holds something keeps its grip while swimming or
     * gliding, {@link HumanoidImport.Layout#earlierFingers}), the crossbow clips (the bolt along the look,
     * {@link RangedUse#earlier}) and the face layer (parallel3: an earlier FaceLayer's, known by its hash,
     * {@link FaceLayer#earlier}). A generated set already has today's. A static set (a shipped main.animation.json)
     * gets today's in memory in place of each that is the earlier form of it, never over a clip its author changed;
     * the file itself is never changed.
     */
    private AnimationFileProto earlierClips(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        if (HumanoidImport.isHumanoidFile(path)) {
            return animation;
        }
        var log = "[YSM] earlier generated clips, " + normalizePath(modelPath) + ": ";
        com.google.gson.JsonObject shipped;
        try {
            shipped = shippedJson(path).getAsJsonObject()
                .getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            shipped = null;
        }
        if (shipped == null) {
            System.out.println(log + "skipped (" + path + ": no animations object or unreadable as JSON)");
            return animation;
        }
        var generated = generatedJson(humanoid(modelPath, "model")).getAsJsonObject()
            .getAsJsonObject("animations");
        var forms = new java.util.LinkedHashMap<String, java.util.function.UnaryOperator<com.google.gson.JsonObject>>();
        forms.put("parallel2", HumanoidImport.Layout::earlierFingers);
        for (var name : RangedUse.CROSSBOW_CLIPS) {
            forms.put(name, clip -> RangedUse.earlier(name, clip));
        }
        var clips = new com.google.gson.JsonObject();
        var kept = new ArrayList<String>();
        for (var form : forms.entrySet()) {
            var name = form.getKey();
            var today = generated.getAsJsonObject(name);
            var clip = shipped.get(name);
            // Through JSON text, as the shipped file was written: float keys parse back as their decimal strings.
            if (today == null || clip == null || JsonParser.parseString(today.toString()).equals(clip)) {
                continue;
            }
            if (JsonParser.parseString(form.getValue().apply(today).toString()).equals(clip)) {
                clips.add(name, today);
            } else {
                kept.add(name);
            }
        }
        // The face layer: today's in place of one an earlier FaceLayer wrote (by its canonical hash).
        var face = shipped.get(FaceLayer.LAYER);
        var todayFace = generated.getAsJsonObject(FaceLayer.LAYER);
        if (face != null && todayFace != null && !JsonParser.parseString(todayFace.toString()).equals(face)) {
            if (FaceLayer.earlier(face)) {
                clips.add(FaceLayer.LAYER, todayFace);
            } else {
                kept.add(FaceLayer.LAYER);
            }
        }
        System.out.println(log + (clips.size() == 0 ? "none replaced"
            : "replaced " + String.join(", ", clips.keySet()) + " in " + path)
            + (kept.isEmpty() ? "" : ", kept its own " + String.join(", ", kept)));
        if (clips.size() == 0) {
            return animation;
        }
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * The idle breeze ({@link IdleBreeze}) of a humanoid model's main animation set, with one log line per model. A
     * generated set already has it. A static set (a shipped main.animation.json) without a clip of its name gets the
     * generated one in memory; the file itself is never changed.
     */
    private AnimationFileProto idleBreeze(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        if (HumanoidImport.isHumanoidFile(path)) {
            return animation;
        }
        var log = "[YSM] idle breeze, " + normalizePath(modelPath) + ": ";
        var breeze = generatedJson(humanoid(modelPath, "model")).getAsJsonObject().getAsJsonObject("animations")
            .get(IdleBreeze.LAYER);
        if (breeze == null) {
            System.out.println(log + "none generated");
            return animation;
        }
        com.google.gson.JsonObject shipped;
        try {
            shipped = shippedJson(path).getAsJsonObject().getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            shipped = null;
        }
        if (shipped == null) {
            System.out.println(log + "skipped (" + path + ": no animations object or unreadable as JSON)");
            return animation;
        }
        if (shipped.has(IdleBreeze.LAYER)) {
            System.out.println(log + "kept its own " + IdleBreeze.LAYER);
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        clips.add(IdleBreeze.LAYER, breeze);
        System.out.println(log + "appended " + IdleBreeze.LAYER + " (" + clips.toString().length() / 1024
            + " KB JSON) to " + path);
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * The motion-captured gun clips ({@link TacReference}) of a humanoid model's main animation set, with one log line
     * per model. A generated set already has them. A static set (a shipped main.animation.json) gets them in memory in
     * place of its gun clips when those are exactly the fitted clips they replace (never over clips its author
     * changed); the file itself is never changed.
     */
    private AnimationFileProto tacReference(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        var generatedSet = HumanoidImport.isHumanoidFile(path);
        var humanoid = generatedSet ? humanoid(path, "animation") : humanoid(modelPath, "model");
        var replaced = humanoid.tac().replaced();
        var log = "[YSM] tac reference, " + normalizePath(modelPath) + ": ";
        if (replaced.size() == 0) {
            System.out.println(log + "none (" + humanoid.tac().skipped() + ")");
            return animation;
        }
        if (generatedSet) {
            System.out.println(log + replaced.size() + " clips in the generated animation set");
            return animation;
        }
        String reason = null;
        com.google.gson.JsonObject shipped = null;
        try {
            shipped = shippedJson(path).getAsJsonObject()
                .getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            reason = "unreadable as JSON";
        }
        if (reason == null && shipped == null) {
            reason = "no animations object";
        }
        var generated = reason != null ? null
            : generatedJson(humanoid).getAsJsonObject().getAsJsonObject("animations");
        // Prone reloads start and end on the prone holds they were made from: only over those holds as generated, or
        // over the fitted holds the generated ones replace (the HumanMega prone guns), which go in with them.
        final var shippedSet = shipped;
        var holds = replaced.has(ProneReload.PREFIX + ":rpg") ? java.util.stream.Stream.of("rifle", "pistol", "rpg")
            : java.util.stream.Stream.of("rifle", "pistol");
        var prone = generated != null && holds.allMatch(name -> {
            var hold = generated.get("tac:climbing:" + name);
            var shippedHold = shippedSet.get("tac:climbing:" + name);
            return hold == null || FittedMatch.mismatch(hold, shippedHold) == null
                || replaced.has("tac:climbing:" + name)
                    && FittedMatch.mismatch(replaced.get("tac:climbing:" + name), shippedHold) == null;
        });
        var entries = new java.util.LinkedHashMap<String, com.google.gson.JsonElement>();
        for (var entry : replaced.entrySet()) {
            if (prone || !entry.getKey().startsWith(ProneReload.PREFIX)) {
                entries.put(entry.getKey(), entry.getValue());
            }
        }
        // The pistol crawl goes in only over the fitted one; a changed one stays and the rest still go in.
        var crawl = entries.get(ProneGunStyle.PISTOL_CRAWL);
        var crawlKept = crawl != null && shippedSet != null
            && FittedMatch.mismatch(crawl, shippedSet.get(ProneGunStyle.PISTOL_CRAWL)) != null;
        if (crawlKept) {
            entries.remove(ProneGunStyle.PISTOL_CRAWL);
        }
        for (var entry : reason == null ? entries.entrySet() : java.util.Set.<java.util.Map.Entry<String,
            com.google.gson.JsonElement>>of()) {
            // Through JSON text, as the shipped file was written: float keys parse back as their decimal strings.
            var fitted = JsonParser.parseString(entry.getValue().toString());
            var mismatch = fitted.isJsonNull() ? shipped.has(entry.getKey()) ? "the file has it" : null
                : FittedMatch.mismatch(fitted, shipped.get(entry.getKey()));
            if (mismatch != null) {
                reason = entry.getKey() + " is not the fitted clip (" + mismatch + ")";
                break;
            }
        }
        if (reason != null) {
            System.out.println(log + "skipped (" + path + ": " + reason + ")");
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        entries.keySet().forEach(name -> clips.add(name, generated.get(name)));
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        System.out.println(log + "replaced " + clips.size() + " clips (" + clips.toString().length() / 1024
            + " KB JSON) in " + path + (entries.size() + (crawlKept ? 1 : 0) < replaced.size()
                ? ", prone reloads skipped (its prone holds are not the generated ones)" : "")
            + (crawlKept ? ", its own " + ProneGunStyle.PISTOL_CRAWL + " kept" : ""));
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * Moving with an item keeps the free swing ({@link HeldItems#FREE_STANCES}): a generated set has it. A static set
     * (a shipped main.animation.json) whose stance arms are an earlier import's held choices gets those clips in memory
     * with only their free values, one log line per model; the file itself is never changed.
     */
    private AnimationFileProto freeRun(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        if (HumanoidImport.isHumanoidFile(path)) {
            return animation;
        }
        var log = "[YSM] held items, " + normalizePath(modelPath) + ": ";
        com.google.gson.JsonObject shipped;
        try {
            shipped = shippedJson(path).getAsJsonObject().getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            System.out.println(log + "stances skipped (" + path + " unreadable as JSON)");
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        for (var name : HeldItems.STANCES) {
            var clip = shipped == null || !HeldItems.FREE_STANCES.contains(name) ? null : shipped.getAsJsonObject(name);
            var free = clip == null ? null : HeldItems.freeArms(clip);
            if (free != null) {
                clips.add(name, free);
            }
        }
        if (clips.size() == 0) {
            System.out.println(log + "stances as shipped (none with held choices only)");
            return animation;
        }
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        System.out.println(log + String.join(", ", clips.keySet())
            + " keep the free swing with an item (held choices dropped in memory)");
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * Lying prone and crawling without a gun as the model's rifle prone ({@link ProneGunStyle}) in a humanoid
     * model's main animation set, with one log line per model. A generated set already has them. A static set (a
     * shipped main.animation.json) gets them in memory in place of its climb, climbing, bfm:prone_enter and
     * bfm:prone_exit when each of those is the clip generated today or one an earlier revision generated
     * ({@link ProneGunStyle#LEGACY}), never over clips its author changed. The file itself is never changed.
     */
    private AnimationFileProto proneGunStyle(AnimationFileProto animation, String path, String modelPath)
        throws IOException {
        var generatedSet = HumanoidImport.isHumanoidFile(path);
        var humanoid = generatedSet ? humanoid(path, "animation") : humanoid(modelPath, "model");
        var log = "[YSM] prone gun style, " + normalizePath(modelPath) + ": ";
        if (!humanoid.prone().applied()) {
            System.out.println(log + "none (" + humanoid.prone().skipped() + ")");
            return animation;
        }
        if (generatedSet) {
            System.out.println(log + "in the generated animation set");
            return animation;
        }
        String reason = null;
        com.google.gson.JsonObject shipped = null;
        try {
            shipped = shippedJson(path).getAsJsonObject()
                .getAsJsonObject("animations");
        } catch (RuntimeException unreadable) {
            reason = "unreadable as JSON";
        }
        if (reason == null && shipped == null) {
            reason = "no animations object";
        }
        var generated = generatedJson(humanoid).getAsJsonObject().getAsJsonObject("animations");
        var earlier = 0;
        for (var name : reason == null ? ProneGunStyle.CLIPS : java.util.List.<String>of()) {
            var clip = shipped.get(name);
            if (clip == null) {
                reason = "it has no " + name;
                break;
            }
            // Through JSON text, as the shipped file was written: float keys parse back as their decimal strings.
            if (JsonParser.parseString(generated.get(name).toString()).equals(clip)) {
                continue;
            }
            if (!ProneGunStyle.LEGACY.contains(ProneGunStyle.fingerprint(clip))) {
                reason = name + " is neither the generated clip nor one an earlier revision generated";
                break;
            }
            earlier++;
        }
        if (reason != null) {
            System.out.println(log + "skipped (" + path + ": " + reason + ")");
            return animation;
        }
        var clips = new com.google.gson.JsonObject();
        ProneGunStyle.CLIPS.forEach(name -> clips.add(name, generated.get(name)));
        var file = new com.google.gson.JsonObject();
        file.add("animations", clips);
        System.out.println(log + "replaced " + clips.size() + " clips (" + earlier + " from an earlier revision, "
            + clips.toString().length() / 1024 + " KB JSON) in " + path);
        return AnimationOverlay.merge(animation,
            compileAnimation(AnimationFile.createGson(false).fromJson(file, AnimationFile.class), modelPath));
    }

    /**
     * A set with a user overlay's clips in place of its clips of the same names, its merge clips' bone channels put
     * into its clips and its other clips added ({@link AnimationOverlay}), with one log line on the merge clips. The
     * overlay compiles strictly in both passes, so a broken one fails the capture too; the dry run returns null.
     * repaired: the main set's rule clips a repair changed, with the canonical hashes of their earlier forms
     * ({@link ImportMotionDefaults.Rules#repaired}).
     */
    @Nullable
    private AnimationFileProto overlayAnimation(@Nullable AnimationFileProto base, AnimationOverlay.File overlay,
        java.util.Map<String, java.util.Set<String>> repaired) throws IOException {
        var text = source.readText(overlay.path(), "animation", true).orElseThrow();
        if (overlay.set().equals("main")) {
            // The shipped overlays still carry clip forms the default motion clips repair; those give way to them.
            text = ImportMotionDefaults.withoutSuperseded(text, repaired);
        }
        var clips = AnimationOverlay.parse(overlay.path(), text, frontend,
            activeProperties != null && activeProperties.mergeMultilineExpr);
        if (dryRun) {
            return null;
        }
        var note = AnimationOverlay.mergeNote(clips, AnimationOverlay.seconds(base));
        if (!note.isEmpty()) {
            System.out.println("[YSM] animation overlay " + overlay.path() + ": " + note);
        }
        return AnimationOverlay.merge(base, compileAnimation(clips.file(), overlay.path()),
            clips.merged());
    }

    @Nullable
    private AnimationControllerFileProto readAnimationController(String fileName) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "controller", true);
            return null;
        }
        return source.readJson(fileName, "controller", gson, AnimationControllerFile.class, true)
            .map(value -> AnimationControllerBuilder.build(value, frontend, fileName, historicalInstructions,
                activeProperties.mergeMultilineExpr, this::reportMolangSyntax))
            .orElseThrow();
    }

    @Nullable
    private PBRTextureSetProto readTextureSet(PBRTextureSet src) throws IOException {
        if (src == null || StringUtils.isBlank(src.uv)) {
            throw new IOException("Missing texture uv");
        }
        var dst = dryRun ? null : PBRTextureSetProto.newBuilder();
        readImageBlob(src.uv, "texture", RawImageCompressor.LOSSLESS_TEXTURE, dst == null ? null : dst::setUv);
        if (!StringUtils.isBlank(src.normal)) {
            readImageBlob(src.normal, "texture/normal", RawImageCompressor.LOSSLESS_TEXTURE,
                dst == null ? null : dst::setNormal);
        }
        // A humanoid import makes its specular (class) map from the model file itself, as humanoidManifest says; a
        // ysm.json texture entry written as a plain path ("texture": ["<model>.vrm"]) carries only the uv.
        var specular = StringUtils.isBlank(src.specular) && HumanoidImport.isHumanoidFile(src.uv) ? src.uv
            : src.specular;
        if (!StringUtils.isBlank(specular)) {
            readImageBlob(specular, "texture/specular", RawImageCompressor.LOSSLESS_TEXTURE,
                dst == null ? null : dst::setSpecular);
        }
        return dst == null ? null : dst.build();
    }

    void readImageBlob(String path, String hashType, RawImageCompressor.Policy policy,
        @Nullable Consumer<ImageProto> consumer) throws IOException {
        readImage(path, hashType, true, policy, img -> {
            var blobId = writer().addImageBlob(img);
            addBc7Copy(path, hashType, blobId);
            Objects.requireNonNull(consumer, "consumer").accept(ImageProto.newBuilder().setBlobId(blobId)
                .setFormat(img.format().name()).setWidth(img.width()).setHeight(img.height()).setFrameCount(1).build());
        });
    }

    /**
     * Beside the blob of a humanoid's atlas or specular map, its BC7 copy (Bc7TextureChunk): a client whose GPU samples
     * BC7 uploads it instead of decoding the image. The importer is the one the image came from; nothing is read again,
     * so the source hash is unchanged.
     */
    private void addBc7Copy(String path, String hashType, int blobId) {
        var specular = hashType.equals("texture/specular");
        if (!specular && !hashType.equals("texture") || !HumanoidImport.isHumanoidFile(path)) {
            return;
        }
        var importer = humanoids.get(normalizePath(path));
        if (importer == null) {
            return;
        }
        var stage = untaken(path, specular ? HumanoidStages::specularBc7 : HumanoidStages::atlasBc7);
        final SharedNativeBuffer payload;
        try {
            payload = stage != null ? stage.take()
                : specular ? SpecularAtlas.encodeBc7(importer.specularTexels()) : importer.atlas().encodeBc7();
        } catch (IOException failure) {
            // a BC7 stage throws none; this runs inside an image consumer, which may throw none either
            throw new UncheckedIOException(failure);
        }
        if (payload == null) {
            YesSteveModel.LOGGER.info("{} of {} stays uncompressed only: BC7 would change its {}",
                specular ? "Specular map" : "Atlas", path, specular ? "surface codes" : "alpha");
            return;
        }
        writer().addBc7Texture(blobId, payload);
    }

    boolean readImage(String path, String type, boolean required, RawImageCompressor.Policy policy,
        @Nullable Consumer<Image> consumer) throws IOException {
        if (HumanoidImport.isHumanoidFile(path) && !dryRun) {
            var importer = humanoid(path, type);
            var specular = type.equals("texture/specular");
            var stage = policy == RawImageCompressor.LOSSLESS_TEXTURE && (specular || type.equals("texture"))
                ? untaken(path, specular ? HumanoidStages::specular : HumanoidStages::atlas) : null;
            try (var stored = stage != null ? stage.take() : humanoidImage(importer, specular, policy, path)) {
                Objects.requireNonNull(consumer, "consumer").accept(stored);
            }
            return true;
        }
        var data = source.readFile(path, type, required);
        if (data.isEmpty()) {
            return false;
        }
        if (dryRun) {
            return true;
        }
        try (var original = Image.probe(data.orElseThrow())) {
            try (
                var stored = recompressImages ? imageCompressor().compress(original, policy, path) : original.share()) {
                Objects.requireNonNull(consumer, "consumer").accept(stored);
            }
        }
        return true;
    }

    /** A humanoid import's atlas or specular map as the container stores it (what its texture stage makes). */
    private Image humanoidImage(HumanoidImport importer, boolean specular, RawImageCompressor.Policy policy,
        String path) throws IOException {
        try (var original = specular ? importer.specularImage() : importer.atlasImage()) {
            return recompressImages ? imageCompressor().compress(original, policy, path) : original.share();
        }
    }

    /**
     * Starts the work on a humanoid model file's import that needs nothing but the built import, so it runs while this
     * thread makes the geometry and the animations: the lossless atlas and specular images and the BC7 copies of the
     * maps the texture sets write (one lossless encode at a time and one BC7 encode at a time: their working sets are
     * the conversion's largest), the mesh LOD levels and the rule clips. Each is taken where it was made before
     * (readImage, addBc7Copy, writePlayerModel), so the container is the same; a map a texture set uses again is made
     * again there.
     */
    private void startHumanoidStages(String path, PlayerModelFiles files) throws IOException {
        var key = normalizePath(path);
        var importer = humanoid(path, "model");
        var atlas = false;
        var specular = false;
        for (var set : files.texture) {
            if (set == null || StringUtils.isBlank(set.uv)) {
                continue;
            }
            atlas |= normalizePath(set.uv).equals(key);
            var map =
                StringUtils.isBlank(set.specular) && HumanoidImport.isHumanoidFile(set.uv) ? set.uv : set.specular;
            specular |= !StringUtils.isBlank(map) && normalizePath(map).equals(key);
        }
        ConversionStages.Stage<Image> atlasImage = null;
        ConversionStages.Stage<SharedNativeBuffer> atlasBc7 = null;
        ConversionStages.Stage<Image> specularImage = null;
        ConversionStages.Stage<SharedNativeBuffer> specularBc7 = null;
        if (atlas) {
            atlasImage = stages.start(() -> humanoidImage(importer, false, RawImageCompressor.LOSSLESS_TEXTURE, path),
                Image::close);
            atlasBc7 = stages.start(() -> importer.atlas().encodeBc7(), null);
        }
        if (specular) {
            ConversionStages.Body<Image> image =
                () -> humanoidImage(importer, true, RawImageCompressor.LOSSLESS_TEXTURE, path);
            ConversionStages.Body<SharedNativeBuffer> bc7 = () -> SpecularAtlas.encodeBc7(importer.specularTexels());
            specularImage =
                atlasImage != null ? stages.after(atlasImage, image, Image::close) : stages.start(image, Image::close);
            specularBc7 = atlasBc7 != null ? stages.after(atlasBc7, bc7, null) : stages.start(bc7, null);
        }
        // The rule clips only for a main set that gets the default motion clips (writePlayerModel).
        var rules = files.animation.get("main") == null ? null
            : stages.start(() -> ImportMotionDefaults.rules(importer, key), null);
        humanoidStages.put(key, new HumanoidStages(atlasImage, atlasBc7, specularImage, specularBc7,
            stages.start(importer::meshLod, null), rules));
    }

    /** A humanoid model file's rule clips ({@link ImportMotionDefaults#rules}): its stage's result, else made here. */
    private ImportMotionDefaults.Rules motionRules(String path) throws IOException {
        var importer = humanoid(path, "model");
        var stage = untaken(path, HumanoidStages::rules);
        return stage != null ? stage.take() : ImportMotionDefaults.rules(importer, normalizePath(path));
    }

    /** The untaken stage of one product of a humanoid model file, or null (none started, or taken: made here then). */
    @Nullable
    private <T> ConversionStages.Stage<T> untaken(String path,
        java.util.function.Function<HumanoidStages, ConversionStages.Stage<T>> product) {
        var started = humanoidStages.get(normalizePath(path));
        var stage = started == null ? null : product.apply(started);
        return stage == null || stage.taken() ? null : stage;
    }

    /** The mesh LOD levels of a humanoid model file: its stage's result, else made here. */
    private MeshLod.Result meshLod(String path) throws IOException {
        var importer = humanoid(path, "model");
        var stage = untaken(path, HumanoidStages::meshLod);
        return stage != null ? stage.take() : importer.meshLod();
    }

    private List<RawSoundGroup> collectSounds(String path) throws IOException {
        try (var resources = new ResourceTransaction()) {
            var sounds = new LinkedHashMap<Hash256, RawSoundGroup>();
            var names = new java.util.HashSet<String>();
            var failure = new IOException[1];
            source.collectFiles(path, "", "sound", true, (name, data) -> {
                if (failure[0] != null) {
                    return;
                }
                var inspection = SupportedAudioProbe.inspect(data.nio());
                if (inspection.disposition() == SupportedAudioProbe.Disposition.UNKNOWN) {
                    diagnostics.add(new RawModelDiagnostic(RawModelDiagnostic.Kind.UNKNOWN_AUDIO));
                    return;
                }
                if (!inspection.playable()) {
                    failure[0] = new IOException("Invalid raw sound " + name + ": " + inspection.diagnostic());
                    return;
                }
                if (!names.add(name)) {
                    failure[0] = new IOException("Duplicate raw sound name: " + name);
                    return;
                }
                if (dryRun) {
                    return;
                }
                var identity = ModelHashing.blake3(data);
                var group = sounds.get(identity);
                if (group == null) {
                    group = resources.own(new RawSoundGroup(identity, data.copy(), new ArrayList<>()));
                    sounds.put(identity, group);
                }
                group.names().add(name);
            });
            if (failure[0] != null) {
                throw failure[0];
            }
            var result = List.copyOf(sounds.values());
            resources.commit();
            return result;
        }
    }

    private void installSounds(ManifestProto.Builder manifest, PendingCommon pending) throws IOException {
        var common = Objects.requireNonNull(pending.common(), "common");
        var selected = new ArrayList<SoundProto>();
        for (var group : pending.sounds()) {
            var serial = ByteBuffer.wrap(group.identity().bytes()).getInt();
            try (var generated = SoundMediaGeneration.normalize(group.source(), serial, candidate -> {
                int firstChunkId = writer().nextBlobId();
                var candidateSounds = new ArrayList<>(selected);
                for (var name : group.names()) {
                    candidateSounds.add(candidate.sound(name, firstChunkId));
                }
                var candidateManifest = manifestWithSounds(manifest, common, candidateSounds);
                return writer().serializedLength(candidateManifest, candidate.chunks());
            })) {
                var candidate = generated.candidate();
                int firstChunkId = writer().nextBlobId();
                var ids = writer().addSoundChunks(candidate.chunks());
                if (ids.length == 0 || ids[0] != firstChunkId) {
                    throw new IOException("Sound chunk numbering is not canonical");
                }
                for (var name : group.names()) {
                    selected.add(candidate.sound(name, firstChunkId));
                }
            }
        }
        selected.stream().sorted(java.util.Comparator.comparing(SoundProto::name)).forEach(common::addSounds);
        manifest.setCommonAssets(common.build());
    }

    private static ManifestProto manifestWithSounds(ManifestProto.Builder manifest, CommonProto.Builder common,
        List<SoundProto> sounds) {
        var candidateCommon = CommonProto.newBuilder(common.build());
        sounds.stream().sorted(java.util.Comparator.comparing(SoundProto::name)).forEach(candidateCommon::addSounds);
        return manifest.setCommonAssets(candidateCommon.build()).build();
    }

    private record TargetPayload(String id, RenderTargetProto.Builder descriptor, ModelDataProto definition) {
    }

    private record PendingCommon(@Nullable CommonProto.Builder common, @Nullable StringDataProto strings,
        List<RawSoundGroup> sounds) implements Closeable {
        @Override
        public void close() {
            sounds.forEach(RawSoundGroup::close);
        }
    }

    private record RawSoundGroup(Hash256 identity, NativeStorage source, List<String> names) implements Closeable {
        @Override
        public void close() {
            source.close();
        }
    }

    private void writeFunctions(@Nullable StringDataProto.Builder strings, String path) {
        source.collectFiles(path, ".molang", "molang-func", true, (name, buf) -> {
            if (!dryRun) {
                Objects.requireNonNull(strings, "strings").addUserFunctions(UserFunctionProto.newBuilder().setName(name)
                    .setBody(FrontendPrograms.compile(frontend, RawModelSource.readUtf8(buf),
                        MolangFrontend.SourceMode.USER_FUNCTION,
                        ProgramSourcePath.segment(path + '/' + name + ".molang"), this::reportMolangSyntax))
                    .build());
            }
        });
    }

    private void reportMolangSyntax(MolangFrontend.SourceFailure failure) {
        diagnostics.add(RawModelDiagnostic.molangSyntax(failure));
    }

    private void writeLanguageFiles(@Nullable InfoProto.Builder info, String path) {
        source.collectFiles(path, ".json", "language", true, (name, buf) -> {
            if (!dryRun) {
                var object = JsonParser.parseString(RawModelSource.readUtf8(buf)).getAsJsonObject();
                var language = LanguageFileProto.newBuilder().setLocale(name);
                for (var entry : object.entrySet()) {
                    if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()) {
                        language.putEntries(entry.getKey(), entry.getValue().getAsString());
                    }
                }
                Objects.requireNonNull(info, "info").addLanguageFiles(language.build());
            }
        });
    }

    private ModelFileWriter writer() {
        return Objects.requireNonNull(writer, "writer");
    }

    private RawImageCompressor imageCompressor() {
        return Objects.requireNonNull(imageCompressor, "imageCompressor");
    }

    private static StringPairProto stringPair(String key, String value) {
        return StringPairProto.newBuilder().setKey(key).setValue(value).build();
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        var normalized = path.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String joinPath(String dir, String name) {
        if (StringUtils.isBlank(dir)) {
            return name;
        }
        return dir + "/" + name;
    }

    private static String textureName(String path) {
        return removeExtension(baseName(path));
    }

    private static String fileNameWithoutExtension(String path) {
        return removeExtension(baseName(path));
    }

    private static String baseName(String path) {
        var normalized = normalizePath(path);
        var index = normalized.lastIndexOf('/');
        return index >= 0 ? normalized.substring(index + 1) : normalized;
    }

    private static String removeExtension(String path) {
        var index = path.lastIndexOf('.');
        return index >= 0 ? path.substring(0, index) : path;
    }

    @Override
    public void close() {
        // The stages read the imports' atlases and meshes: they end before the imports are freed.
        stages.close();
        humanoidStages.clear();
        humanoids.values().forEach(HumanoidImport::close);
        humanoids.clear();
        if (writer != null) {
            writer.close();
        }
    }

    record Result(ModelId modelHash, @Nullable Path output, List<RawModelDiagnostic> diagnostics, String originVer) {
    }

    /**
     * The stages started on one humanoid model file's import ({@link #startHumanoidStages}); null where its texture
     * sets do not write that map.
     */
    private record HumanoidStages(@Nullable ConversionStages.Stage<Image> atlas,
        @Nullable ConversionStages.Stage<SharedNativeBuffer> atlasBc7, @Nullable ConversionStages.Stage<Image> specular,
        @Nullable ConversionStages.Stage<SharedNativeBuffer> specularBc7,
        ConversionStages.Stage<MeshLod.Result> meshLod,
        @Nullable ConversionStages.Stage<ImportMotionDefaults.Rules> rules) {
    }
}
