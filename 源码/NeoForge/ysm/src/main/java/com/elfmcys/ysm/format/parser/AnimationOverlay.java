package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.frontend.MolangFrontendException;
import com.elfmcys.ysm.format.parser.pojo.animation.Animation;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.format.parser.pojo.animation.keyframe.BoneKeyFrameList;
import com.elfmcys.ysm.format.parser.pojo.animation.value.UnionValue;
import com.elfmcys.ysm.format.parser.pojo.animation.value.Vector3v;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.jetbrains.annotations.Nullable;

/**
 * User animations layered over an imported humanoid model's animation sets (the animkit Blockbench plugin and the
 * Blender cloth bake exporter write them). A model whose main model is a humanoid file (.vrm, .pmx, ...) may ship,
 * beside that file, {@code animations/main.animation.json} and {@code animations/fp_arm.animation.json}; humanoid.json's
 * {@code "animations": {"main": "...", "fp_arm": "..."}} names other paths. A clip of an overlay replaces the clip of the
 * same name in its set (generated or from the model's own animation file); other clips are added. A clip in merge mode
 * ({@link #MODE_KEY}) instead puts its bones' channels into the set's clip of that name and keeps the rest of it.
 * Overlay files are read through the model source, so they are part of the model's identity and of its capture like
 * its other files.
 *
 * <p>YSM itself compiles broken Molang to a constant 0 without a word; an overlay is compiled strictly first, so a typo
 * fails the import with the file, clip and expression instead of freezing a bone in game.
 */
final class AnimationOverlay {
    /** Animation sets an overlay may extend: the third-person main set and the first-person arm set. */
    static final List<String> SETS = List.of("main", "fp_arm");
    /** humanoid.json key whose object maps a set to its overlay path (relative to the model file's directory). */
    static final String KEY = "animations";
    /**
     * Overlay key choosing how clips join their set, at the top level of the file (every clip) or in a clip (that clip,
     * over the file's): {@value #REPLACE} (the default) puts the clip in place of the set's clip of the same name, or
     * adds it; {@value #MERGE} keeps the set's clip and puts in only the clip's bone channels. Each channel (rotation,
     * position, scale) the merge clip gives a bone replaces that bone's channel in the set's clip; every other bone and
     * channel stays, and so do the set clip's length, loop, blend weight, timeline and sounds. Baked cloth (the spring
     * bones' animated directions, which the springs pull toward) joins the generated clips this way without replacing
     * their body animation. A merge clip carries bone channels only: a timeline, sounds or a blend weight in it fail the
     * import, as they would be dropped. A merge clip whose name the set does not have is left out: alone it would play
     * cloth without a body and hide YSM's default clip of that name.
     */
    static final String MODE_KEY = "ysm_overlay_mode";
    static final String REPLACE = "replace";
    static final String MERGE = "merge";
    /** Bone channels of a Bedrock animation, which a merge clip replaces one by one. */
    private static final List<String> CHANNELS = List.of("rotation", "position", "scale");
    /** Clip keys a merge clip may not carry: the set's clip keeps its own. */
    private static final List<String> CLIP_ONLY = List.of("timeline", "sound_effects", "blend_weight");
    /** Length difference (seconds, one game tick) beyond which a merge clip's length is noted. */
    private static final float LENGTH_TOLERANCE = 0.05f;

    private AnimationOverlay() {
    }

    /** Overlay path of a set relative to the model file's directory when humanoid.json names none. */
    static String defaultPath(String set) {
        return "animations/" + set + ".animation.json";
    }

    /** One overlay file: the set it extends, its source path and whether humanoid.json named it. */
    record File(String set, String path, boolean explicit) {
    }

    /**
     * The overlay files of a model whose main model file is {@code modelKey}: humanoid.json's paths, else the default
     * ones that exist. Reads humanoid.json (as the importer does, so the read adds nothing new to the model's
     * identity), never the overlays themselves. A path humanoid.json names must exist.
     */
    static List<File> find(RawModelSource source, String modelKey) throws IOException {
        var slash = modelKey.lastIndexOf('/');
        var directory = slash >= 0 ? modelKey.substring(0, slash) : "";
        var humanoidJson = source.findFile(join(directory, HumanoidMapping.OVERRIDE_FILE));
        var named = humanoidJson.isPresent()
            ? paths(source.readFile(humanoidJson.get(), "texture", false).map(NativeBuffer::nio).orElse(null))
            : Map.<String, String>of();
        var result = new ArrayList<File>();
        for (var set : SETS) {
            var relative = named.get(set);
            var found = findFile(source, join(directory, relative != null ? relative : defaultPath(set)));
            if (found.isPresent()) {
                result.add(new File(set, found.get(), relative != null));
            } else if (relative != null) {
                throw new IOException(HumanoidMapping.OVERRIDE_FILE + ": " + KEY + "." + set + ": file '" + relative
                    + "' not found beside the model");
            }
        }
        return result;
    }

    /** humanoid.json's overlay paths by set; empty without the key. */
    static Map<String, String> paths(@Nullable ByteBuffer humanoidJson) throws IOException {
        if (humanoidJson == null) {
            return Map.of();
        }
        final JsonObject object;
        try {
            object = JsonParser.parseString(StandardCharsets.UTF_8.decode(humanoidJson.duplicate()).toString())
                .getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException(HumanoidMapping.OVERRIDE_FILE + " is not a JSON object", invalid);
        }
        var value = object.get(KEY);
        if (value == null) {
            return Map.of();
        }
        if (!value.isJsonObject()) {
            throw new IOException(HumanoidMapping.OVERRIDE_FILE + ": " + KEY
                + " must be an object like {\"main\": \"animations/main.animation.json\"}");
        }
        var result = new LinkedHashMap<String, String>();
        for (var entry : value.getAsJsonObject().entrySet()) {
            if (!SETS.contains(entry.getKey())) {
                throw new IOException(HumanoidMapping.OVERRIDE_FILE + ": " + KEY + ": unknown animation set '"
                    + entry.getKey() + "' (expected " + String.join(" or ", SETS) + ")");
            }
            var path = entry.getValue();
            if (!path.isJsonPrimitive() || !path.getAsJsonPrimitive().isString() || path.getAsString().isBlank()) {
                throw new IOException(
                    HumanoidMapping.OVERRIDE_FILE + ": " + KEY + "." + entry.getKey() + " must be a file path string");
            }
            result.put(entry.getKey(), path.getAsString());
        }
        return result;
    }

    /**
     * A parsed overlay: its clips in YSM's model, the raw JSON of each by clip name in file order, and the names of the
     * clips in merge mode ({@link #MODE_KEY}).
     */
    record Clips(AnimationFile file, Map<String, JsonObject> json, Set<String> merged) {
        Set<String> names() {
            return json.keySet();
        }
    }

    /**
     * Parses an overlay file with YSM's own animation reader, clip by clip, and compiles every Molang string it holds
     * the way {@link AnimationBuilder} will, strictly. Errors name the file and the clip.
     */
    static Clips parse(String file, String text, MolangFrontend frontend, boolean mergeInstructionLines)
        throws IOException {
        final JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException(file + ": not a valid animation JSON object: " + message(invalid), invalid);
        }
        var animations = root.get("animations");
        if (animations == null || !animations.isJsonObject()) {
            throw new IOException(file + ": missing the \"animations\" object");
        }
        var mergeAll = merge(file, null, root.get(MODE_KEY), false);
        var gson = AnimationFile.createGson(mergeInstructionLines);
        var parsed = new AnimationFile();
        var json = new LinkedHashMap<String, JsonObject>();
        var merged = new LinkedHashSet<String>();
        for (var entry : animations.getAsJsonObject().entrySet()) {
            var name = entry.getKey();
            if (name.isBlank()) {
                throw new IOException(file + ": a clip has an empty name");
            }
            if (!entry.getValue().isJsonObject()) {
                throw new IOException(file + ": clip '" + name + "' is not an object");
            }
            var clip = entry.getValue().getAsJsonObject();
            if (merge(file, name, clip.get(MODE_KEY), mergeAll)) {
                for (var key : CLIP_ONLY) {
                    if (given(clip.get(key))) {
                        throw new IOException(file + ": clip '" + name + "' merges bone channels only (" + MODE_KEY
                            + " \"" + MERGE + "\") but has \"" + key + "\", which the set's clip keeps its own of; set \""
                            + MODE_KEY + "\": \"" + REPLACE + "\" in the clip to replace the whole clip");
                    }
                }
                merged.add(name);
            }
            var single = new JsonObject();
            var wrapper = new JsonObject();
            wrapper.add(name, clip);
            single.add("animations", wrapper);
            final Animation animation;
            try {
                var one = gson.fromJson(single, AnimationFile.class);
                if (one.animations.size() != 1) {
                    throw new IllegalStateException("unreadable clip");
                }
                animation = one.animations.get(0);
            } catch (RuntimeException invalid) {
                throw new IOException(file + ": clip '" + name + "': " + message(invalid), invalid);
            }
            validate(file, animation, frontend);
            parsed.animations.add(animation);
            json.put(name, clip);
        }
        return new Clips(parsed, json, merged);
    }

    /** Whether a {@link #MODE_KEY} value asks for merge mode; {@code otherwise} when it is absent. */
    private static boolean merge(String file, @Nullable String clip, @Nullable JsonElement value, boolean otherwise)
        throws IOException {
        if (value == null) {
            return otherwise;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            if (value.getAsString().equals(MERGE)) {
                return true;
            }
            if (value.getAsString().equals(REPLACE)) {
                return false;
            }
        }
        throw new IOException(file + (clip == null ? "" : ": clip '" + clip + "'") + ": \"" + MODE_KEY + "\" must be \""
            + REPLACE + "\" or \"" + MERGE + "\", not " + value);
    }

    /** Whether a clip key or bone channel holds something: present, not null and not an empty object or array. */
    private static boolean given(@Nullable JsonElement value) {
        return value != null && !value.isJsonNull() && !(value.isJsonObject() && value.getAsJsonObject().size() == 0)
            && !(value.isJsonArray() && value.getAsJsonArray().size() == 0);
    }

    /** Compiles what {@link AnimationBuilder} compiles: blend weight, keyframe strings and timeline instructions. */
    private static void validate(String file, Animation animation, MolangFrontend frontend) throws IOException {
        var clip = animation.animationName;
        if (animation.blendWeight != null) {
            expression(file, clip, "blend_weight", animation.blendWeight, frontend);
        }
        for (var bone : animation.boneAnimations) {
            keyFrames(file, clip, bone.boneName + " rotation", bone.rotationKeyFrames, frontend);
            keyFrames(file, clip, bone.boneName + " position", bone.positionKeyFrames, frontend);
            keyFrames(file, clip, bone.boneName + " scale", bone.scaleKeyFrames, frontend);
        }
        for (var instruction : animation.customInstructionKeyframes) {
            if (instruction.eventData.isEmpty()) {
                continue;
            }
            // Joined like FrontendPrograms.compileStatements.
            var combined = new StringBuilder();
            for (var line : instruction.eventData) {
                var statement = line == null ? "" : line.stripTrailing();
                combined.append(statement);
                if (!statement.endsWith(";")) {
                    combined.append(';');
                }
                combined.append('\n');
            }
            compile(file, clip, "timeline at tick " + instruction.startTick, combined.toString(),
                MolangFrontend.SourceMode.INSTRUCTION, frontend);
        }
    }

    private static void keyFrames(String file, String clip, String channel, @Nullable BoneKeyFrameList list,
        MolangFrontend frontend) throws IOException {
        if (list == null) {
            return;
        }
        for (var keyFrame : list.keyFrames) {
            var where = channel + " at tick " + keyFrame.startTick;
            for (var value : new Vector3v[] {keyFrame.preValue, keyFrame.postValue}) {
                if (value == null) {
                    continue;
                }
                for (var component : value.components) {
                    expression(file, clip, where, component, frontend);
                }
            }
        }
    }

    private static void expression(String file, String clip, String where, UnionValue value, MolangFrontend frontend)
        throws IOException {
        if (value.type == UnionValue.ValueType.STRING) {
            compile(file, clip, where, value.stringValue, MolangFrontend.SourceMode.EXPRESSION, frontend);
        }
    }

    private static void compile(String file, String clip, String where, String source, MolangFrontend.SourceMode mode,
        MolangFrontend frontend) throws IOException {
        try {
            frontend.compile(source, mode, new MolangFrontend.SourceLocation(location(file, clip)));
        } catch (MolangFrontendException | RuntimeException failure) {
            var shown = source.length() > 200 ? source.substring(0, 200) + "..." : source;
            throw new IOException(file + ": clip '" + clip + "', " + where + ": Molang does not compile: "
                + message(failure) + " in `" + shown.strip() + "`", failure);
        }
    }

    /** A frontend source location (1..1024 UTF-8 bytes). */
    private static String location(String file, String clip) {
        var location = file + "/animation/" + clip;
        return location.getBytes(StandardCharsets.UTF_8).length <= 1024 ? location : file;
    }

    private static String message(Throwable error) {
        return Objects.requireNonNullElse(error.getMessage(), error.getClass().getSimpleName());
    }

    /** {@link #merge(AnimationFileProto, AnimationFileProto, Set)} with every overlay clip in replace mode. */
    static AnimationFileProto merge(@Nullable AnimationFileProto base, AnimationFileProto overlay) {
        return merge(base, overlay, Set.of());
    }

    /**
     * The set with the overlay's clips in, ordered by name as {@link AnimationBuilder} orders a file: a clip named in
     * {@code merged} puts its bone channels into the base clip of the same name and is left out without one
     * ({@link #MODE_KEY}); every other clip takes the place of the base clip of its name or is added.
     */
    static AnimationFileProto merge(@Nullable AnimationFileProto base, AnimationFileProto overlay, Set<String> merged) {
        var names = new HashSet<String>();
        overlay.animations().forEach(animation -> names.add(animation.name()));
        var result = new ArrayList<AnimationProto>();
        var kept = new HashMap<String, AnimationProto>();
        if (base != null) {
            base.animations().forEach(animation -> {
                if (!names.contains(animation.name())) {
                    result.add(animation);
                } else {
                    kept.put(animation.name(), animation);
                }
            });
        }
        for (var animation : overlay.animations()) {
            if (!merged.contains(animation.name())) {
                result.add(animation);
            } else if (kept.containsKey(animation.name())) {
                result.add(mergeBones(kept.get(animation.name()), animation));
            }
        }
        result.sort(Comparator.comparing(AnimationProto::name));
        var file = AnimationFileProto.newBuilder();
        result.forEach(file::addAnimations);
        return file.build();
    }

    /**
     * The base clip with each bone channel the merge clip gives in place of the base's, bones ordered by name as
     * {@link AnimationBuilder} orders them; the rest of the base clip as it is.
     */
    private static AnimationProto mergeBones(AnimationProto base, AnimationProto overlay) {
        var bones = new TreeMap<String, BoneAnimationProto>();
        base.boneAnimations().forEach(bone -> bones.put(bone.boneName(), bone));
        for (var given : overlay.boneAnimations()) {
            if (given.rotation().isEmpty() && given.position().isEmpty() && given.scale().isEmpty()) {
                continue;
            }
            bones.merge(given.boneName(), given, (bone, channels) -> {
                var result = bone;
                if (!channels.rotation().isEmpty()) {
                    result = result.withRotation(channels.rotation());
                }
                if (!channels.position().isEmpty()) {
                    result = result.withPosition(channels.position());
                }
                if (!channels.scale().isEmpty()) {
                    result = result.withScale(channels.scale());
                }
                return result;
            });
        }
        return base.withBoneAnimations(new ObjectArrayList<>(bones.values()));
    }

    /**
     * The same merge on Bedrock animation JSON (for the rig export): base clips replaced or added by name, merge clips'
     * bone channels put into the base clip of their name (left out without one).
     */
    static JsonObject merge(JsonObject base, Clips overlay) {
        var result = base.deepCopy();
        var animations = result.getAsJsonObject("animations");
        if (animations == null) {
            animations = new JsonObject();
            result.add("animations", animations);
        }
        for (Map.Entry<String, JsonObject> clip : overlay.json().entrySet()) {
            if (!overlay.merged().contains(clip.getKey())) {
                animations.add(clip.getKey(), clip.getValue().deepCopy());
            } else if (animations.get(clip.getKey()) instanceof JsonObject kept) {
                mergeBones(kept, clip.getValue());
            }
        }
        return result;
    }

    /** {@link #mergeBones(AnimationProto, AnimationProto)} on JSON: the merge clip's channels into {@code clip}. */
    private static void mergeBones(JsonObject clip, JsonObject overlay) {
        if (!(overlay.get("bones") instanceof JsonObject overlayBones)) {
            return;
        }
        var bones = clip.get("bones") instanceof JsonObject existing ? existing : new JsonObject();
        for (var entry : overlayBones.entrySet()) {
            if (!(entry.getValue() instanceof JsonObject channels)
                || CHANNELS.stream().noneMatch(channel -> given(channels.get(channel)))) {
                continue;
            }
            var bone = bones.get(entry.getKey()) instanceof JsonObject kept ? kept : new JsonObject();
            for (var channel : CHANNELS) {
                if (given(channels.get(channel))) {
                    bone.add(channel, channels.get(channel).deepCopy());
                }
            }
            bones.add(entry.getKey(), bone);
        }
        clip.add("bones", bones);
    }

    /**
     * A line on an overlay's merge clips for the import log: how many joined their set's clips, which were left out
     * because the set has no clip of the name, and which declare another length than the set's clip (which keeps its
     * own), given the set's clip lengths in seconds by name (NaN: unknown). Empty without merge clips.
     */
    static String mergeNote(Clips overlay, Map<String, Float> setSeconds) {
        if (overlay.merged().isEmpty()) {
            return "";
        }
        var own = new HashMap<String, Float>();
        for (var animation : overlay.file().animations) {
            own.put(animation.animationName, animation.animationLength / 20f);
        }
        var joined = 0;
        var missing = new ArrayList<String>();
        var lengths = new ArrayList<String>();
        for (var name : overlay.merged()) {
            var seconds = setSeconds.get(name);
            if (seconds == null) {
                missing.add(name);
                continue;
            }
            joined++;
            var declared = own.get(name);
            if (declared != null && known(declared) && known(seconds)
                && Math.abs(declared - seconds) > LENGTH_TOLERANCE) {
                lengths.add(String.format(Locale.ROOT, "%s %.2f s (set %.2f s)", name, declared, seconds));
            }
        }
        return "bone channels merged into " + joined + (joined == 1 ? " clip" : " clips")
            + (missing.isEmpty() ? "" : "; left out, the set has no clip of the name: " + String.join(", ", missing))
            + (lengths.isEmpty() ? "" : "; another length than the set's clip, which keeps its own: "
                + String.join(", ", lengths));
    }

    /** A set's clip lengths in seconds by name, for {@link #mergeNote}. */
    static Map<String, Float> seconds(@Nullable AnimationFileProto set) {
        var result = new HashMap<String, Float>();
        if (set != null) {
            set.animations().forEach(animation -> result.put(animation.name(), animation.length() / 20f));
        }
        return result;
    }

    /** A set's clip lengths in seconds by name from Bedrock animation JSON (NaN without "animation_length"). */
    static Map<String, Float> seconds(@Nullable JsonObject animations) {
        var result = new HashMap<String, Float>();
        if (animations != null) {
            for (var entry : animations.entrySet()) {
                var length = entry.getValue() instanceof JsonObject clip ? clip.get("animation_length") : null;
                result.put(entry.getKey(), length != null && length.isJsonPrimitive()
                    && length.getAsJsonPrimitive().isNumber() ? length.getAsFloat() : Float.NaN);
            }
        }
        return result;
    }

    /** A clip length that says something: finite and not YSM's stand-in for a clip without keyframes. */
    private static boolean known(float seconds) {
        return Float.isFinite(seconds) && seconds < Float.MAX_VALUE / 40f;
    }

    /**
     * {@link RawModelSource#findFile}, absent when a directory on the path is missing: a model folder read as a
     * {@link com.elfmcys.ysm.format.vfs.Directory} fails the lookup of a file below a directory that does not exist
     * (most models have no animations folder).
     */
    private static Optional<String> findFile(RawModelSource source, String path) {
        try {
            return source.findFile(path);
        } catch (UncheckedIOException error) {
            if (error.getCause() instanceof NoSuchFileException || error.getCause() instanceof NotDirectoryException) {
                return Optional.empty();
            }
            throw error;
        }
    }

    private static String join(String directory, String name) {
        return directory.isEmpty() ? name : directory + "/" + name;
    }
}
