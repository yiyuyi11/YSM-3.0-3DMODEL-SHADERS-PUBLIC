package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Arms from the HumanMega female motion (keyed by the author in Blender with AI assistance and brought back into
 * Unity, made for the author's own game in development; humanmegadata.py writes {@value #RESOURCE}, private) on the
 * clips the importer generates, humanoid.json "motion_set": "humanmega" (the default; "classic" leaves them alone).
 *
 * <p>
 * Only the arms change: clavicles, upper arms, forearms and hands. Trunk, head, hips and legs keep every key they have,
 * so locomotion timing, foot contacts and the walk and run starts and stops stay as they are. The data holds each arm
 * bone's turn from a neutral pose taken in the source's own chest frame; here it turns the model's rest arm the same
 * way under the clip's own chest (the "Arm" girdle bone posed by the clip), frame by frame, so the arms follow the
 * model's torso instead of copying the source's. The neutral pose is the imported rest pose (upper arms hanging 15
 * degrees out, elbows straight, palms toward the thighs), so a neutral source arm gives the model's rest arm whatever
 * pose (T, A) or twist bones the model file had.
 *
 * <p>
 * Loops of the legs (walk, run, sneak) take the source loop from the moment its left ankle is furthest ahead of the
 * hips at the moment the clip's own left ankle is, stretched to the clip's cycle; idles are stretched to their length.
 *
 * <p>
 * No broken arms: every local rotation is split into swing and twist about the bone; the clavicle keeps a small swing
 * only, the upper arm's roll is limited, the elbow is a hinge (flexion 0 to 150 degrees, at most a few degrees of
 * hyperextension or side bend), the forearm's roll and the wrist's are one pronation shared between forearm and hand
 * (as twist bones would share it) within the anatomical range, and the wrist bends within its range. Rotations stay on
 * one quaternion hemisphere and Euler branch from key to key, and a key that turns a bone more than
 * {@value #MAX_STEP} degrees in a 30 fps frame is eased between its neighbours. Forearms and hands that enter the
 * posed torso (the skinned mesh without arms, head and hair, as {@link HeldItems} measures it, above the hips) or the
 * head are swung out at the shoulder.
 *
 * <p>
 * The walk and run starts and stops ({@link LocoTransitions}) keep their own arms, cross-faded over
 * {@link #BLEND} seconds into the new arms of the stance they start from or end on, so each still meets its neighbour
 * exactly.
 */
final class HumanMegaArms {
    static final String RESOURCE = "humanmega_female.json";
    /** humanoid.json "motion_set" values. */
    static final String HUMANMEGA = "humanmega";
    static final String CLASSIC = "classic";

    /**
     * A generated clip and the source clip its arms come from; gait loops sync on the left foot, others stretch. body:
     * forearms and hands are pushed out of the torso (not for lying or swimming: the torso's horizontal slabs would cut
     * a lying body lengthwise).
     */
    private record Mapping(String clip, String source, boolean gait, float keyRate, boolean body) {
    }

    private static final List<Mapping> STANCES = List.of(new Mapping("idle", "Idle01", false, 15f, true),
        new Mapping("walk", "Run01_Forward", true, 30f, true), new Mapping("walk_back", "Run01_Backward", true, 30f, true),
        new Mapping("walk_slow", "Walk01_Forward", true, 30f, true),
        new Mapping("run", "Sprint01_Forward", true, 30f, true),
        new Mapping("sneak", "Crouch01_Walk_Forward", true, 30f, true),
        new Mapping("sneak_back", "Crouch01_Walk_Backward", true, 30f, true),
        new Mapping("sneaking", "Crouch01_Idle", false, 15f, true));
    /** Lying still and crawling ({@link HumanoidMotion#addProne}: vanilla crawling, Battlefield Movement's prone). */
    private static final List<Mapping> PRONE = List.of(new Mapping("climbing", "Prone01_Idle01", false, 15f, false),
        new Mapping("climb", "Prone01_Crawling01_Forward", true, 30f, false));
    /** YSM's builtin swimming clips, which imported models inherit: copied with the source's strokes on them. */
    private static final List<Mapping> SWIM = List.of(new Mapping("swim", "Swim01_Forward", false, 30f, false),
        new Mapping("swim_stand", "SwimIdle01", false, 30f, false));

    /** Seconds over which a start or stop goes from or into a stance's new arms. */
    private static final float BLEND = 0.25f;
    /** Joint limits, degrees. */
    private static final float CLAVICLE_SWING = 15f;
    private static final float UPPER_TWIST = 85f;
    private static final float ELBOW_FLEX = 150f;
    private static final float ELBOW_HYPER = 5f;
    private static final float ELBOW_SIDE = 5f;
    /** Elbow bends past this many degrees put their sideways part into the upper arm's roll, at most ELBOW_ROLL. */
    private static final float ROLL_FROM = 10f;
    private static final float ELBOW_ROLL = 60f;
    private static final float PRONATION = 90f;
    /** Share of the pronation the forearm takes; the hand turns the rest. */
    private static final float FOREARM_SHARE = 0.5f;
    private static final float WRIST_FLEX = 80f;
    private static final float WRIST_EXTEND = 70f;
    private static final float WRIST_DEVIATE = 35f;
    /** Largest turn of an arm bone in a 30 fps frame before the key is eased between its neighbours. */
    static final float MAX_STEP = 25f;
    /** Passes of world-step easing over a transition's cross-fades. */
    private static final int WORLD_PASSES = 12;
    /** Rounds of world easing from both ends over a one-shot that must arrive on its last key. */
    private static final int EASE_ROUNDS = 4;
    /** Pixels kept between forearm or hand and the torso or head. */
    private static final float MARGIN = 0.5f;
    private static final int PUSH_ITERATIONS = 8;

    private HumanMegaArms() {}

    /**
     * What the import made of the arms: the clips changed, each with its arm channels as they were before (a static
     * set's copy of the clip is replaced only where its arms are those, {@link RawModelAssembler}), every bone the arms
     * key (the clavicles are new in the clips), the clips added (builtin ones the model inherited), the clamps and
     * push-outs per clip for the log, or why nothing changed.
     */
    record Outcome(Map<String, JsonObject> classicArms, List<String> armBones, List<String> added, List<String> notes,
        @Nullable String skipped) {
        static Outcome off(String why) {
            return new Outcome(Map.of(), List.of(), List.of(), List.of(), why);
        }
    }

    // ---- source data -------------------------------------------------------------------------------------------

    /** A source clip: per frame the chest-relative turns by field. */
    private record SourceClip(boolean loop, float seconds, float strike, Quaternionf[][] frames) {
        /** The turn of field at seconds, between frames, wrapping for a loop. */
        Quaternionf at(int field, float time) {
            var count = frames.length;
            var at = loop ? time / seconds * count : Math.min(Math.max(time, 0f), seconds) / seconds * (count - 1);
            if (loop) {
                at -= (float)Math.floor(at / count) * count;
            }
            var i = Math.min((int)Math.floor(at), count - 1);
            var j = loop ? (i + 1) % count : Math.min(i + 1, count - 1);
            return new Quaternionf(frames[i][field]).slerp(frames[j][field], at - i);
        }
    }

    /** The arms by field and clip, and the crawls' pelvis and legs ("legs": hips, then thighs to toes) by theirs. */
    private record Source(Map<String, Integer> fields, Map<String, SourceClip> clips, Map<String, Integer> legFields,
        Map<String, SourceClip> legs, Map<String, float[][]> knees, float leg) {
    }

    @Nullable
    private static volatile Source data;
    private static volatile boolean missing;

    /** The resource, parsed once (null when the mod ships none). */
    @Nullable
    private static Source data() throws IOException {
        var loaded = data;
        if (loaded == null && !missing) {
            synchronized (HumanMegaArms.class) {
                loaded = data;
                if (loaded == null && !missing) {
                    loaded = load();
                    missing = loaded == null;
                    data = loaded;
                }
            }
        }
        return loaded;
    }

    @Nullable
    private static Source load() throws IOException {
        var stream = HumanMegaArms.class.getResourceAsStream(RESOURCE);
        if (stream == null) {
            return null;
        }
        JsonObject root;
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            root = JsonParser.parseReader(reader).getAsJsonObject();
        }
        var fields = fields(root);
        var legs = root.getAsJsonObject("legs");
        var legFields = legs == null ? Map.<String, Integer>of() : fields(legs);
        var knees = new HashMap<String, float[][]>();
        if (legs != null) {
            for (var entry : legs.getAsJsonObject("clips").entrySet()) {
                var rows = entry.getValue().getAsJsonObject().getAsJsonArray("knees");
                var heights = new float[rows.size()][2];
                for (var f = 0; f < rows.size(); f++) {
                    heights[f][0] = rows.get(f).getAsJsonArray().get(0).getAsFloat();
                    heights[f][1] = rows.get(f).getAsJsonArray().get(1).getAsFloat();
                }
                knees.put(entry.getKey(), heights);
            }
        }
        return new Source(fields, clips(root, fields.size()), legFields,
            legs == null ? Map.of() : clips(legs, legFields.size()), knees,
            legs == null ? 1f : legs.get("leg").getAsFloat());
    }

    private static Map<String, Integer> fields(JsonObject section) {
        var fields = new HashMap<String, Integer>();
        var names = section.getAsJsonArray("fields");
        for (var i = 0; i < names.size(); i++) {
            fields.put(names.get(i).getAsString(), i);
        }
        return fields;
    }

    private static Map<String, SourceClip> clips(JsonObject section, int count) {
        var clips = new HashMap<String, SourceClip>();
        for (var entry : section.getAsJsonObject("clips").entrySet()) {
            var clip = entry.getValue().getAsJsonObject();
            var rows = clip.getAsJsonArray("frames");
            var frames = new Quaternionf[rows.size()][count];
            for (var f = 0; f < rows.size(); f++) {
                var row = rows.get(f).getAsJsonArray();
                for (var k = 0; k < count; k++) {
                    frames[f][k] = new Quaternionf(row.get(4 * k).getAsFloat(), row.get(4 * k + 1).getAsFloat(),
                        row.get(4 * k + 2).getAsFloat(), row.get(4 * k + 3).getAsFloat()).normalize();
                }
            }
            clips.put(entry.getKey(), new SourceClip(clip.get("loop").getAsBoolean(), clip.get("seconds").getAsFloat(),
                clip.has("strike") ? clip.get("strike").getAsFloat() : 0f, frames));
        }
        return clips;
    }

    // ---- target skeleton ---------------------------------------------------------------------------------------

    /**
     * One arm of the imported skeleton: the girdle bone both arms hang from ("Arm"), the clavicle below it (null when
     * the upper arm hangs from the girdle itself), upper arm, forearm and hand, and their bone axes in the rest frame.
     */
    private static final class Arm {
        final boolean left;
        final String girdle;
        @Nullable
        final String clavicle;
        final String upper;
        final String fore;
        final String hand;
        final String locator;
        final int field;
        final Vector3f clavicleAxis;
        final Vector3f upperAxis;
        final Vector3f foreAxis;
        /** The elbow's hinge in the rest frame: flexion turns the forearm forward about it. */
        final Vector3f hinge;

        Arm(EndfieldLocomotion.Target target, boolean left, Map<String, Integer> fields) {
            this.left = left;
            var side = left ? "Left" : "Right";
            upper = side + "Arm";
            fore = side + "ForeArm";
            hand = side + "Hand";
            locator = side + "HandLocator";
            String below = upper;
            String above = target.bone(upper).parent();
            while (above != null && !above.equals("Arm")) {
                below = above;
                above = target.bone(above).parent();
            }
            girdle = above != null ? "Arm" : target.bone(upper).parent();
            clavicle = above != null && !below.equals(upper) ? below : null;
            field = fields.getOrDefault((left ? "l" : "r") + "clav", -1);
            clavicleAxis = clavicle == null ? new Vector3f(0, 1, 0)
                : direction(target.pivot(clavicle), target.pivot(upper));
            upperAxis = direction(target.pivot(upper), target.pivot(fore));
            foreAxis = direction(target.pivot(fore), target.pivot(hand));
            hinge = new Vector3f(1, 0, 0).sub(new Vector3f(foreAxis).mul(foreAxis.x)).normalize();
        }

        List<String> bones() {
            return clavicle == null ? List.of(upper, fore, hand) : List.of(clavicle, upper, fore, hand);
        }

        /** Clavicle (null without one), upper arm, forearm and hand: the order of the source's fields. */
        String[] chain() {
            return new String[] {clavicle, upper, fore, hand};
        }
    }

    private static Vector3f direction(Vector3f from, Vector3f to) {
        var d = new Vector3f(to).sub(from);
        return d.lengthSquared() < 1e-12f ? new Vector3f(0, -1, 0) : d.normalize();
    }

    /** The clavicle a side's arm hangs from below the shoulder girdle, as the stances key it; null without one. */
    static @Nullable String clavicle(EndfieldLocomotion.Target target, boolean left) {
        return new Arm(target, left, Map.of()).clavicle;
    }

    /** A model's skinned mesh as the importer finishes it (bone names, positions, four joints and weights per vertex). */
    record Mesh(List<String> names, FloatArrayList positions, IntArrayList joints, FloatArrayList weights) {
    }

    // ---- entry -------------------------------------------------------------------------------------------------

    /**
     * Puts the source arms into the stances the import generated (authored clips stay), then cross-fades the loco
     * transitions' arms into them at their joins. The mesh is the finished one, as {@link HeldItems} takes it.
     */
    static Outcome addTo(JsonObject animations, Set<String> authored, Map<String, LocoTransitions.Join> joins,
        Map<String, TaczRetarget.Bone> skeleton, List<String> boneNames, FloatArrayList positions, IntArrayList joints,
        FloatArrayList weights) throws IOException {
        var source = data();
        if (source == null) {
            return Outcome.off("the mod ships no HumanMega data");
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var arms = new Arm[] {new Arm(target, true, source.fields), new Arm(target, false, source.fields)};
        var body = new HeldItems.Body(skeleton, boneNames, positions, joints, weights, trunk(skeleton, boneNames, arms));
        var head = Head.of(skeleton, boneNames, positions, joints, weights);
        var classic = new LinkedHashMap<String, JsonObject>();
        var notes = new ArrayList<String>();
        var stances = new HashMap<String, Sampled>();
        for (var mapping : STANCES) {
            var element = animations.get(mapping.clip);
            var clip = source.clips.get(mapping.source);
            if (element == null || !element.isJsonObject() || authored.contains(mapping.clip) || clip == null) {
                continue;
            }
            var json = element.getAsJsonObject();
            classic.put(mapping.clip, armChannels(json, arms));
            var solver = new Solver(target, arms, body, head, source, json);
            var sampled = solver.stance(mapping, clip);
            sampled.write(json, target, true);
            stances.put(mapping.clip, sampled);
            notes.add(mapping.clip + " <- " + mapping.source + solver.stats.summary());
        }
        for (var entry : joins.entrySet()) {
            var element = animations.get(entry.getKey());
            if (element == null || !element.isJsonObject() || authored.contains(entry.getKey())) {
                continue;
            }
            var json = element.getAsJsonObject();
            var join = entry.getValue();
            var solver = new Solver(target, arms, body, head, source, json);
            var blended = solver.transition(join, stances);
            if (blended == null) {
                continue;
            }
            classic.put(entry.getKey(), armChannels(json, arms));
            blended.write(json, target, false);
            // A stomp's stop or settle: HeldItems poses the arms by the same clip without the stomp.
            if (join.body() != null) {
                blended.write(join.body(), target, false);
            }
            notes.add(entry.getKey() + solver.stats.summary());
        }
        if (classic.isEmpty()) {
            return Outcome.off("no generated stance to change");
        }
        var armBones = new ArrayList<String>();
        for (var arm : arms) {
            armBones.addAll(arm.bones());
        }
        return new Outcome(classic, armBones, List.of(), notes, null);
    }

    /**
     * The lying and crawling clips once {@link HumanoidMotion#addProne} has made them (before its transitions take
     * climbing's first frame), and swimming: YSM's builtin swim and swim_stand, which the model would inherit, copied
     * into the set with the source's strokes on their arms. Adds to what {@link #addTo} did; nothing when it did
     * nothing.
     */
    static Outcome addLate(JsonObject animations, Set<String> authored, Outcome earlier,
        Map<String, TaczRetarget.Bone> skeleton, List<String> boneNames, FloatArrayList positions, IntArrayList joints,
        FloatArrayList weights) throws IOException {
        var source = data();
        if (earlier.skipped() != null || source == null) {
            return earlier;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var arms = new Arm[] {new Arm(target, true, source.fields), new Arm(target, false, source.fields)};
        var body = new HeldItems.Body(skeleton, boneNames, positions, joints, weights, trunk(skeleton, boneNames, arms));
        var classic = new LinkedHashMap<>(earlier.classicArms());
        var notes = new ArrayList<>(earlier.notes());
        var added = new ArrayList<>(earlier.added());
        var mappings = new ArrayList<>(PRONE);
        for (var mapping : SWIM) {
            if (!animations.has(mapping.clip) && !authored.contains(mapping.clip)) {
                animations.add(mapping.clip, HumanoidMotion.defaultClip(mapping.clip));
                added.add(mapping.clip);
                mappings.add(mapping);
            }
        }
        for (var mapping : mappings) {
            var element = animations.get(mapping.clip);
            var clip = source.clips.get(mapping.source);
            if (element == null || !element.isJsonObject() || authored.contains(mapping.clip) || clip == null) {
                continue;
            }
            var json = element.getAsJsonObject();
            if (!added.contains(mapping.clip)) {
                classic.put(mapping.clip, armChannels(json, arms));
            }
            var solver = new Solver(target, arms, body, null, source, json);
            solver.stance(mapping, clip).write(json, target, true);
            notes.add(mapping.clip + " <- " + mapping.source + solver.stats.summary());
            if (PRONE.contains(mapping)) {
                proneHeld(json);
            }
            // Crawling: the pelvis and legs of the same crawl, in step with its arms.
            if (mapping.gait && PRONE.contains(mapping)) {
                var legs = crawlLegs(json, mapping.source, skeleton);
                if (legs != null) {
                    notes.add(mapping.clip + " legs <- " + mapping.source + legs);
                }
            }
        }
        return new Outcome(classic, earlier.armBones(), added, notes, null);
    }

    /**
     * Lying and crawling with an item that is not a gun (the rifle prone's held choices, {@link ProneGunStyle}): the
     * right arm and forearm keep the source's arm whatever the hand holds, the hand takes HeldItems' grip for the item's
     * class over it (as a moving stance holds items, {@link HeldItems#mainHandGrip}), the RightHandLocator rests as in
     * the standing holds (no rifle turn), and the left arm stays free unless a TACZ gun is in hand (a gun's fitted prone
     * clips key no hands: today's support arm stays under them).
     */
    private static void proneHeld(JsonObject clip) {
        var bones = clip.getAsJsonObject("bones");
        for (var side : List.of("Right", "Left")) {
            for (var part : List.of("Arm", "ForeArm", "Hand")) {
                var channels = bones.getAsJsonObject(side + part);
                if (channels != null && channels.has("rotation")) {
                    channels.add("rotation", rechoose(channels.get("rotation"), side.equals("Right"),
                        part.equals("Hand")));
                }
            }
        }
        var locator = bones.getAsJsonObject("RightHandLocator");
        if (locator != null) {
            locator.remove("rotation");
        }
    }

    /** A held-choice channel with every key's components chosen again ({@link #proneHeld}). */
    private static com.google.gson.JsonElement rechoose(com.google.gson.JsonElement channel, boolean right,
        boolean hand) {
        if (channel.isJsonArray()) {
            return rechooseKey(channel.getAsJsonArray(), right, hand);
        }
        if (!channel.isJsonObject()) {
            return channel;
        }
        var result = new JsonObject();
        for (var entry : channel.getAsJsonObject().entrySet()) {
            var value = entry.getValue();
            result.add(entry.getKey(), value.isJsonArray() ? rechooseKey(value.getAsJsonArray(), right, hand) : value);
        }
        return result;
    }

    /**
     * One key: "held ? rifle : free" becomes the free number (right arm, forearm), HeldItems' grip over the free value
     * (right hand), "ctrl.tac_hold_gun ? rifle : free" (left); anything else stays.
     */
    private static com.google.gson.JsonArray rechooseKey(com.google.gson.JsonArray key, boolean right, boolean hand) {
        var result = new com.google.gson.JsonArray();
        for (var axis = 0; axis < key.size(); axis++) {
            var component = key.get(axis);
            var matcher = component.isJsonPrimitive() && component.getAsJsonPrimitive().isString()
                ? Held.CHOICE.matcher(component.getAsString().trim()) : null;
            if (matcher == null || !matcher.matches()) {
                result.add(component);
            } else if (!right) {
                result.add("ctrl.tac_hold_gun ? " + matcher.group(2) + " : " + matcher.group(3));
            } else if (hand) {
                result.add(HeldItems.mainHandGrip(axis, matcher.group(3)));
            } else {
                result.add(Float.parseFloat(matcher.group(3)));
            }
        }
        return result;
    }

    /** The overlay clips that own the arms while they play; the stances' clavicle swing must not leak under them. */
    private static final java.util.regex.Pattern ARM_OVERLAYS = java.util.regex.Pattern.compile("^(swing|use_|hold_).*");

    /**
     * Rests the clavicles in every generated swing, use and hold clip that keys an arm but not its clavicle: those
     * controllers replace only the bones they key, and their arm poses were fitted with the clavicles at rest.
     */
    static void restClavicles(JsonObject animations, Set<String> authored, Outcome outcome) {
        var clavicles = new ArrayList<String>();
        for (var bone : outcome.armBones()) {
            if (!bone.matches("(Left|Right)(Arm|ForeArm|Hand)")) {
                clavicles.add(bone);
            }
        }
        if (clavicles.isEmpty()) {
            return;
        }
        for (var entry : animations.entrySet()) {
            if (authored.contains(entry.getKey()) || !ARM_OVERLAYS.matcher(entry.getKey()).matches()
                || !entry.getValue().isJsonObject() || !entry.getValue().getAsJsonObject().has("bones")) {
                continue;
            }
            var bones = entry.getValue().getAsJsonObject().getAsJsonObject("bones");
            for (var side : List.of("Left", "Right")) {
                if (!bones.has(side + "Arm")) {
                    continue;
                }
                for (var clavicle : clavicles) {
                    if (!bones.has(clavicle) && clavicleOf(clavicle, side, outcome)) {
                        var channels = new JsonObject();
                        var zero = new com.google.gson.JsonArray();
                        zero.add(0);
                        zero.add(0);
                        zero.add(0);
                        channels.add("rotation", zero);
                        bones.add(clavicle, channels);
                    }
                }
            }
        }
    }

    /** Whether clavicle is the one the side's arm hangs from (the arm bones are listed clavicle first, per side). */
    private static boolean clavicleOf(String clavicle, String side, Outcome outcome) {
        var bones = outcome.armBones();
        var at = bones.indexOf(clavicle);
        return at >= 0 && at + 1 < bones.size() && bones.get(at + 1).equals(side + "Arm");
    }

    /**
     * Why a static set's clip is not the generated one before the HumanMega arms (null when it is): every key but the
     * bones as generated, trunk, head and legs as generated, its arm channels on their free branch (held-item choices
     * aside) those the generated clip had before, and no clavicle keys (the arms add them).
     */
    static @Nullable String mismatch(com.google.gson.JsonElement shipped, com.google.gson.JsonElement generated,
        JsonObject classicArms, List<String> armBones) {
        if (shipped == null || !shipped.isJsonObject() || generated == null || !generated.isJsonObject()) {
            return "missing";
        }
        // Through JSON text, as the shipped file was written: float keys parse back as their decimal strings.
        var a = JsonParser.parseString(shipped.toString()).getAsJsonObject();
        var b = JsonParser.parseString(generated.toString()).getAsJsonObject();
        var keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (var key : keys) {
            if (!key.equals("bones") && !java.util.Objects.equals(a.get(key), b.get(key))) {
                return "another " + key;
            }
        }
        var bonesA = a.getAsJsonObject("bones");
        var bonesB = b.getAsJsonObject("bones");
        if (bonesA == null || bonesB == null) {
            return "no bones";
        }
        var names = new TreeSet<>(bonesA.keySet());
        names.addAll(bonesB.keySet());
        for (var bone : names) {
            var mine = bonesA.get(bone);
            if (!armBones.contains(bone)) {
                if (!java.util.Objects.equals(mine, bonesB.get(bone))) {
                    return "differs at " + bone;
                }
                continue;
            }
            var classic = classicArms.get(bone);
            if (classic == null) {
                if (mine != null) {
                    return "keys " + bone;
                }
                continue;
            }
            if (mine == null || !mine.isJsonObject() || !mine.getAsJsonObject().has("rotation")
                || !LocoTransitions.free(mine.getAsJsonObject().get("rotation"))
                    .equals(LocoTransitions.free(JsonParser.parseString(classic.toString())))) {
                return "other arms at " + bone;
            }
        }
        return null;
    }

    private static final java.util.regex.Pattern BREAST = java.util.regex.Pattern.compile("(?i)breast|bust|胸|乳|oppai");

    /**
     * The bones whose skin is the torso arms must stay out of, by index into names: the trunk (every ancestor of the
     * shoulder girdle, the neck, the waist and the spine, and the clavicles) and breast bones on it; cloth, hair and
     * other spring chains hanging from the trunk are left out, an arm may swing over a coat.
     */
    private static boolean[] trunk(Map<String, TaczRetarget.Bone> skeleton, List<String> names, Arm[] arms) {
        var trunk = new java.util.HashSet<String>();
        for (var start : List.of("Arm", "AllHead", "DownBody", "UpBody", "UpperBody")) {
            for (var current = start; current != null && skeleton.containsKey(current);
                current = skeleton.get(current).parent()) {
                trunk.add(current);
            }
        }
        for (var arm : arms) {
            if (arm.clavicle != null) {
                for (var current = skeleton.get(arm.upper).parent(); current != null && !current.equals("Arm");
                    current = skeleton.get(current).parent()) {
                    trunk.add(current);
                }
            }
        }
        var keep = new boolean[names.size()];
        for (var i = 0; i < names.size(); i++) {
            var name = names.get(i);
            keep[i] = trunk.contains(name);
            if (!keep[i] && BREAST.matcher(name).find()) {
                for (var current = skeleton.containsKey(name) ? skeleton.get(name).parent() : null; current != null;
                    current = skeleton.containsKey(current) ? skeleton.get(current).parent() : null) {
                    if (trunk.contains(current)) {
                        keep[i] = true;
                        break;
                    }
                }
            }
        }
        return keep;
    }

    /** The clip's arm channels (rotation), for the outcome. */
    private static JsonObject armChannels(JsonObject clip, Arm[] arms) {
        var result = new JsonObject();
        var bones = clip.getAsJsonObject("bones");
        for (var arm : arms) {
            for (var bone : arm.bones()) {
                var channels = bones.get(bone);
                if (channels != null && channels.isJsonObject() && channels.getAsJsonObject().has("rotation")) {
                    result.add(bone, channels.getAsJsonObject().get("rotation").deepCopy());
                }
            }
        }
        return result;
    }

    // ---- sampled arms ------------------------------------------------------------------------------------------

    /** Local rotations of the arm bones at key times over a clip of length seconds. */
    private static final class Sampled {
        final float seconds;
        final float[] times;
        final Map<String, Quaternionf[]> locals = new LinkedHashMap<>();

        Sampled(float seconds, float[] times) {
            this.seconds = seconds;
            this.times = times;
        }

        /** The local rotation of bone at time, between keys (wrapping over a loop of seconds). */
        Quaternionf at(String bone, float time, Quaternionf rest) {
            var keys = locals.get(bone);
            if (keys == null) {
                return new Quaternionf(rest);
            }
            var t = time - (float)Math.floor(time / seconds) * seconds;
            var n = times.length;
            for (var i = 0; i < n; i++) {
                var next = i + 1 < n ? times[i + 1] : seconds;
                if (t <= next + 1e-6f) {
                    var span = Math.max(next - times[i], 1e-6f);
                    var to = i + 1 < n ? keys[i + 1] : keys[0];
                    return new Quaternionf(keys[i]).slerp(to, Math.min(Math.max((t - times[i]) / span, 0f), 1f));
                }
            }
            return new Quaternionf(keys[n - 1]);
        }

        /**
         * Writes the arm channels into clip; a loop closes on its first key. A channel whose values were held-item
         * choices ({@link Held}) keeps its choices with the new pose as the free one.
         */
        void write(JsonObject clip, EndfieldLocomotion.Target target, boolean loop) {
            write(clip, target, loop, null);
        }

        /**
         * {@link #write}, a one-shot's last key written as end has it per bone (keyframe degrees of the same turn, the
         * clip it hands over to): the keys before move onto that Euler branch where it costs least.
         */
        void write(JsonObject clip, EndfieldLocomotion.Target target, boolean loop, @Nullable Map<String, float[]> end) {
            var keys = new EndfieldLocomotion.Keys(target);
            for (var entry : locals.entrySet()) {
                for (var i = 0; i < times.length; i++) {
                    keys.rotation(entry.getKey(), times[i], new Matrix3f().set(entry.getValue()[i]));
                }
                var value = end == null || loop ? null : end.get(entry.getKey());
                if (value != null) {
                    keys.spliceTo(entry.getKey(), times[times.length - 1], value);
                    keys.raw(entry.getKey(), "rotation", times[times.length - 1], value);
                }
            }
            var written = keys.clip(seconds, loop).getAsJsonObject("bones");
            var bones = clip.getAsJsonObject("bones");
            for (var entry : written.entrySet()) {
                var channels = bones.has(entry.getKey()) ? bones.getAsJsonObject(entry.getKey()) : new JsonObject();
                var fresh = entry.getValue().getAsJsonObject().getAsJsonObject("rotation");
                var held = channels.has("rotation") ? Held.of(channels.get("rotation")) : null;
                channels.add("rotation", held == null ? fresh : held.merge(fresh));
                bones.add(entry.getKey(), channels);
            }
        }
    }

    /**
     * An arm channel whose components are held-item choices, "condition ? held : free" (the rifle prone's lying and
     * crawling): per component its condition, and the held values over the channel's key times.
     */
    private record Held(String[] conditions, float[] times, float[][] held) {
        private static final java.util.regex.Pattern CHOICE =
            java.util.regex.Pattern.compile("^(.+?) \\? (-?[0-9]+(?:\\.[0-9]+)?) : (-?[0-9]+(?:\\.[0-9]+)?)$");

        /** The choices of a rotation channel, or null where its values are anything else. */
        static @Nullable Held of(com.google.gson.JsonElement channel) {
            var entries = new TreeMap<Float, com.google.gson.JsonElement>();
            if (channel.isJsonArray()) {
                entries.put(0f, channel);
            } else if (channel.isJsonObject()) {
                for (var entry : channel.getAsJsonObject().entrySet()) {
                    var value = entry.getValue();
                    if (value.isJsonObject()) {
                        value = value.getAsJsonObject().has("post") ? value.getAsJsonObject().get("post")
                            : value.getAsJsonObject().get("pre");
                    }
                    try {
                        entries.put(Float.parseFloat(entry.getKey()), value);
                    } catch (NumberFormatException notTime) {
                        return null;
                    }
                }
            }
            if (entries.isEmpty()) {
                return null;
            }
            String[] conditions = null;
            var times = new float[entries.size()];
            var held = new float[entries.size()][3];
            var k = 0;
            for (var entry : entries.entrySet()) {
                if (entry.getValue() == null || !entry.getValue().isJsonArray() || entry.getValue().getAsJsonArray().size() != 3) {
                    return null;
                }
                var found = new String[3];
                for (var axis = 0; axis < 3; axis++) {
                    var component = entry.getValue().getAsJsonArray().get(axis);
                    var matcher = component.isJsonPrimitive() && component.getAsJsonPrimitive().isString()
                        ? CHOICE.matcher(component.getAsString().trim()) : null;
                    if (matcher == null || !matcher.matches()) {
                        return null;
                    }
                    found[axis] = matcher.group(1);
                    held[k][axis] = Float.parseFloat(matcher.group(2));
                }
                conditions = conditions == null ? found : conditions;
                times[k++] = entry.getKey();
            }
            return new Held(conditions, times, held);
        }

        /** The held values at time, linear between keys. */
        float[] at(float time) {
            if (times.length == 1 || time <= times[0]) {
                return held[0];
            }
            for (var i = 1; i < times.length; i++) {
                if (time <= times[i]) {
                    var f = (time - times[i - 1]) / Math.max(times[i] - times[i - 1], 1e-6f);
                    var result = new float[3];
                    for (var axis = 0; axis < 3; axis++) {
                        result[axis] = held[i - 1][axis] + (held[i][axis] - held[i - 1][axis]) * f;
                    }
                    return result;
                }
            }
            return held[times.length - 1];
        }

        /** fresh's keys as choices: held as before, the new pose free. */
        JsonObject merge(JsonObject fresh) {
            var result = new JsonObject();
            for (var entry : fresh.entrySet()) {
                var held = at(Float.parseFloat(entry.getKey()));
                var values = entry.getValue().getAsJsonArray();
                var choices = new com.google.gson.JsonArray();
                for (var axis = 0; axis < 3; axis++) {
                    choices.add(String.format(Locale.ROOT, "%s ? %.3f : %.3f", conditions[axis], held[axis],
                        values.get(axis).getAsFloat()));
                }
                result.add(entry.getKey(), choices);
            }
            return result;
        }
    }

    // ---- solving -----------------------------------------------------------------------------------------------

    /** Clamps, push-outs and eased steps over one clip. */
    private static final class Stats {
        final Map<String, Integer> clamps = new TreeMap<>();
        int keys;
        int eased;
        float pushedPx;
        int pushed;

        void clamp(String what) {
            clamps.merge(what, 1, Integer::sum);
        }

        void reset() {
            clamps.clear();
            keys = 0;
            eased = 0;
            pushedPx = 0f;
            pushed = 0;
        }

        String summary() {
            var text = new StringBuilder(String.format(Locale.ROOT, " (%d keys", keys));
            if (!clamps.isEmpty()) {
                text.append(", clamped ").append(clamps);
            }
            if (pushed > 0) {
                text.append(String.format(Locale.ROOT, ", %d pushed out of the body (up to %.2f px)", pushed, pushedPx));
            }
            if (eased > 0) {
                text.append(", ").append(eased).append(" eased steps");
            }
            return text.append(')').toString();
        }
    }

    /** The head as a sphere at rest (pixels): its skinned vertices without hair, centre and 80th-percentile radius. */
    private record Head(Vector3f centre, float radius) {
        private static final java.util.regex.Pattern HAIR = java.util.regex.Pattern.compile("(?i)hair|髪");

        static @Nullable Head of(Map<String, TaczRetarget.Bone> skeleton, List<String> names, FloatArrayList positions,
            IntArrayList joints, FloatArrayList weights) {
            var onHead = new boolean[names.size()];
            for (var i = 0; i < names.size(); i++) {
                var hair = false;
                var head = false;
                for (var current = names.get(i); current != null; ) {
                    hair |= HAIR.matcher(current).find();
                    if (current.equals("Head")) {
                        head = true;
                        break;
                    }
                    var bone = skeleton.get(current);
                    current = bone == null ? null : bone.parent();
                }
                onHead[i] = head && !hair;
            }
            var points = new ArrayList<Vector3f>();
            var centre = new Vector3f();
            for (var vertex = 0; vertex < positions.size() / 3; vertex++) {
                var strongest = 0;
                for (var k = 1; k < 4; k++) {
                    if (weights.getFloat(vertex * 4 + k) > weights.getFloat(vertex * 4 + strongest)) {
                        strongest = k;
                    }
                }
                var joint = joints.getInt(vertex * 4 + strongest);
                if (joint >= 0 && joint < onHead.length && onHead[joint]) {
                    var point = new Vector3f(positions.getFloat(vertex * 3), positions.getFloat(vertex * 3 + 1),
                        positions.getFloat(vertex * 3 + 2)).mul(16f);
                    if (point.isFinite()) {
                        points.add(point);
                        centre.add(point);
                    }
                }
            }
            if (points.size() < 16) {
                return null;
            }
            centre.div(points.size());
            var distances = new float[points.size()];
            for (var i = 0; i < distances.length; i++) {
                distances[i] = points.get(i).distance(centre);
            }
            java.util.Arrays.sort(distances);
            return new Head(centre, distances[(int)(distances.length * 0.8f)]);
        }
    }

    private static final class Solver {
        final EndfieldLocomotion.Target target;
        final Arm[] arms;
        final HeldItems.Body body;
        @Nullable
        final Head head;
        final Source source;
        final HeldItems.Pose pose;
        final JsonObject clip;
        final float length;
        final Stats stats = new Stats();
        /** Whether forearms and hands are pushed out of the torso ({@link Mapping#body}). */
        boolean pushes = true;
        /** Whether clavicles may take keys at all ({@link #keysClavicle}); gun clips leave them as the clip has them. */
        boolean clavicles = true;
        /**
         * A turn of the arm below the clavicle in the chest's frame (tool swings: the strike aimed at today's strike),
         * or null.
         */
        @Nullable
        Quaternionf aim;
        /** The pronation each arm (left first) took at the key fitted before, radians; 0 before the first. */
        private final float[] pronated = new float[2];

        Solver(EndfieldLocomotion.Target target, Arm[] arms, HeldItems.Body body, @Nullable Head head, Source source,
            JsonObject clip) {
            this.target = target;
            this.arms = arms;
            this.body = body;
            this.head = head;
            this.source = source;
            this.clip = clip;
            this.pose = new HeldItems.Pose(clip);
            this.length = length(clip);
        }

        /**
         * Whether the arm's clavicle takes keys: not where the clip turns the girdle itself (the rifle prone moves both
         * arms as one there); the clavicle then stays as the clip has it and the arm hangs from it.
         */
        boolean keysClavicle(Arm arm) {
            return clavicles && arm.clavicle != null && !pose.channels.containsKey(arm.girdle);
        }

        List<String> bones(Arm arm) {
            return keysClavicle(arm) ? arm.bones() : List.of(arm.upper, arm.fore, arm.hand);
        }

        /**
         * The arms of a stance over its own cycle; a clip without a cycle (one pose) gets the source clip's, the arms
         * moving under its still trunk. Keys fall where the clip's own arm keys hold held-item choices, else evenly at
         * the mapping's rate.
         */
        Sampled stance(Mapping mapping, SourceClip clip) {
            pushes = mapping.body;
            var seconds = length > 0.1f ? length : clip.seconds;
            var times = heldTimes(seconds);
            if (times == null) {
                var count = Math.max(4, Math.round(seconds * mapping.keyRate));
                times = new float[count];
                for (var k = 0; k < count; k++) {
                    times[k] = seconds * k / count;
                }
            }
            var count = times.length;
            var shift = mapping.gait ? clip.strike - strike() : 0f;
            var sampled = new Sampled(seconds, times);
            for (var arm : arms) {
                for (var bone : bones(arm)) {
                    sampled.locals.put(bone, new Quaternionf[count]);
                }
            }
            for (var k = 0; k < count; k++) {
                var phase = times[k] / seconds + shift;
                var at = (phase - (float)Math.floor(phase)) * clip.seconds;
                for (var arm : arms) {
                    solve(arm, times[k], clip, at, sampled, k);
                }
            }
            stats.keys = count;
            ease(sampled, true);
            return sampled;
        }

        /**
         * The key times of the clip's arm channels where their values are held-item choices over time (the rifle
         * prone's crawl), before the loop's end; null when there are none.
         */
        float @Nullable [] heldTimes(float seconds) {
            var times = new TreeSet<Float>();
            for (var arm : arms) {
                for (var bone : List.of(arm.upper, arm.fore, arm.hand)) {
                    var channel = pose.channels.get(bone);
                    var raw = clip.getAsJsonObject("bones").getAsJsonObject(bone);
                    if (channel != null && !channel.constant && raw != null && raw.has("rotation")
                        && Held.of(raw.get("rotation")) != null) {
                        for (var time : channel.times) {
                            if (time < seconds - 1e-4f) {
                                times.add(time);
                            }
                        }
                    }
                }
            }
            if (times.isEmpty()) {
                return null;
            }
            var result = new float[times.size()];
            var i = 0;
            for (var time : times) {
                result[i++] = time;
            }
            return result;
        }

        /** Phase (0..1) of the clip's cycle at which its left ankle is furthest ahead of the left hip. */
        float strike() {
            var samples = 240;
            var best = Float.MAX_VALUE;
            var bestAt = 0;
            var ahead = new float[samples];
            for (var s = 0; s < samples; s++) {
                var time = length * s / samples;
                var frame = new HeldItems.Frame(body, pose.keys(time), pose.rootOffset(time), pose.offsets(time));
                ahead[s] = frame.point("LeftFoot").z - frame.point("LeftLeg").z;
                if (ahead[s] < best) {
                    best = ahead[s];
                    bestAt = s;
                }
            }
            var a = ahead[(bestAt + samples - 1) % samples];
            var b = ahead[bestAt];
            var c = ahead[(bestAt + 1) % samples];
            var d = a - 2 * b + c;
            var shift = d > 1e-9f ? 0.5f * (a - c) / d : 0f;
            var phase = (bestAt + shift) / samples;
            return phase - (float)Math.floor(phase);
        }

        /** The chest's turn from rest at clip time: the bone the arm's shoulder girdle hangs from, as the clip poses it. */
        Matrix3f chest(Arm arm, float time) {
            var chestBone = target.bone(arm.girdle).parent() != null ? target.bone(arm.girdle).parent() : arm.girdle;
            return pose.frame(body, time).rotation(chestBone).mul(new Matrix3f(restWorld(chestBone)).transpose());
        }

        /** Solves one arm at clip time from the source clip at sourceTime into sampled's key k. */
        void solve(Arm arm, float time, SourceClip clip, float sourceTime, Sampled sampled, int k) {
            var chest = chest(arm, time);
            // World rotations the source asks for: chest * turn * rest world.
            var wanted = new Matrix3f[4];
            var names = arm.chain();
            for (var i = keysClavicle(arm) ? 0 : 1; i < 4; i++) {
                if (names[i] != null) {
                    var turn = new Matrix3f().set(clip.at(arm.field + i, sourceTime));
                    wanted[i] = new Matrix3f(chest).mul(i > 0 && aim != null ? new Matrix3f().set(aim).mul(turn) : turn)
                        .mul(restWorld(names[i]));
                }
            }
            fit(arm, time, wanted, sampled, k);
        }

        /**
         * Fits one arm at clip time to the world rotations wanted for clavicle, upper arm, forearm and hand (the
         * clavicle's null when the arm has none): within the joint limits, out of torso and head, into sampled's key k.
         */
        void fit(Arm arm, float time, Matrix3f[] wanted, Sampled sampled, int k) {
            var keys = new HashMap<>(pose.frame(body, time).keys);
            var locals = new HashMap<String, Matrix3f>();
            // Clavicle: a small swing only.
            if (keysClavicle(arm)) {
                var parent = parentWorld(arm.clavicle, keys, locals);
                var local = new Matrix3f(parent).transpose().mul(wanted[0]);
                locals.put(arm.clavicle, swingOnly(local, rest(arm.clavicle), arm.clavicleAxis, CLAVICLE_SWING,
                    "clavicle"));
            }
            // Upper arm: its direction and roll, the roll limited. An elbow bends one way only, so the sideways part
            // of the source's elbow bend becomes more roll of the upper arm, which turns the elbow's hinge to carry the
            // forearm where the source points it.
            var upperParent = parentWorld(arm.upper, keys, locals);
            var upper = limitTwist(new Matrix3f(upperParent).transpose().mul(wanted[1]), rest(arm.upper),
                arm.upperAxis, UPPER_TWIST, "upper arm roll");
            locals.put(arm.upper, upper);
            var foreRest = rest(arm.fore);
            var foreAxisParent = new Vector3f(arm.foreAxis).mul(foreRest);
            var hingeParent = new Vector3f(arm.hinge).mul(foreRest);
            var across = new Vector3f(foreAxisParent).cross(hingeParent).normalize();
            var bend = rotationVector(swing(foreRelative(arm, keys, locals, wanted[2]), foreAxisParent));
            var flex = bend.dot(hingeParent);
            var side = bend.dot(across);
            if (flex > Math.toRadians(ROLL_FROM)) {
                var roll = (float)Math.atan2(side, flex);
                var max = (float)Math.toRadians(ELBOW_ROLL);
                upper = limitTwist(new Matrix3f(upper).mul(new Matrix3f().set(axisAngle(arm.upperAxis,
                    Math.max(-max, Math.min(max, roll))))), rest(arm.upper), arm.upperAxis, UPPER_TWIST,
                    "upper arm roll");
                locals.put(arm.upper, upper);
            }
            // Forearm: a hinge, no roll yet; the pronation is shared below.
            var foreRelative = foreRelative(arm, keys, locals, wanted[2]);
            var foreTwist = twist(foreRelative, foreAxisParent);
            var foreSwing = new Quaternionf(foreRelative).mul(axisAngle(foreAxisParent, -foreTwist));
            foreSwing = hingeOnly(foreSwing, foreAxisParent, hingeParent);
            // Hand relative to the untwisted forearm: its roll about the forearm is the pronation.
            var foreUntwisted = new Matrix3f().set(foreSwing).mul(foreRest);
            locals.put(arm.fore, foreUntwisted);
            var handParent = parentWorld(arm.hand, keys, locals);
            var handLocal = new Matrix3f(handParent).transpose().mul(wanted[3]);
            var handRest = rest(arm.hand);
            var handRelative = quat(new Matrix3f(handLocal).mul(new Matrix3f(handRest).transpose()));
            var handAxis = new Vector3f(arm.foreAxis).mul(new Matrix3f(handParent).transpose()
                .mul(parentWorld(arm.fore, keys, locals)).mul(foreUntwisted));
            handAxis.normalize();
            var pronation = twist(handRelative, handAxis);
            var handSwing = new Quaternionf(handRelative).mul(axisAngle(handAxis, -pronation));
            var limit = (float)Math.toRadians(PRONATION);
            var slot = arm.left ? 0 : 1;
            if (Math.abs(pronation) > limit) {
                stats.clamp("pronation");
                // Out of range on the other side than the key before's limit, without passing the free range between:
                // the hand rolled on past half a turn, so it keeps that limit (no forearm swap between keys).
                var sign = Math.signum(pronation);
                if (Math.abs(pronated[slot]) >= limit - 1e-4f && Math.signum(pronated[slot]) != sign) {
                    sign = Math.signum(pronated[slot]);
                }
                pronation = sign * limit;
            }
            pronated[slot] = pronation;
            handSwing = wrist(handSwing, handAxis, arm.left);
            var foreShare = pronation * FOREARM_SHARE;
            // The forearm rolls by its share about its own axis; the hand keeps the rest of the pronation, its swing
            // turned back by the forearm's roll so the hand ends where the clamped source hand points.
            locals.put(arm.fore, new Matrix3f().set(new Quaternionf(foreSwing).mul(axisAngle(foreAxisParent,
                foreShare))).mul(foreRest));
            var handTurn = axisAngle(handAxis, -foreShare).mul(handSwing).mul(axisAngle(handAxis, pronation));
            locals.put(arm.hand, new Matrix3f().set(handTurn).mul(handRest));
            if (pushes) {
                pushOut(arm, time, keys, locals);
            }
            for (var bone : bones(arm)) {
                sampled.locals.get(bone)[k] = quat(locals.get(bone));
            }
        }

        /** Swings the upper arm out at the shoulder until forearm and hand clear torso and head. */
        void pushOut(Arm arm, float time, Map<String, float[]> clipKeys, Map<String, Matrix3f> locals) {
            var profile = pose.profile(body, time);
            var frame0 = pose.frame(body, time);
            var hipY = Math.min(frame0.point("LeftLeg").y, frame0.point("RightLeg").y);
            for (var iteration = 0; iteration < PUSH_ITERATIONS; iteration++) {
                var keys = new HashMap<>(clipKeys);
                locals.forEach((bone, local) -> keys.put(bone, key(bone, local)));
                var frame = new HeldItems.Frame(body, keys, frame0.root, frame0.offsets);
                var elbow = frame.point(arm.fore);
                var wrist = frame.point(arm.hand);
                var palm = frame.point(arm.locator);
                var points = new ArrayList<Vector3f>();
                for (var s : new float[] {0.25f, 0.5f, 0.75f, 1f}) {
                    points.add(new Vector3f(elbow).lerp(wrist, s));
                }
                points.add(palm);
                points.add(new Vector3f(palm).sub(wrist).mul(0.8f).add(palm));
                Vector3f worst = null;
                Vector3f move = new Vector3f();
                for (var point : points) {
                    if (point.y < hipY) {
                        continue;
                    }
                    var push = profile.push(List.of(point), MARGIN);
                    if (push.length() > move.length()) {
                        move = push;
                        worst = point;
                    }
                }
                if (head != null) {
                    var centre = frame.world("Head").transformPosition(new Vector3f(head.centre()));
                    for (var point : points) {
                        var away = new Vector3f(point).sub(centre);
                        var need = head.radius() + MARGIN - away.length();
                        if (need > move.length() && away.length() > 1e-4f) {
                            move = away.normalize().mul(need);
                            worst = point;
                        }
                    }
                }
                if (worst == null || move.length() < 0.05f) {
                    return;
                }
                if (iteration == 0) {
                    stats.pushed++;
                    stats.pushedPx = Math.max(stats.pushedPx, move.length());
                }
                var shoulder = frame.point(arm.upper);
                var from = new Vector3f(worst).sub(shoulder);
                var to = new Vector3f(worst).add(new Vector3f(move).mul(1.1f)).sub(shoulder);
                var swing = new Quaternionf().rotationTo(from, to);
                var parent = parentWorld(arm.upper, clipKeys, locals);
                var world = new Matrix3f().set(swing).mul(new Matrix3f(parent).mul(locals.get(arm.upper)));
                locals.put(arm.upper, new Matrix3f(parent).transpose().mul(world));
            }
        }

        /** The forearm's local rotation the source asks for, relative to its rest, under the arm solved so far. */
        Quaternionf foreRelative(Arm arm, Map<String, float[]> keys, Map<String, Matrix3f> locals, Matrix3f wanted) {
            var local = new Matrix3f(parentWorld(arm.fore, keys, locals)).transpose().mul(wanted);
            return quat(local.mul(new Matrix3f(rest(arm.fore)).transpose()));
        }

        /** q without its roll about axis. */
        static Quaternionf swing(Quaternionf q, Vector3f axis) {
            return new Quaternionf(q).mul(axisAngle(axis, -twist(q, axis)));
        }

        /** World rotation of a bone's parent with the clip's keys and the arm locals solved so far. */
        Matrix3f parentWorld(String bone, Map<String, float[]> keys, Map<String, Matrix3f> locals) {
            var chain = new ArrayList<String>();
            for (var current = target.bone(bone).parent(); current != null; current = target.bone(current).parent()) {
                chain.add(0, current);
            }
            var result = new Matrix3f();
            for (var name : chain) {
                var local = locals.get(name);
                result.mul(local != null ? local : HeldItems.Frame.local(target.bone(name).rest(), keys.get(name)));
            }
            return result;
        }

        Matrix3f restWorld(String bone) {
            return target.parentRotation(bone, Map.of()).mul(target.rest(bone));
        }

        Matrix3f rest(String bone) {
            return target.rest(bone);
        }

        /** Keyframe degrees of a local rotation (rest removed, YSM's signs). */
        float[] key(String bone, Matrix3f local) {
            var euler = local.getEulerAnglesZYX(new Vector3f()).sub(target.bone(bone).rest());
            return new float[] {(float)-Math.toDegrees(euler.x), (float)-Math.toDegrees(euler.y),
                (float)Math.toDegrees(euler.z)};
        }

        /** A local rotation's swing about axis (rest frame) only, at most limit degrees. */
        Matrix3f swingOnly(Matrix3f local, Matrix3f rest, Vector3f axis, float limit, String what) {
            var relative = quat(new Matrix3f(local).mul(new Matrix3f(rest).transpose()));
            var parentAxis = new Vector3f(axis).mul(rest).normalize();
            var swing = new Quaternionf(relative).mul(axisAngle(parentAxis, -twist(relative, parentAxis)));
            var angle = angle(swing);
            if (angle > Math.toRadians(limit)) {
                stats.clamp(what);
                swing = new Quaternionf().slerp(swing, (float)Math.toRadians(limit) / angle);
            }
            return new Matrix3f().set(swing).mul(rest);
        }

        /** A local rotation with its roll about axis (rest frame) limited to limit degrees. */
        Matrix3f limitTwist(Matrix3f local, Matrix3f rest, Vector3f axis, float limit, String what) {
            var relative = quat(new Matrix3f(local).mul(new Matrix3f(rest).transpose()));
            var parentAxis = new Vector3f(axis).mul(rest).normalize();
            var roll = twist(relative, parentAxis);
            var max = (float)Math.toRadians(limit);
            if (Math.abs(roll) <= max) {
                return local;
            }
            stats.clamp(what);
            var swing = new Quaternionf(relative).mul(axisAngle(parentAxis, -roll));
            return new Matrix3f().set(swing.mul(axisAngle(parentAxis, Math.copySign(max, roll)))).mul(rest);
        }

        /** A forearm swing kept to the elbow's hinge: flexion within its range, little side bend. */
        Quaternionf hingeOnly(Quaternionf swing, Vector3f axis, Vector3f hinge) {
            return hinge(swing, axis, hinge, ELBOW_FLEX, ELBOW_HYPER, ELBOW_SIDE, "elbow");
        }

        /** A swing kept to a hinge: flexion from -hyper to flexMax degrees, at most side degrees across. */
        Quaternionf hinge(Quaternionf swing, Vector3f axis, Vector3f hinge, float flexMax, float hyper, float sideMax,
            String joint) {
            var vector = rotationVector(swing);
            var side = new Vector3f(axis).cross(hinge).normalize();
            var flex = (float)Math.toDegrees(vector.dot(hinge));
            var bend = (float)Math.toDegrees(vector.dot(side));
            if (flex > flexMax || flex < -hyper) {
                stats.clamp(joint + (flex > 0 ? " flexion" : " hyperextension"));
                flex = Math.max(-hyper, Math.min(flexMax, flex));
            }
            if (Math.abs(bend) > sideMax) {
                stats.clamp(joint + " side bend");
                bend = Math.copySign(sideMax, bend);
            }
            var result = new Vector3f(hinge).mul((float)Math.toRadians(flex))
                .add(new Vector3f(side).mul((float)Math.toRadians(bend)));
            return fromRotationVector(result);
        }

        /**
         * A wrist swing (no roll) within the wrist's range: flexion toward the palm (the thighs at rest, so about the
         * forward axis) and extension, and deviation toward thumb or little finger (about the sideways axis).
         */
        Quaternionf wrist(Quaternionf swing, Vector3f axis, boolean left) {
            var vector = rotationVector(swing);
            var forward = new Vector3f(0, 0, 1).sub(new Vector3f(axis).mul(axis.z)).normalize();
            var sideways = new Vector3f(axis).cross(forward).normalize();
            // Palms face the body: the left palm +X, the right -X; flexion swings the fingers toward the palm.
            var flex = (float)Math.toDegrees(vector.dot(forward)) * (left ? 1 : -1);
            var deviate = (float)Math.toDegrees(vector.dot(sideways));
            if (flex > WRIST_FLEX || flex < -WRIST_EXTEND) {
                stats.clamp(flex > 0 ? "wrist flexion" : "wrist extension");
                flex = Math.max(-WRIST_EXTEND, Math.min(WRIST_FLEX, flex));
            }
            if (Math.abs(deviate) > WRIST_DEVIATE) {
                stats.clamp("wrist deviation");
                deviate = Math.copySign(WRIST_DEVIATE, deviate);
            }
            var result = new Vector3f(forward).mul((float)Math.toRadians(flex) * (left ? 1 : -1))
                .add(new Vector3f(sideways).mul((float)Math.toRadians(deviate)));
            return fromRotationVector(result);
        }

        /**
         * A start, stop or settle: its own arms, cross-faded from the new arms of the stance it starts from and into
         * those of the stance it ends on, fitted like a stance's at its own key times plus 30 fps over each window;
         * null when neither end is a changed stance. A window lasts {@link #BLEND} seconds, longer where the two poses
         * lie far apart (the cross-fade alone turns no bone more than {@link #BLEND_STEP} degrees a frame), within the
         * clip.
         */
        @Nullable
        Sampled transition(LocoTransitions.Join join, Map<String, Sampled> stances) {
            var from = join.startOn() == null ? null : stances.get(join.startOn());
            var into = join.endOn() == null ? null : stances.get(join.endOn());
            if (from == null && into == null) {
                return null;
            }
            var seconds = length;
            var room = from != null && into != null ? 0.45f * seconds : 0.8f * seconds;
            var startWindow = from == null ? 0f : window(from, join.startTime(), 0f, room);
            var endWindow = into == null ? 0f : window(into, join.endTime(), seconds, room);
            var times = new TreeSet<Float>();
            for (var arm : arms) {
                for (var bone : arm.bones()) {
                    var channel = pose.channels.get(bone);
                    if (channel != null) {
                        for (var time : channel.times) {
                            times.add(time);
                        }
                    }
                }
            }
            for (var t = 0f; t < startWindow; t += 1f / 30f) {
                times.add(t);
            }
            for (var t = 0f; t < endWindow; t += 1f / 30f) {
                times.add(seconds - t);
            }
            times.add(0f);
            times.add(seconds);
            var array = new float[times.size()];
            var i = 0;
            for (var time : times) {
                array[i++] = time;
            }
            var sampled = new Sampled(seconds, array);
            for (var arm : arms) {
                for (var bone : bones(arm)) {
                    sampled.locals.put(bone, new Quaternionf[array.length]);
                }
            }
            for (var k = 0; k < array.length; k++) {
                var t = array[k];
                var keys = pose.frame(body, t).keys;
                for (var arm : arms) {
                    var blended = new HashMap<String, Matrix3f>();
                    var wanted = new Matrix3f[4];
                    var names = arm.chain();
                    for (var b = 0; b < 4; b++) {
                        if (names[b] == null) {
                            continue;
                        }
                        var restLocal = quat(rest(names[b]));
                        var local = quat(HeldItems.Frame.local(target.bone(names[b]).rest(), keys.get(names[b])));
                        if (from != null && t < startWindow) {
                            local.slerp(from.at(names[b], join.startTime() + t, restLocal),
                                1f - smoother(t / startWindow));
                        }
                        if (into != null && t > seconds - endWindow) {
                            local.slerp(into.at(names[b], join.endTime() - (seconds - t), restLocal),
                                1f - smoother((seconds - t) / endWindow));
                        }
                        var matrix = new Matrix3f().set(local);
                        wanted[b] = parentWorld(names[b], keys, blended).mul(matrix);
                        blended.put(names[b], matrix);
                    }
                    fit(arm, t, wanted, sampled, k);
                }
            }
            stats.keys = array.length;
            ease(sampled, false);
            easeWorld(sampled, List.of(arms));
            return sampled;
        }

        /**
         * Keys where an arm bone turns in the world (trunk under it included) more than {@link #MAX_STEP} degrees per
         * 30 fps frame are held back toward the key before, the whole arm at once, from the first key on (the join
         * stays); the arm catches up with the clip's own where its motion slows. The last key (the next join) stays.
         */
        void easeWorld(Sampled sampled, List<Arm> which) {
            var times = sampled.times;
            var n = times.length;
            for (var arm : which) {
                var bones = bones(arm);
                var previous = worlds(sampled, bones, 0);
                for (var i = 1; i < n - 1; i++) {
                    var span = Math.max(times[i] - times[i - 1], 1e-4f) * 30f;
                    var worlds = worlds(sampled, bones, i);
                    for (var pass = 0; pass < WORLD_PASSES; pass++) {
                        var step = 0f;
                        for (var b = 0; b < bones.size(); b++) {
                            step = Math.max(step, (float)Math.toDegrees(angleBetween(quat(previous[b]),
                                quat(worlds[b]))) / span);
                        }
                        if (step <= MAX_STEP) {
                            break;
                        }
                        var ratio = Math.max(0f, MAX_STEP / step * 0.98f);
                        for (var bone : bones) {
                            var keyed = sampled.locals.get(bone);
                            keyed[i] = new Quaternionf(keyed[i - 1]).slerp(keyed[i], ratio);
                        }
                        if (pass == 0) {
                            stats.eased++;
                        }
                        worlds = worlds(sampled, bones, i);
                    }
                    previous = worlds;
                }
            }
        }

        /**
         * {@link #easeWorld} from the last key back: a key whose arm turns more than {@link #MAX_STEP} degrees per 30
         * fps frame in the world into the key after is held back toward that key; the first and last keys stay.
         */
        void easeWorldBack(Sampled sampled, List<Arm> which) {
            var times = sampled.times;
            var n = times.length;
            for (var arm : which) {
                var bones = bones(arm);
                var next = worlds(sampled, bones, n - 1);
                for (var i = n - 2; i >= 1; i--) {
                    var span = Math.max(times[i + 1] - times[i], 1e-4f) * 30f;
                    var worlds = worlds(sampled, bones, i);
                    for (var pass = 0; pass < WORLD_PASSES; pass++) {
                        var step = 0f;
                        for (var b = 0; b < bones.size(); b++) {
                            step = Math.max(step, (float)Math.toDegrees(angleBetween(quat(next[b]),
                                quat(worlds[b]))) / span);
                        }
                        if (step <= MAX_STEP) {
                            break;
                        }
                        var ratio = Math.max(0f, MAX_STEP / step * 0.98f);
                        for (var bone : bones) {
                            var keyed = sampled.locals.get(bone);
                            keyed[i] = new Quaternionf(keyed[i + 1]).slerp(keyed[i], ratio);
                        }
                        if (pass == 0) {
                            stats.eased++;
                        }
                        worlds = worlds(sampled, bones, i);
                    }
                    next = worlds;
                }
            }
        }

        /** World rotations of the arm's bones at key i: the clip's trunk with the sampled arm. */
        Matrix3f[] worlds(Sampled sampled, List<String> bones, int i) {
            var keys = pose.frame(body, sampled.times[i]).keys;
            var locals = new HashMap<String, Matrix3f>();
            var result = new Matrix3f[bones.size()];
            for (var b = 0; b < bones.size(); b++) {
                var local = new Matrix3f().set(sampled.locals.get(bones.get(b))[i]);
                locals.put(bones.get(b), local);
                result[b] = parentWorld(bones.get(b), keys, locals).mul(local);
            }
            return result;
        }

        /**
         * Seconds a cross-fade at clip time edge (0: the start, else the end) takes between the clip's own arms and the
         * stance's at stanceTime, from {@link #BLEND} up to room.
         */
        float window(Sampled stance, float stanceTime, float edge, float room) {
            var keys = pose.frame(body, edge).keys;
            var widest = 0f;
            for (var arm : arms) {
                for (var bone : arm.bones()) {
                    var own = quat(HeldItems.Frame.local(target.bone(bone).rest(), keys.get(bone)));
                    var theirs = stance.at(bone, stanceTime, quat(rest(bone)));
                    widest = Math.max(widest, (float)Math.toDegrees(angleBetween(own, theirs)));
                }
            }
            var needed = SMOOTHER_SLOPE * widest / (BLEND_STEP * 30f);
            return Math.min(Math.max(BLEND, needed), Math.max(room, 1f / 30f));
        }

        /**
         * Keys a bone turns more than {@link #MAX_STEP} degrees per 30 fps frame into or out of are eased between
         * their neighbours (a loop wraps).
         */
        void ease(Sampled sampled, boolean loop) {
            var n = sampled.times.length;
            for (var keys : sampled.locals.values()) {
                for (var i = 1; i < n; i++) {
                    if (keys[i].dot(keys[i - 1]) < 0) {
                        keys[i].mul(-1f);
                    }
                }
                for (var pass = 0; pass < 3; pass++) {
                    for (var i = 0; i < n; i++) {
                        if (!loop && (i == 0 || i == n - 1)) {
                            continue;
                        }
                        var before = keys[(i + n - 1) % n];
                        var after = keys[(i + 1) % n];
                        var tBefore = i == 0 ? sampled.seconds - sampled.times[n - 1] : sampled.times[i]
                            - sampled.times[i - 1];
                        var tAfter = (i + 1 < n ? sampled.times[i + 1] : sampled.seconds) - sampled.times[i];
                        var stepIn = (float)Math.toDegrees(angleBetween(before, keys[i])) / (tBefore * 30f);
                        var stepOut = (float)Math.toDegrees(angleBetween(keys[i], after)) / (tAfter * 30f);
                        if (Math.max(stepIn, stepOut) > MAX_STEP) {
                            keys[i] = new Quaternionf(before).slerp(after, tBefore / (tBefore + tAfter));
                            stats.eased++;
                        }
                    }
                }
            }
        }
    }

    // ---- gun clips ---------------------------------------------------------------------------------------------

    /**
     * The arms of a gun clip ({@link TacReference}'s HumanMega gun clips): world rotations of each arm's upper arm,
     * forearm and hand, which the caller solves on the clip's own trunk (the gun places the hands), go through the
     * stances' joint limits, easing and Euler continuity; the clavicles stay as the clip has them and nothing is pushed
     * out of the body. posed is the clip with its Molang at neutral values, as the caller poses it; keys fall at times
     * over a clip of seconds.
     */
    static final class GunArms {
        private final EndfieldLocomotion.Target target;
        private final Solver solver;
        private final Arm[] arms;
        /** The fitted local turns per arm, left first. */
        private final Sampled[] sampled = new Sampled[2];
        private final float[] times;
        private final String chest;

        GunArms(EndfieldLocomotion.Target target, JsonObject posed, float seconds, float[] times) {
            this.target = target;
            this.times = times;
            arms = new Arm[] {new Arm(target, true, Map.of()), new Arm(target, false, Map.of())};
            var body = new HeldItems.Body(target.bones, List.of(), new FloatArrayList(), new IntArrayList(),
                new FloatArrayList());
            solver = new Solver(target, arms, body, null, null, posed);
            solver.pushes = false;
            solver.clavicles = false;
            solver.stats.keys = times.length;
            for (var side = 0; side < 2; side++) {
                sampled[side] = new Sampled(seconds, times);
                for (var bone : solver.bones(arms[side])) {
                    sampled[side].locals.put(bone, new Quaternionf[times.length]);
                }
            }
            var girdle = arms[0].girdle;
            chest = target.bone(girdle).parent() != null ? target.bone(girdle).parent() : girdle;
        }

        /** The clip's chest (the bone the shoulder girdle hangs from) turned from its rest, at key k. */
        Matrix3f chest(int k) {
            return frame(k, Map.of()).rotation(chest).mul(new Matrix3f(solver.restWorld(chest)).transpose());
        }

        /**
         * The clip posed at key k with the arms fitted so far (an arm not yet fitted as the clip keys it) and extra
         * keys (keyframe degrees) by bone.
         */
        HeldItems.Frame frame(int k, Map<String, float[]> extra) {
            var time = times[k];
            var keys = new HashMap<>(solver.pose.keys(time));
            for (var side : sampled) {
                for (var entry : side.locals.entrySet()) {
                    var local = entry.getValue()[k];
                    if (local != null) {
                        keys.put(entry.getKey(), solver.key(entry.getKey(), new Matrix3f().set(local)));
                    }
                }
            }
            keys.putAll(extra);
            return new HeldItems.Frame(solver.body, keys, solver.pose.rootOffset(time), solver.pose.offsets(time));
        }

        /** Fits one arm at key k to the world rotations of its upper arm, forearm and hand, within the limits. */
        void fit(boolean left, int k, Matrix3f upper, Matrix3f fore, Matrix3f hand) {
            solver.fit(arms[left ? 0 : 1], times[k], new Matrix3f[] {null, upper, fore, hand}, sampled[left ? 0 : 1],
                k);
        }

        /**
         * Sets one arm's key k to the keyframe degrees by bone in keys (a bone without any keeps its fit): a draw ends
         * exactly on the hold it plays over.
         */
        void pin(boolean left, int k, Map<String, float[]> keys) {
            var side = sampled[left ? 0 : 1];
            for (var bone : solver.bones(arms[left ? 0 : 1])) {
                var key = keys.get(bone);
                if (key != null) {
                    side.locals.get(bone)[k] = quat(HeldItems.Frame.local(target.bone(bone).rest(), key));
                }
            }
        }

        /**
         * Eases one arm's keys that turn a bone more than {@link #MAX_STEP} degrees per 30 fps frame, locally and then
         * in the world with the clip's trunk ({@link Solver#easeWorld}: the first and last keys stay).
         */
        void ease(boolean left, boolean loop) {
            solver.ease(sampled[left ? 0 : 1], loop);
            solver.easeWorld(sampled[left ? 0 : 1], List.of(arms[left ? 0 : 1]));
        }

        /**
         * {@link #ease} for a one-shot that must arrive on its last key (a draw ending on its hold): the world steps are
         * held back from both ends in turn ({@link Solver#easeWorld}, {@link Solver#easeWorldBack}), so neither end takes
         * the lag in one jump, then every key between goes through the joint limits again (the easing blends turns).
         */
        void easeBetween(boolean left) {
            var side = sampled[left ? 0 : 1];
            var arm = arms[left ? 0 : 1];
            solver.ease(side, false);
            for (var round = 0; round < EASE_ROUNDS; round++) {
                solver.easeWorld(side, List.of(arm));
                solver.easeWorldBack(side, List.of(arm));
            }
            var bones = solver.bones(arm);
            for (var k = 1; k < times.length - 1; k++) {
                var worlds = solver.worlds(side, bones, k);
                fit(left, k, worlds[0], worlds[1], worlds[2]);
            }
        }

        /** Keyframe degrees of a bone's local rotation (rest removed, YSM's signs). */
        float[] key(String bone, Matrix3f local) {
            return solver.key(bone, local);
        }

        /** Phase (0..1) of the clip's cycle at which its left ankle is furthest ahead of the left hip. */
        float strike() {
            return solver.strike();
        }

        /**
         * Writes both arms' rotation channels into clip (a loop closes on its first key); a one-shot's last key as end
         * has it per bone (keyframe degrees; null: as fitted).
         */
        void write(JsonObject clip, boolean loop, @Nullable Map<String, float[]> end) {
            for (var side : sampled) {
                side.write(clip, target, loop, end);
            }
        }

        /** Keys, clamps and eased steps, for the log. */
        String summary() {
            return solver.stats.summary();
        }
    }

    // ---- tool swings -----------------------------------------------------------------------------------------------

    /**
     * The strike a tool swing takes its arms from ({@link ToolSwings}): the source clip, its moments in seconds (the
     * arm starting, cocked, at the strike, through the follow-through, on its way back), which the swing's own moments
     * meet, and whether both hands hold the tool there (both arms are then aimed with it).
     */
    private record Strike(String source, float[] moments, boolean bothHands) {
    }

    /**
     * By swing kind: the sword's forehand and backhand, the pickaxe, shovel and axe (their strokes too). The moments,
     * read off the source's hand paths: the start well into the wind-up (Minecraft's swing leaves 0.03 to 0.05 s from
     * the hold to the top), the top of the wind-up, the frame the tool meets its target (the forehand's blade ahead of
     * the chest, the backhand's crossing in front of it, the pick in the wall, the blow on the ground, the chop), the
     * follow-through and the way back.
     */
    private static final Map<String, Strike> STRIKES = Map.of(
        "forehand", new Strike("Attack1H01_R", new float[] {0.1f, 0.4f, 0.467f, 0.533f, 0.65f}, false),
        "backhand", new Strike("Attack1H02_R", new float[] {0.133f, 0.333f, 0.4f, 0.45f, 0.533f}, false),
        "pickaxe", new Strike("MiningOneHand01_R_Wall", new float[] {0.1f, 0.333f, 0.4f, 0.467f, 0.8f}, false),
        "shovel", new Strike("MiningOneHand01_R_Ground", new float[] {0.1f, 0.367f, 0.4f, 0.467f, 0.733f}, false),
        "axe", new Strike("TreeChopping01_Loop", new float[] {0.6f, 0.767f, 0.85f, 0.933f, 1.333f}, true));
    /**
     * The tool as ToolSwings was fitted with it, in the hand locator's axes: from the grip along -z, tilted 10 degrees
     * toward the fingers; its head this many pixels out, by kind.
     */
    private static final Vector3f TOOL = new Vector3f(0f, (float)Math.sin(Math.toRadians(-10)),
        (float)-Math.cos(Math.toRadians(-10)));
    private static final Map<String, Float> TOOL_REACH = Map.of("forehand", 9.7f, "backhand", 9.7f, "pickaxe", 6f,
        "axe", 6f, "shovel", 8.5f);
    /** How much the tool's head counts against the grip when a strike is aimed at today's. */
    private static final float AIM_HEAD = 0.5f;
    /** Passes of the aim (the joint limits move the arm after each). */
    private static final int AIM_PASSES = 3;
    /** Passes of the step cap, and the share of its way from today's pose a key turning too fast keeps per pass. */
    private static final int CAP_PASSES = 30;
    private static final float CAP_SHRINK = 0.75f;
    /** The cap stays this much under today's largest step (today's keys are linear between samples too). */
    private static final float CAP_MARGIN = 0.97f;
    /** Phases of the 30 fps frame clock the step cap is checked at. */
    private static final float[] CAP_PHASES = {0f, 0.25f, 0.5f, 0.75f};

    /**
     * Arms for the tool swings from the pack's strikes (motion_set "humanmega"): per swing the source's arms (clavicles
     * included) over the swing's own trunk at a level look, the strike aimed at today's ({@link SwingFit}); null
     * without the data. One note per solved swing goes to notes.
     */
    static @Nullable ToolSwings.Arms swings(Map<String, TaczRetarget.Bone> skeleton, Mesh mesh, List<String> notes)
        throws IOException {
        var source = data();
        if (source == null) {
            return null;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var arms = new Arm[] {new Arm(target, true, source.fields), new Arm(target, false, source.fields)};
        var body = new HeldItems.Body(skeleton, mesh.names(), mesh.positions(), mesh.joints(), mesh.weights(),
            trunk(skeleton, mesh.names(), arms));
        var head = Head.of(skeleton, mesh.names(), mesh.positions(), mesh.joints(), mesh.weights());
        var clavicles = new ArrayList<String>();
        for (var arm : arms) {
            if (arm.clavicle != null) {
                clavicles.add(arm.clavicle);
            }
        }
        return new ToolSwings.Arms() {
            @Override
            public List<String> clavicles() {
                return clavicles;
            }

            @Override
            public @Nullable Map<String, float[][]> solve(String kind, ToolSwings.Swing swing) {
                var strike = STRIKES.get(kind);
                var clip = strike == null ? null : source.clips.get(strike.source());
                if (clip == null) {
                    return null;
                }
                var solver = new Solver(target, arms, body, head, source,
                    trunkClip(swing.trunk(), swing.times(), swing.length()));
                var fit = new SwingFit(solver, clip, strike, TOOL_REACH.get(kind), swing);
                var result = fit.solve();
                notes.add(kind + (swing.loop() ? " stroke" : "") + " <- " + strike.source() + fit.summary());
                return result;
            }
        };
    }

    /**
     * One tool swing's arms ({@link #swings}). The source strike hangs from the swing's own chest; the striking arm
     * (both arms where both hands hold the tool) turns about the shoulder from the top of the wind-up through the
     * follow-through by the turn that best puts grip and tool head where today's swing has them at the strike moment
     * (the head counting {@value #AIM_HEAD}). Every key is the source's within the joint limits and out of torso and
     * head, turned in from the hold and back out by quaternions as the swing's weight goes (no Euler blend). Where an
     * arm turns faster in a 30 fps frame than today's swing does over the same frame (any phase of the frame clock),
     * its keys there move toward today's pose, as quaternions and within the limits again, until it does not.
     */
    private static final class SwingFit {
        private final Solver solver;
        private final SourceClip clip;
        private final Strike strike;
        private final float reach;
        private final ToolSwings.Swing swing;
        private final float[] times;
        private final int n;
        /** The source's time at each key. */
        private final float[] at;
        /** The aim of each arm (left first; null for an arm not aimed), a turn in the chest's frame. */
        private final Quaternionf[] aims = new Quaternionf[2];
        /** Per arm and key, how much of the way from today's pose to the new one the key goes. */
        private final float[][] share;
        /** Today's steps per phase, arm and frame (degrees), and the sample times per phase. */
        private final float[][][] todaySteps;
        private final float[][] samples;
        private final float frame;
        /** For the note: grip and head off today's at the strike (pixels), largest step and today's (degrees). */
        private float gripMiss;
        private float headMiss;
        private float worst;
        private float cap;

        SwingFit(Solver solver, SourceClip clip, Strike strike, float reach, ToolSwings.Swing swing) {
            this.solver = solver;
            this.clip = clip;
            this.strike = strike;
            this.reach = reach;
            this.swing = swing;
            times = swing.times();
            n = times.length;
            at = new float[n];
            for (var k = 0; k < n; k++) {
                at[k] = warp(times[k], swing.moments(), strike.moments(), clip);
            }
            share = new float[2][n];
            for (var row : share) {
                java.util.Arrays.fill(row, 1f);
            }
            var frames = Math.max(2, Math.round(swing.length() * 30f));
            frame = swing.length() / frames;
            samples = new float[CAP_PHASES.length][];
            for (var p = 0; p < CAP_PHASES.length; p++) {
                var list = new ArrayList<Float>();
                for (var j = 0; (j + CAP_PHASES[p]) * frame <= swing.length() + 1e-5f; j++) {
                    list.add(Math.min((j + CAP_PHASES[p]) * frame, swing.length()));
                }
                samples[p] = new float[list.size()];
                for (var j = 0; j < list.size(); j++) {
                    samples[p][j] = list.get(j);
                }
            }
            todaySteps = steps(swing.today());
        }

        /** Keyframe degrees by arm bone (clavicles included) at the swing's times. */
        Map<String, float[][]> solve() {
            aim();
            var sourced = sourced();
            var hold = new HashMap<String, Quaternionf>();
            var today = new HashMap<String, Quaternionf[]>();
            for (var bone : sourced.locals.keySet()) {
                var rest = solver.target.bone(bone).rest();
                hold.put(bone, quat(HeldItems.Frame.local(rest, swing.hold().get(bone))));
                var keys = new Quaternionf[n];
                for (var k = 0; k < n; k++) {
                    keys[k] = quat(HeldItems.Frame.local(rest, swing.today().get(bone)[k]));
                }
                today.put(bone, keys);
            }
            var caps = new float[CAP_PHASES.length];
            for (var p = 0; p < caps.length; p++) {
                for (var arm : todaySteps[p]) {
                    for (var step : arm) {
                        caps[p] = Math.max(caps[p], step);
                    }
                }
            }
            cap = caps[0];
            Map<String, float[][]> degrees = null;
            for (var pass = 0; pass < CAP_PASSES; pass++) {
                solver.stats.reset();
                degrees = degrees(blend(sourced, hold, today));
                if (!slowed(steps(degrees), caps)) {
                    break;
                }
            }
            var mine = steps(degrees);
            worst = 0f;
            for (var arm : mine[0]) {
                for (var step : arm) {
                    worst = Math.max(worst, step);
                }
            }
            var k = key(swing.moments()[2]);
            var striking = solver.arms[1];
            var placed = grip(striking, times[k], row(degrees, k));
            var wanted = grip(striking, times[k], row(swing.today(), k));
            gripMiss = placed[0].distance(wanted[0]);
            headMiss = placed[1].distance(wanted[1]);
            solver.stats.keys = n;
            return degrees;
        }

        /** Aims the striking arm (both with both hands on the tool) at today's grip and tool head at the strike. */
        private void aim() {
            var time = swing.moments()[2];
            var k = key(time);
            for (var a = 0; a < 2; a++) {
                var arm = solver.arms[a];
                if (arm.left && !strike.bothHands()) {
                    continue;
                }
                var aim = new Quaternionf();
                var wanted = grip(arm, time, row(swing.today(), k));
                for (var pass = 0; pass < AIM_PASSES; pass++) {
                    solver.aim = aim;
                    solver.pronated[0] = 0f;
                    solver.pronated[1] = 0f;
                    var single = new Sampled(swing.length(), new float[] {time});
                    for (var bone : solver.bones(arm)) {
                        single.locals.put(bone, new Quaternionf[1]);
                    }
                    solver.solve(arm, time, clip, at[k], single, 0);
                    var keys = new HashMap<String, float[]>();
                    single.locals.forEach((bone, local) -> keys.put(bone, solver.key(bone, new Matrix3f().set(local[0]))));
                    var placed = grip(arm, time, keys);
                    var shoulder = placed[2];
                    var turn = bestTurn(
                        new Vector3f[] {new Vector3f(placed[0]).sub(shoulder), new Vector3f(placed[1]).sub(shoulder)},
                        new Vector3f[] {new Vector3f(wanted[0]).sub(shoulder), new Vector3f(wanted[1]).sub(shoulder)},
                        new float[] {1f, AIM_HEAD});
                    var chest = solver.chest(arm, time);
                    aim = quat(new Matrix3f(chest).transpose().mul(new Matrix3f().set(turn)).mul(chest)).mul(aim);
                }
                aims[a] = aim;
            }
            solver.aim = null;
        }

        /** How much of the aim a key takes: none at the start, all from the top of the wind-up to the follow-through. */
        private float aimShare(float time) {
            var moments = swing.moments();
            if (time <= moments[0] || time >= moments[4]) {
                return 0f;
            }
            if (time < moments[1]) {
                return smoother((time - moments[0]) / (moments[1] - moments[0]));
            }
            if (time <= moments[3]) {
                return 1f;
            }
            return 1f - smoother((time - moments[3]) / (moments[4] - moments[3]));
        }

        /** The aimed source arms at every key, within the joint limits and out of the body. */
        private Sampled sourced() {
            var sampled = new Sampled(swing.length(), times);
            for (var arm : solver.arms) {
                for (var bone : solver.bones(arm)) {
                    sampled.locals.put(bone, new Quaternionf[n]);
                }
            }
            solver.pronated[0] = 0f;
            solver.pronated[1] = 0f;
            for (var k = 0; k < n; k++) {
                for (var a = 0; a < 2; a++) {
                    solver.aim = aims[a] == null ? null : new Quaternionf().slerp(aims[a], aimShare(times[k]));
                    solver.solve(solver.arms[a], times[k], clip, at[k], sampled, k);
                }
            }
            solver.aim = null;
            return sampled;
        }

        /**
         * The keys: from the hold to the aimed source by the swing's weight, then from today's pose to that by each
         * arm's share, as quaternions per bone, then within the limits and out of the body again.
         */
        private Sampled blend(Sampled sourced, Map<String, Quaternionf> hold, Map<String, Quaternionf[]> today) {
            var result = new Sampled(swing.length(), times);
            for (var bone : sourced.locals.keySet()) {
                result.locals.put(bone, new Quaternionf[n]);
            }
            solver.pronated[0] = 0f;
            solver.pronated[1] = 0f;
            for (var k = 0; k < n; k++) {
                var keys = solver.pose.frame(solver.body, times[k]).keys;
                for (var a = 0; a < 2; a++) {
                    var arm = solver.arms[a];
                    var names = arm.chain();
                    var placed = new HashMap<String, Matrix3f>();
                    var wanted = new Matrix3f[4];
                    for (var b = 0; b < 4; b++) {
                        if (names[b] == null || !sourced.locals.containsKey(names[b])) {
                            continue;
                        }
                        var local = new Quaternionf(hold.get(names[b])).slerp(sourced.locals.get(names[b])[k],
                            swing.weights()[k]);
                        local = new Quaternionf(today.get(names[b])[k]).slerp(local, share[a][k]);
                        var matrix = new Matrix3f().set(local);
                        wanted[b] = solver.parentWorld(names[b], keys, placed).mul(matrix);
                        placed.put(names[b], matrix);
                    }
                    solver.fit(arm, times[k], wanted, result, k);
                }
            }
            return result;
        }

        /**
         * Keyframe degrees in Euler continuity from key to key, as a clip writes them; keys the swing does not weigh in
         * at all are the hold exactly.
         */
        private Map<String, float[][]> degrees(Sampled sampled) {
            var written = new EndfieldLocomotion.Keys(solver.target);
            sampled.locals.forEach((bone, keys) -> {
                for (var k = 0; k < n; k++) {
                    written.rotation(bone, times[k], new Matrix3f().set(keys[k]));
                }
            });
            var bones = written.clip(swing.length(), false).getAsJsonObject("bones");
            var result = new HashMap<String, float[][]>();
            for (var bone : sampled.locals.keySet()) {
                var frames = bones.getAsJsonObject(bone).getAsJsonObject("rotation");
                var values = new float[n][3];
                for (var k = 0; k < n; k++) {
                    if (swing.weights()[k] <= 0f) {
                        values[k] = swing.hold().get(bone).clone();
                        continue;
                    }
                    var vector = frames.getAsJsonArray(String.format(Locale.ROOT, "%.4f", times[k]));
                    for (var axis = 0; axis < 3; axis++) {
                        values[k][axis] = vector.get(axis).getAsFloat();
                    }
                }
                result.put(bone, values);
            }
            return result;
        }

        /**
         * Moves the keys around every frame where an arm turns faster than today's swing over that frame (and than
         * {@value #CAP_MARGIN} of today's largest step at that phase) a share of the way back toward today's pose;
         * whether there was any.
         */
        private boolean slowed(float[][][] mine, float[] caps) {
            var any = false;
            for (var p = 0; p < CAP_PHASES.length; p++) {
                for (var a = 0; a < 2; a++) {
                    for (var j = 0; j < mine[p][a].length; j++) {
                        if (mine[p][a][j] <= Math.max(CAP_MARGIN * caps[p], todaySteps[p][a][j]) + 1e-3f) {
                            continue;
                        }
                        any = true;
                        var from = samples[p][j] - frame / 2;
                        var to = samples[p][j + 1] + frame / 2;
                        for (var k = 0; k < n; k++) {
                            if (times[k] >= from && times[k] <= to) {
                                share[a][k] *= CAP_SHRINK;
                            }
                        }
                    }
                }
            }
            return any;
        }

        /**
         * Per phase, arm and 30 fps frame: the largest turn of the arm's upper arm, forearm or hand in the world over
         * the frame (degrees), the arm keys read linearly between the keys as YSM plays them.
         */
        private float[][][] steps(Map<String, float[][]> degrees) {
            var result = new float[CAP_PHASES.length][2][];
            for (var p = 0; p < CAP_PHASES.length; p++) {
                var count = samples[p].length;
                Matrix3f[][] before = null;
                for (var a = 0; a < 2; a++) {
                    result[p][a] = new float[Math.max(0, count - 1)];
                }
                for (var j = 0; j < count; j++) {
                    var worlds = worlds(degrees, samples[p][j]);
                    if (before != null) {
                        for (var a = 0; a < 2; a++) {
                            var step = 0f;
                            for (var b = 0; b < 3; b++) {
                                step = Math.max(step, (float)Math.toDegrees(angle(quat(new Matrix3f(before[a][b])
                                    .transpose().mul(worlds[a][b])))));
                            }
                            result[p][a][j - 1] = step;
                        }
                    }
                    before = worlds;
                }
            }
            return result;
        }

        /** World turns of each arm's upper arm, forearm and hand at clip time (left first). */
        private Matrix3f[][] worlds(Map<String, float[][]> degrees, float time) {
            var keys = new HashMap<>(solver.pose.frame(solver.body, time).keys);
            degrees.forEach((bone, values) -> keys.put(bone, linear(values, time)));
            var result = new Matrix3f[2][3];
            for (var a = 0; a < 2; a++) {
                var arm = solver.arms[a];
                var names = new String[] {arm.upper, arm.fore, arm.hand};
                for (var b = 0; b < 3; b++) {
                    result[a][b] = solver.parentWorld(names[b], keys, Map.of())
                        .mul(HeldItems.Frame.local(solver.target.bone(names[b]).rest(), keys.get(names[b])));
                }
            }
            return result;
        }

        /** Keyframe degrees at time, linear between the keys. */
        private float[] linear(float[][] values, float time) {
            if (time <= times[0]) {
                return values[0];
            }
            for (var k = 1; k < n; k++) {
                if (time <= times[k]) {
                    var f = (time - times[k - 1]) / Math.max(times[k] - times[k - 1], 1e-6f);
                    var result = new float[3];
                    for (var axis = 0; axis < 3; axis++) {
                        result[axis] = values[k - 1][axis] + (values[k][axis] - values[k - 1][axis]) * f;
                    }
                    return result;
                }
            }
            return values[n - 1];
        }

        /** Grip (the hand locator), tool head and shoulder at clip time with the arm keys given in degrees. */
        private Vector3f[] grip(Arm arm, float time, Map<String, float[]> armKeys) {
            var frame0 = solver.pose.frame(solver.body, time);
            var keys = new HashMap<>(frame0.keys);
            keys.putAll(armKeys);
            var posed = new HeldItems.Frame(solver.body, keys, frame0.root, frame0.offsets);
            var palm = posed.point(arm.locator);
            var head = posed.rotation(arm.locator).transform(new Vector3f(TOOL)).mul(reach).add(palm);
            return new Vector3f[] {palm, head, posed.point(arm.upper)};
        }

        private static Map<String, float[]> row(Map<String, float[][]> degrees, int k) {
            var result = new HashMap<String, float[]>();
            degrees.forEach((bone, values) -> result.put(bone, values[k]));
            return result;
        }

        /** The key at time (the swing's moments are among its keys). */
        private int key(float time) {
            var best = 0;
            for (var k = 1; k < n; k++) {
                if (Math.abs(times[k] - time) < Math.abs(times[best] - time)) {
                    best = k;
                }
            }
            return best;
        }

        /** For the log: aim, how far grip and tool head land from today's, the step cap's work and the clamps. */
        String summary() {
            var lowest = 1f;
            for (var row : share) {
                for (var value : row) {
                    lowest = Math.min(lowest, value);
                }
            }
            var turned = new StringBuilder();
            for (var aim : aims) {
                if (aim != null) {
                    turned.append(turned.length() == 0 ? "" : "/")
                        .append(String.format(Locale.ROOT, "%.0f", Math.toDegrees(angle(aim))));
                }
            }
            return String.format(Locale.ROOT, ": aimed %s deg, strike grip %.1f px / head %.1f px from today's,"
                + " largest step %.0f deg per frame (today %.0f), keys at least %.0f%% of the way from today's",
                turned, gripMiss, headMiss, worst, cap, lowest * 100f) + solver.stats.summary();
        }
    }

    /** The turn that best carries the vectors from onto to, weighted (Horn's quaternion method, by power iteration). */
    private static Quaternionf bestTurn(Vector3f[] from, Vector3f[] to, float[] weight) {
        var s = new double[3][3];
        var bound = 0.0;
        for (var i = 0; i < from.length; i++) {
            var a = new double[] {from[i].x, from[i].y, from[i].z};
            var b = new double[] {to[i].x, to[i].y, to[i].z};
            for (var r = 0; r < 3; r++) {
                for (var c = 0; c < 3; c++) {
                    s[r][c] += weight[i] * a[r] * b[c];
                }
            }
            bound += weight[i] * from[i].length() * to[i].length();
        }
        var m = new double[][] {
            {s[0][0] + s[1][1] + s[2][2], s[1][2] - s[2][1], s[2][0] - s[0][2], s[0][1] - s[1][0]},
            {s[1][2] - s[2][1], s[0][0] - s[1][1] - s[2][2], s[0][1] + s[1][0], s[2][0] + s[0][2]},
            {s[2][0] - s[0][2], s[0][1] + s[1][0], -s[0][0] + s[1][1] - s[2][2], s[1][2] + s[2][1]},
            {s[0][1] - s[1][0], s[2][0] + s[0][2], s[1][2] + s[2][1], -s[0][0] - s[1][1] + s[2][2]}};
        // Its eigenvalues lie within +-bound: shifted up, the largest dominates the power iteration.
        for (var i = 0; i < 4; i++) {
            m[i][i] += bound;
        }
        var q = new double[] {1, 0.1, 0.1, 0.1};
        for (var iteration = 0; iteration < 300; iteration++) {
            var next = new double[4];
            var length = 0.0;
            for (var r = 0; r < 4; r++) {
                for (var c = 0; c < 4; c++) {
                    next[r] += m[r][c] * q[c];
                }
                length += next[r] * next[r];
            }
            if (length < 1e-30) {
                return new Quaternionf();
            }
            length = Math.sqrt(length);
            for (var r = 0; r < 4; r++) {
                q[r] = next[r] / length;
            }
        }
        return new Quaternionf((float)q[1], (float)q[2], (float)q[3], (float)q[0]).normalize();
    }

    /**
     * The source time a swing's time plays: piecewise linear through the moments (out: the swing's, in: the source's);
     * before the first the source rests at its first, after the last it plays on at its own pace (a loop wraps, else
     * it stops at its end).
     */
    private static float warp(float time, float[] out, float[] in, SourceClip clip) {
        if (time <= out[0]) {
            return in[0];
        }
        for (var i = 1; i < out.length; i++) {
            if (time <= out[i]) {
                var span = out[i] - out[i - 1];
                return span <= 1e-6f ? in[i] : in[i - 1] + (time - out[i - 1]) * (in[i] - in[i - 1]) / span;
            }
        }
        var after = in[in.length - 1] + time - out[out.length - 1];
        return clip.loop() ? after : Math.min(after, clip.seconds());
    }

    /** A clip keying only UpBody and Head (keyframe degrees by bone, at times): the trunk a swing's arms are solved on. */
    private static JsonObject trunkClip(Map<String, float[][]> trunk, float[] times, float length) {
        var bones = new JsonObject();
        trunk.forEach((bone, values) -> {
            var keys = new JsonObject();
            for (var k = 0; k < times.length; k++) {
                var vector = new com.google.gson.JsonArray();
                for (var axis = 0; axis < 3; axis++) {
                    vector.add(values[k][axis]);
                }
                keys.add(String.format(Locale.ROOT, "%.4f", times[k]), vector);
            }
            var channels = new JsonObject();
            channels.add("rotation", keys);
            bones.add(bone, channels);
        });
        var clip = new JsonObject();
        clip.addProperty("animation_length", length);
        clip.add("bones", bones);
        return clip;
    }

    // ---- crawl legs ------------------------------------------------------------------------------------------------

    /**
     * Leg limits, degrees: the hip's roll (about the standing thigh's axis: the crawl's frog legs, thighs 90 degrees
     * out, need 53 to 74), the knee a hinge without hyperextension, the ankle and the toes.
     */
    private static final float HIP_ROLL = 75f;
    private static final float KNEE_FLEX = 150f;
    private static final float KNEE_SIDE = 5f;
    /** Knee bends past ROLL_FROM put their sideways part into the thigh's roll, at most this. */
    private static final float KNEE_ROLL = 60f;
    private static final float ANKLE_UP = 25f;
    private static final float ANKLE_DOWN = 50f;
    private static final float ANKLE_TILT = 25f;
    private static final float ANKLE_ROLL = 15f;
    private static final float TOE_BEND = 45f;
    /**
     * The ground under a prone body (model y, pixels), how far over it knee, ankle and toe joints stay (a share of the
     * leg's length: the skin around them), and the passes that swing a thigh up onto it.
     */
    private static final float GROUND = 0f;
    private static final float CLEARANCE = 0.05f;
    private static final int GROUND_PASSES = 4;
    private static final java.util.regex.Pattern TOE = java.util.regex.Pattern.compile("(?i)toe|足先|つま先");

    /**
     * Crawling legs (climb, and {@link TacReference}'s gun and pistol crawls): the pelvis (DownBody) and both legs of
     * the HumanMega crawl source (its "legs": hips in the chest's frame, legs in the hips') replace the clip's, at 30
     * keys a second; trunk (UpBody and up), Root and every position offset stay, so the body lies as high and the same
     * way. The source's left-foot reach meets the clip's own and its cycle stretches to the clip's length, as the arms
     * from the same crawl do, so arms and legs keep step. The pelvis turns as the source's against the clip's chest;
     * thighs roll at most {@value #HIP_ROLL} degrees, knees are hinges bending 0 to {@value #KNEE_FLEX} degrees, ankles
     * and toes keep their ranges, steps are eased, and a thigh swings up about the hip where its knee, ankle or toes
     * would go under the ground. Returns the note for the log, or null without the source or a leg bone.
     */
    static @Nullable String crawlLegs(JsonObject clip, String sourceName, Map<String, TaczRetarget.Bone> skeleton)
        throws IOException {
        var source = data();
        var legs = source == null ? null : source.legs.get(sourceName);
        if (legs == null || !clip.has("bones") || !skeleton.keySet().containsAll(List.of("DownBody", "LeftLeg",
            "LeftLowerLeg", "LeftFoot", "RightLeg", "RightLowerLeg", "RightFoot"))) {
            return null;
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        var arms = new Arm[] {new Arm(target, true, Map.of()), new Arm(target, false, Map.of())};
        var body = new HeldItems.Body(skeleton, List.of(), new FloatArrayList(), new IntArrayList(), new FloatArrayList());
        var solver = new Solver(target, arms, body, null, source, neutral(clip));
        new CrawlLegs(solver, legs, source.legFields, source.knees.get(sourceName), target.leg / source.leg).sample()
            .write(clip, target, true);
        return solver.stats.summary();
    }

    private static final class CrawlLegs {
        private final Solver solver;
        private final SourceClip source;
        private final Map<String, Integer> fields;
        /** The source's knee joints over the ground per frame (left, right; meters) and model pixels per meter. */
        private final float[][] knees;
        private final float scale;
        /** Per side: thigh, shin, foot, toe (null without one) and the source fields' prefix. */
        private final List<String[]> legs = new ArrayList<>();

        CrawlLegs(Solver solver, SourceClip source, Map<String, Integer> fields, float[][] knees, float scale) {
            this.solver = solver;
            this.source = source;
            this.fields = fields;
            this.knees = knees;
            this.scale = scale;
            for (var side : List.of("Left", "Right")) {
                String toe = null;
                for (var bone : solver.target.bones.values()) {
                    if ((side + "Foot").equals(bone.parent()) && TOE.matcher(bone.name()).find()) {
                        toe = bone.name();
                        break;
                    }
                }
                legs.add(new String[] {side + "Leg", side + "LowerLeg", side + "Foot", toe, side.substring(0, 1)
                    .toLowerCase(Locale.ROOT)});
            }
        }

        Sampled sample() {
            var seconds = solver.length;
            var count = Math.max(4, Math.round(seconds * 30f));
            var times = new float[count];
            for (var k = 0; k < count; k++) {
                times[k] = seconds * k / count;
            }
            var shift = source.strike - solver.strike();
            var sampled = new Sampled(seconds, times);
            sampled.locals.put("DownBody", new Quaternionf[count]);
            for (var leg : legs) {
                for (var i = 0; i < 4; i++) {
                    if (leg[i] != null) {
                        sampled.locals.put(leg[i], new Quaternionf[count]);
                    }
                }
            }
            var girdle = solver.arms[0].girdle;
            var chestBone = solver.target.bone(girdle).parent() != null ? solver.target.bone(girdle).parent() : girdle;
            for (var k = 0; k < count; k++) {
                var phase = times[k] / seconds + shift;
                var at = (phase - (float)Math.floor(phase)) * source.seconds;
                var frame = solver.pose.frame(solver.body, times[k]);
                var keys = frame.keys;
                var locals = new HashMap<String, Matrix3f>();
                var chest = frame.rotation(chestBone).mul(new Matrix3f(solver.restWorld(chestBone)).transpose());
                var pelvis = new Matrix3f(chest).mul(turn("hips", at));
                var down = new Matrix3f(pelvis).mul(solver.restWorld("DownBody"));
                locals.put("DownBody", new Matrix3f(solver.parentWorld("DownBody", keys, locals)).transpose().mul(down));
                for (var leg : legs) {
                    fit(leg, pelvis, at, keys, locals, times[k]);
                }
                for (var entry : sampled.locals.entrySet()) {
                    entry.getValue()[k] = quat(locals.get(entry.getKey()));
                }
            }
            solver.stats.keys = count;
            solver.ease(sampled, true);
            return sampled;
        }

        private Matrix3f turn(String field, float at) {
            return new Matrix3f().set(source.at(fields.get(field), at));
        }

        /** The world rotation the source asks of bone: the pelvis's turn, the source's turn in it, the rest. */
        private Matrix3f wanted(Matrix3f pelvis, String field, String bone, float at) {
            return new Matrix3f(pelvis).mul(turn(field, at)).mul(solver.restWorld(bone));
        }

        private Matrix3f parent(String bone, Map<String, float[]> keys, Map<String, Matrix3f> locals) {
            return new Matrix3f(solver.parentWorld(bone, keys, locals)).transpose();
        }

        private void fit(String[] leg, Matrix3f pelvis, float at, Map<String, float[]> keys,
            Map<String, Matrix3f> locals, float time) {
            var target = solver.target;
            // Thigh: its roll limited.
            var thighRest = solver.rest(leg[0]);
            var thighAxis = direction(target.pivot(leg[0]), target.pivot(leg[1]));
            var thigh = solver.limitTwist(parent(leg[0], keys, locals).mul(wanted(pelvis, leg[4] + "thigh", leg[0],
                at)), thighRest, thighAxis, HIP_ROLL, "hip roll");
            locals.put(leg[0], thigh);
            // Knee: a hinge bending the shin back, no roll (the ankle takes what is left). As at the elbow, the
            // sideways part of a bent knee becomes more roll of the thigh, which turns the hinge to carry the shin.
            var shinRest = solver.rest(leg[1]);
            var shinAxis = direction(target.pivot(leg[1]), target.pivot(leg[2]));
            var axis = new Vector3f(shinAxis).mul(shinRest);
            var hinge = new Vector3f(-1, 0, 0).add(new Vector3f(shinAxis).mul(shinAxis.x)).normalize().mul(shinRest);
            var shin = wanted(pelvis, leg[4] + "shin", leg[1], at);
            var bend = rotationVector(Solver.swing(quat(parent(leg[1], keys, locals).mul(shin)
                .mul(new Matrix3f(shinRest).transpose())), axis));
            var flex = bend.dot(hinge);
            if (flex > Math.toRadians(ROLL_FROM)) {
                var max = (float)Math.toRadians(KNEE_ROLL);
                var roll = Math.max(-max, Math.min(max, (float)Math.atan2(bend.dot(new Vector3f(axis).cross(hinge)
                    .normalize()), flex)));
                thigh = solver.limitTwist(new Matrix3f(thigh).mul(new Matrix3f().set(axisAngle(thighAxis, roll))),
                    thighRest, thighAxis, HIP_ROLL, "hip roll");
                locals.put(leg[0], thigh);
            }
            var relative = quat(parent(leg[1], keys, locals).mul(shin).mul(new Matrix3f(shinRest).transpose()));
            var knee = solver.hinge(Solver.swing(relative, axis), axis, hinge, KNEE_FLEX, 0f, KNEE_SIDE, "knee");
            locals.put(leg[1], new Matrix3f().set(knee).mul(shinRest));
            // Ankle and toes: up and down, tilt and roll within their ranges (toes only bend).
            locals.put(leg[2], range(leg[2], shinAxis, wanted(pelvis, leg[4] + "foot", leg[2], at), keys, locals,
                ANKLE_UP, ANKLE_DOWN, ANKLE_TILT, ANKLE_ROLL, "ankle"));
            if (leg[3] != null) {
                locals.put(leg[3], range(leg[3], shinAxis, wanted(pelvis, leg[4] + "toe", leg[3], at), keys, locals,
                    TOE_BEND, TOE_BEND, 0f, 0f, "toe"));
            }
            seek(leg, keys, locals, time, knee(leg[4].equals("l") ? 0 : 1, at));
            ground(leg, keys, locals, time);
        }

        /**
         * A bone's local rotation toward a wanted world rotation, its turn from rest kept within ranges about the
         * sideways axis (toes up to up, down to down degrees), the leg's axis (roll) and the axis across both (tilt).
         */
        private Matrix3f range(String bone, Vector3f legAxis, Matrix3f wanted, Map<String, float[]> keys,
            Map<String, Matrix3f> locals, float up, float down, float tilt, float roll, String what) {
            var rest = solver.rest(bone);
            var vector = rotationVector(quat(parent(bone, keys, locals).mul(wanted).mul(new Matrix3f(rest).transpose())));
            var sideways = new Vector3f(1, 0, 0).mul(rest);
            var along = new Vector3f(legAxis);
            along.sub(new Vector3f(sideways).mul(along.dot(sideways))).normalize();
            var across = new Vector3f(sideways).cross(along);
            var bend = clamp((float)Math.toDegrees(vector.dot(sideways)), -down, up, what + " bend");
            var turn = roll > 0 ? clamp((float)Math.toDegrees(vector.dot(along)), -roll, roll, what + " roll") : 0f;
            var lean = tilt > 0 ? clamp((float)Math.toDegrees(vector.dot(across)), -tilt, tilt, what + " tilt") : 0f;
            var result = sideways.mul((float)Math.toRadians(bend)).add(along.mul((float)Math.toRadians(turn)))
                .add(across.mul((float)Math.toRadians(lean)));
            return new Matrix3f().set(fromRotationVector(result)).mul(rest);
        }

        private float clamp(float value, float min, float max, String what) {
            if (value < min || value > max) {
                solver.stats.clamp(what);
                return Math.max(min, Math.min(max, value));
            }
            return value;
        }

        /** The source's knee joint over the ground at source seconds at, scaled to this model (pixels). */
        private float knee(int side, float at) {
            var n = knees.length;
            var position = at / source.seconds * n;
            position -= (float)Math.floor(position / n) * n;
            var i = Math.min((int)position, n - 1);
            var j = (i + 1) % n;
            return (knees[i][side] + (knees[j][side] - knees[i][side]) * (position - i)) * scale;
        }

        /**
         * Swings the thigh about the hip so the knee joint lies as high over the ground as the source's (the body lies
         * higher or lower than the source's), the knee keeping its distance from the hip.
         */
        private void seek(String[] leg, Map<String, float[]> clipKeys, Map<String, Matrix3f> locals, float time,
            float height) {
            var frame = posed(clipKeys, locals, time);
            var hip = frame.point(leg[0]);
            var from = frame.point(leg[1]).sub(hip);
            var goal = Math.max(GROUND + CLEARANCE * solver.target.leg, height) - hip.y;
            var flat = new Vector3f(from.x, 0, from.z);
            if (Math.abs(from.y - goal) < 0.05f || flat.lengthSquared() < 1e-6f || Math.abs(goal) >= from.length()) {
                return;
            }
            var level = (float)Math.sqrt(from.lengthSquared() - goal * goal);
            swingThigh(leg, clipKeys, locals, new Quaternionf().rotationTo(from, flat.normalize().mul(level)
                .add(0, goal, 0)));
        }

        /** Swings the thigh up about the hip until knee, ankle and toe joints clear the ground by the skin. */
        private void ground(String[] leg, Map<String, float[]> clipKeys, Map<String, Matrix3f> locals, float time) {
            for (var pass = 0; pass < GROUND_PASSES; pass++) {
                var frame = posed(clipKeys, locals, time);
                Vector3f low = null;
                for (var i = 1; i < 4; i++) {
                    var point = leg[i] == null ? null : frame.point(leg[i]);
                    if (point != null && (low == null || point.y < low.y)) {
                        low = point;
                    }
                }
                var floor = GROUND + CLEARANCE * solver.target.leg;
                if (low == null || low.y >= floor - 0.01f) {
                    return;
                }
                if (pass == 0) {
                    solver.stats.clamp("ground");
                }
                var hip = frame.point(leg[0]);
                swingThigh(leg, clipKeys, locals, new Quaternionf().rotationTo(new Vector3f(low).sub(hip),
                    new Vector3f(low.x, floor + 0.05f, low.z).sub(hip)));
            }
        }

        private HeldItems.Frame posed(Map<String, float[]> clipKeys, Map<String, Matrix3f> locals, float time) {
            var frame0 = solver.pose.frame(solver.body, time);
            var keys = new HashMap<>(clipKeys);
            locals.forEach((bone, local) -> keys.put(bone, solver.key(bone, local)));
            return new HeldItems.Frame(solver.body, keys, frame0.root, frame0.offsets);
        }

        private void swingThigh(String[] leg, Map<String, float[]> clipKeys, Map<String, Matrix3f> locals,
            Quaternionf swing) {
            var parent = solver.parentWorld(leg[0], clipKeys, locals);
            var world = new Matrix3f().set(swing).mul(new Matrix3f(parent).mul(locals.get(leg[0])));
            locals.put(leg[0], new Matrix3f(parent).transpose().mul(world));
        }
    }

    /** A clip with every Molang value at its neutral number, as {@link HeldItems.Pose} reads it. */
    static JsonObject neutral(JsonObject clip) {
        var copy = clip.deepCopy();
        neutralize(copy);
        return copy;
    }

    private static void neutralize(com.google.gson.JsonElement element) {
        if (element.isJsonObject()) {
            element.getAsJsonObject().entrySet().forEach(entry -> neutralize(entry.getValue()));
        } else if (element.isJsonArray()) {
            var array = element.getAsJsonArray();
            for (var i = 0; i < array.size(); i++) {
                var value = array.get(i);
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    array.set(i, new com.google.gson.JsonPrimitive(NeutralMolang.evaluate(value.getAsString())));
                } else {
                    neutralize(value);
                }
            }
        }
    }

    // ---- loco transitions --------------------------------------------------------------------------------------

    /** Fastest a cross-fade alone turns an arm bone, degrees per 30 fps frame: the motion under it adds to it. */
    private static final float BLEND_STEP = 12f;

    /** A blend weight's steepest slope over a window, per window length (smootherstep: 15/8). */
    private static final float SMOOTHER_SLOPE = 1.875f;

    // ---- helpers -----------------------------------------------------------------------------------------------

    /** A clip's length: animation_length, else its last key. */
    static float length(JsonObject clip) {
        if (clip.has("animation_length")) {
            return clip.get("animation_length").getAsFloat();
        }
        var last = 0f;
        for (var bone : clip.getAsJsonObject("bones").entrySet()) {
            for (var channel : bone.getValue().getAsJsonObject().entrySet()) {
                if (channel.getValue().isJsonObject()) {
                    for (var key : channel.getValue().getAsJsonObject().keySet()) {
                        try {
                            last = Math.max(last, Float.parseFloat(key));
                        } catch (NumberFormatException notTime) {
                            // a "vector" object, no keys
                        }
                    }
                }
            }
        }
        return last;
    }

    static float smoother(float x) {
        var t = Math.min(Math.max(x, 0f), 1f);
        return t * t * t * (t * (6 * t - 15) + 10);
    }

    static Quaternionf quat(Matrix3f m) {
        return new Quaternionf().setFromNormalized(m).normalize();
    }

    private static Quaternionf axisAngle(Vector3f axis, float angle) {
        return new Quaternionf().fromAxisAngleRad(axis.x, axis.y, axis.z, angle);
    }

    /** Signed roll (radians, -pi..pi) of q about the unit axis (swing-twist decomposition). */
    static float twist(Quaternionf q, Vector3f axis) {
        var d = q.x * axis.x + q.y * axis.y + q.z * axis.z;
        var w = q.w;
        if (w < 0) {
            d = -d;
            w = -w;
        }
        return 2f * (float)Math.atan2(d, w);
    }

    private static float angle(Quaternionf q) {
        return 2f * (float)Math.acos(Math.min(1f, Math.abs(q.w)));
    }

    private static float angleBetween(Quaternionf a, Quaternionf b) {
        var d = Math.min(1f, Math.abs(a.dot(b)));
        return 2f * (float)Math.acos(d);
    }

    private static Vector3f rotationVector(Quaternionf q) {
        var x = q.x;
        var y = q.y;
        var z = q.z;
        var w = q.w;
        if (w < 0) {
            x = -x;
            y = -y;
            z = -z;
            w = -w;
        }
        var s = (float)Math.sqrt(x * x + y * y + z * z);
        if (s < 1e-9f) {
            return new Vector3f();
        }
        var angle = 2f * (float)Math.atan2(s, w);
        return new Vector3f(x, y, z).mul(angle / s);
    }

    private static Quaternionf fromRotationVector(Vector3f v) {
        var angle = v.length();
        if (angle < 1e-9f) {
            return new Quaternionf();
        }
        return new Quaternionf().fromAxisAngleRad(v.x / angle, v.y / angle, v.z / angle, angle);
    }

    /** For the log: one line per model. */
    static String describe(Outcome outcome) {
        if (outcome.skipped() != null) {
            return "none (" + outcome.skipped() + ")";
        }
        return outcome.classicArms().size() + " clips: " + String.join("; ", outcome.notes());
    }
}
