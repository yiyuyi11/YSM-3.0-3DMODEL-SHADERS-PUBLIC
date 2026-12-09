package com.elfmcys.ysm.format.parser;

import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.DEGREES;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.IDENTITY;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.RADIANS;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.SIGN;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.angles;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.basis;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.between;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.effective;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.minus;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.one;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * The full-body stage clips (StagePlayback's swimming, seats, hurts, deaths, slide, roll, bow, carry, reel, slow
 * backward walk and the airborne jump) made by rule from the model's skeleton, as the v19.63 overlay scripts made them
 * for the 93 shipped models (their steps ported 1:1; the clips equal the shipped ones, see {@link MotionRules}):
 * <ul>
 * <li>stage_export: each HumanMega reference clip retargeted whole onto the skeleton (stage_motion.retarget; carry and
 * reel: arms, hands and fingers only), keys thinned within 0.65 degrees / 0.045, the bow clips turned so the line from
 * the drawing hand to the bow hand faces forward, the bow and reel clips mirrored for the other hand (_left);
 * swim_hinge: every clip's arms rebuilt on the reference's elbow hinge (the bow under its unturned body), mirrored to
 * _left.</li>
 * <li>The slow backward walk (stage:slow_back, legs alone for a gun stage:slow_back_legs): the slow forward walk as it
 * plays (walk_slow with its rule arms) run backwards, every key mirrored in time over the loop (user, v21.18: it was
 * pack_original's Walk01_Backward retarget, {@link #earlierSlowBack}, whose copies in the shipped overlays give way).</li>
 * <li>The airborne jump ({@link MotionRulesStageJump}): pelica's run_jump_start_l (Endfield) on the model's legs and
 * arms (handed, hinged_jump_geometry, pack_balanced, air_gaze, pack_original, jump_shoulder, correct_elbow_pole,
 * jump_follow), then the torso fix that makes the chest carry the arm swing (the v19.63 jump fix package's gen.py).</li>
 * </ul>
 * The model-independent inputs come from the resource {@value #RESOURCE} (added to the build like
 * humanmega_rules.json): per reference clip its frames (stage_motion.read) and elbow hinge (swim_hinge.refpose), the
 * jump clip's humanoid frames, the idle's first frame and the muscle FK of the right arm, and the constant tracks of
 * steps the scripts did not ship. Without it no stage clip is made (and food and drink get no grasp).
 * {@link MotionRulesConquest} puts its own reference clips through the same retarget and elbow hinge.
 */
final class MotionRulesStage {
    private static final String RESOURCE = "humanmega_rules_stage.json";
    private static final String MODE = AnimationOverlay.MODE_KEY;
    private static final String REPLACE = AnimationOverlay.REPLACE;

    private MotionRulesStage() {}

    // ---- reference data ----------------------------------------------------------------------------------------------

    /** The resource read once into arrays (the JSON tree is not kept); both null without it. */
    private static final class Reference {
        @Nullable
        static final Map<String, Clip> CLIPS;
        @Nullable
        static final JsonObject JUMP;

        static {
            JsonObject data;
            try (var stream = MotionRulesStage.class.getResourceAsStream(RESOURCE)) {
                data = stream == null ? null
                    : JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            if (data == null) {
                CLIPS = null;
                JUMP = null;
            } else {
                var clips = new HashMap<String, Clip>();
                data.getAsJsonObject("clips").entrySet().forEach(e -> clips.put(e.getKey(),
                    parse(e.getValue().getAsJsonObject())));
                CLIPS = Map.copyOf(clips);
                JUMP = data.getAsJsonObject("jump");
            }
        }
    }

    /** The jump data of the resource (null without it). */
    @Nullable
    static JsonObject jumpData() {
        return Reference.JUMP;
    }

    /**
     * A reference clip (stage_motion.read): frame times; per mapped YSM bone its turn from the bind pose in the
     * character's axes per frame, its bind position; the hips' height per row (bind first); the hands' last position;
     * per side the elbow hinge (swim_hinge.refpose).
     */
    record Clip(double[] times, Map<String, double[][]> rotation, Map<String, double[]> bind, double[] hips,
        Map<String, double[]> hands, Map<String, Hinge> hinge) {}

    private record Hinge(double[][] upper, double[][] fore, double[][] axis, double[][] hand, double[] bind) {}

    private static Clip clip(String name) {
        return Reference.CLIPS.get(name);
    }

    static Clip parse(JsonObject data) {
        var rotation = new LinkedHashMap<String, double[][]>();
        data.getAsJsonObject("rotation").entrySet().forEach(e -> rotation.put(e.getKey(),
            rows(e.getValue().getAsJsonArray())));
        var bind = new HashMap<String, double[]>();
        data.getAsJsonObject("bind").entrySet().forEach(e -> bind.put(e.getKey(), column(e.getValue()
            .getAsJsonArray())));
        var hands = new HashMap<String, double[]>();
        data.getAsJsonObject("hands").entrySet().forEach(e -> hands.put(e.getKey(), column(e.getValue()
            .getAsJsonArray())));
        var hinge = new HashMap<String, Hinge>();
        for (var side : data.getAsJsonObject("hinge").entrySet()) {
            var h = side.getValue().getAsJsonObject();
            hinge.put(side.getKey(), new Hinge(rows(h.getAsJsonArray("upper")), rows(h.getAsJsonArray("fore")),
                rows(h.getAsJsonArray("hinge")), rows(h.getAsJsonArray("hand")), column(h.getAsJsonArray("bind"))));
        }
        return new Clip(column(data.getAsJsonArray("times")), rotation, bind, column(data.getAsJsonArray("hips")),
            hands, hinge);
    }

    static double[][] rows(JsonArray array) {
        var result = new double[array.size()][];
        for (var i = 0; i < result.length; i++) {
            result[i] = column(array.get(i).getAsJsonArray());
        }
        return result;
    }

    static double[] column(JsonArray array) {
        var result = new double[array.size()];
        for (var i = 0; i < result.length; i++) {
            result[i] = array.get(i).getAsDouble();
        }
        return result;
    }

    // ---- entry -------------------------------------------------------------------------------------------------------

    /**
     * Puts the stage clips (whole clips, "replace") made for this skeleton into out and returns the bones of the
     * stage:carry made (the grasp food and drink take), null when none is made (no reference data, a bone missing).
     * model: the model file's name without extension (the scripts' per-model settings); current: the generated set,
     * whose walk_slow (with out's rule arms on it) the slow backward walk plays backwards.
     */
    @Nullable
    static JsonObject clips(Map<String, TaczRetarget.Bone> skeleton, String model, JsonObject current,
        Map<String, JsonObject> out) {
        if (Reference.CLIPS == null) {
            return null;
        }
        var sk = RuleRig.joints(skeleton);
        for (var bone : REQUIRED) {
            if (!sk.containsKey(bone)) {
                return null;
            }
        }
        var made = new LinkedHashMap<String, JsonObject>();
        stage(sk, made);
        slowBack(current, out, made);
        MotionRulesStageJump.clips(sk, model, made);
        made.forEach(out::put);
        return made.containsKey("stage:carry") ? made.get("stage:carry").getAsJsonObject("bones") : null;
    }

    /**
     * The slow backward walk: walk_slow as it plays (the generated clip with the rule clip's channels in place) run
     * backwards, a key at t moved to the loop's length less t (pre and post swapped), into out as stage:slow_back and,
     * its thighs, shins and feet alone, stage:slow_back_legs. Nothing without a generated walk_slow.
     */
    private static void slowBack(JsonObject current, Map<String, JsonObject> rules, Map<String, JsonObject> out) {
        if (!(current.get("walk_slow") instanceof JsonObject walk) || !(walk.get("bones") instanceof JsonObject)) {
            return;
        }
        var length = HumanMegaArms.length(walk);
        if (length <= 0f) {
            return;
        }
        var bones = walk.getAsJsonObject("bones").deepCopy();
        var rule = rules.get("walk_slow");
        if (rule != null && rule.get("bones") instanceof JsonObject ruleBones) {
            for (var entry : ruleBones.entrySet()) {
                var channels = bones.get(entry.getKey()) instanceof JsonObject own ? own : new JsonObject();
                entry.getValue().getAsJsonObject().entrySet().forEach(channel -> channels.add(channel.getKey(),
                    channel.getValue().deepCopy()));
                bones.add(entry.getKey(), channels);
            }
        }
        var reversed = new JsonObject();
        var legs = new JsonObject();
        for (var bone : bones.entrySet()) {
            var channels = new JsonObject();
            for (var channel : bone.getValue().getAsJsonObject().entrySet()) {
                channels.add(channel.getKey(), channel.getValue() instanceof JsonObject keys
                    ? backwards(keys, length) : channel.getValue().deepCopy());
            }
            reversed.add(bone.getKey(), channels);
            if (bone.getKey().endsWith("Leg") || bone.getKey().endsWith("Foot")) {
                legs.add(bone.getKey(), channels.deepCopy());
            }
        }
        out.put("stage:slow_back", stageClip(length, reversed));
        out.put("stage:slow_back_legs", stageClip(length, legs));
    }

    /** A keyed channel played backwards over a loop of length seconds. */
    private static JsonObject backwards(JsonObject keys, float length) {
        var times = new ArrayList<String>(keys.keySet());
        times.sort((a, b) -> Float.compare(Float.parseFloat(b), Float.parseFloat(a)));
        var result = new JsonObject();
        for (var time : times) {
            var value = keys.get(time).deepCopy();
            if (value instanceof JsonObject edges && edges.has("pre") && edges.has("post")) {
                var pre = edges.get("pre");
                edges.add("pre", edges.get("post"));
                edges.add("post", pre);
            }
            result.add(String.format(Locale.ROOT, "%.4f", Math.max(0f, length - Float.parseFloat(time))), value);
        }
        return result;
    }

    /** A looping stage clip ("replace") of the given bones. */
    private static JsonObject stageClip(float length, JsonObject bones) {
        var clip = new JsonObject();
        clip.addProperty(MODE, REPLACE);
        clip.addProperty("animation_length", length);
        clip.addProperty("loop", true);
        clip.add("bones", bones);
        return clip;
    }

    /** The bones the rules pose by name (every imported humanoid has them). */
    private static final List<String> REQUIRED = List.of("AllBody", "UpBody", "AllHead", "Head", "LeftArm",
        "LeftForeArm", "LeftHand", "RightArm", "RightForeArm", "RightHand", "LeftLeg", "LeftLowerLeg", "LeftFoot",
        "RightLeg", "RightLowerLeg", "RightFoot");

    // ---- stage_export, swim_hinge, pack_original ---------------------------------------------------------------------

    /** stage_export.refs (its order): the clip key and its HumanMega reference. */
    private static final Map<String, String> REFS = refs();

    private static Map<String, String> refs() {
        var refs = new LinkedHashMap<String, String>();
        refs.put("slide", "RunSlide01");
        refs.put("roll", "Roll01");
        refs.put("swim_idle", "SwimIdle01");
        refs.put("bow_load", "BowShot01 - Load");
        refs.put("bow_hold", "BowShot01 - Hold");
        refs.put("bow_release", "BowShot01 - Release");
        refs.put("carry_in", "Carry01_PickUp01");
        refs.put("carry", "Carry01_Idle01");
        refs.put("carry_out", "Carry01_Drop01");
        refs.put("reel", "FishingPullOut01");
        for (var i = 1; i <= 5; i++) {
            refs.put("hurt" + i, "Damage0" + i);
            refs.put("death" + i, "Death0" + i);
        }
        for (var size : new String[] {"Low", "Medium", "High"}) {
            for (var state : new String[][] {{"in", "Begin"}, {"loop", "Loop"}, {"out", "Stop"}}) {
                refs.put("seat_" + size.toLowerCase(Locale.ROOT) + "_" + state[0],
                    "Sit" + size + "01 - " + state[1]);
            }
        }
        for (var dir : new String[] {"Forward", "Backward", "Left", "Right", "ForwardLeft", "ForwardRight",
            "BackwardLeft", "BackwardRight", "Up", "Down"}) {
            refs.put("swim_" + dir.toLowerCase(Locale.ROOT), "Swim01_" + dir);
        }
        return refs;
    }

    /** A clip being made: its length (s), loop value and per bone and channel the keys. */
    private static final class Stage {
        final double length;
        final Object loop;
        final LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>> bones;

        Stage(double length, Object loop, LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>> bones) {
            this.length = length;
            this.loop = loop;
            this.bones = bones;
        }
    }

    private static void stage(Map<String, RuleRig.Joint> sk, Map<String, JsonObject> out) {
        var clips = new LinkedHashMap<String, Stage>();
        var unturned = new HashMap<String, RuleRig.Track>();
        // stage_export
        for (var entry : REFS.entrySet()) {
            var key = entry.getKey();
            var ref = clip(entry.getValue());
            var bones = retarget(ref, sk);
            if (key.startsWith("carry") || key.startsWith("reel")) {
                bones.keySet().removeIf(b -> !(b.startsWith("Left") || b.startsWith("Right")) || b.contains("Leg")
                    || b.contains("Foot"));
            }
            var loop = key.equals("carry") || key.equals("bow_hold") || key.startsWith("swim")
                || key.endsWith("_loop");
            if (key.startsWith("seat")) {
                bones.get("AllBody").remove("position");
            }
            if (key.startsWith("bow")) {
                unturned.put(key, track(bones.get("AllBody").get("rotation")));
                heading(ref, bones.get("AllBody"));
            }
            for (var channels : bones.values()) {
                channels.replaceAll((channel, keys) -> RuleRig.thin(keys, channel.equals("position") ? .045 : .65));
            }
            var length = MotionRules.round(ref.times()[ref.times().length - 1], 5);
            clips.put(key, new Stage(length, loop ? Boolean.TRUE : "hold_on_last_frame", bones));
            if (key.startsWith("bow") || key.equals("reel")) {
                var mirror = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
                for (var bone : bones.entrySet()) {
                    var mb = bone.getKey().replace("Left", "TEMP").replace("Right", "Left").replace("TEMP", "Right");
                    if (!sk.containsKey(mb)) {
                        continue;
                    }
                    var channels = new LinkedHashMap<String, RuleRig.Keys>();
                    bone.getValue().forEach((channel, keys) -> channels.put(channel, mirrored(keys,
                        channel.equals("rotation"))));
                    mirror.put(mb, channels);
                }
                clips.put(key + "_left", new Stage(length, loop ? Boolean.TRUE : "hold_on_last_frame", mirror));
            }
        }
        // swim_hinge
        for (var entry : REFS.entrySet()) {
            var key = entry.getKey();
            var c = clips.get(key);
            if (!c.bones.containsKey("LeftArm")) {
                continue;
            }
            var ref = clip(entry.getValue());
            var tracks = tracks(c.bones);
            if (key.startsWith("bow")) {
                // Solved under the unturned body; the bow clip keeps its heading.
                tracks.put("AllBody", unturned.get(key));
            }
            var hinged = hinge(ref, c.length, tracks, sk);
            hinged.forEach((bone, keys) -> c.bones.computeIfAbsent(bone, b -> new LinkedHashMap<>()).put("rotation",
                keys));
            var left = clips.get(key + "_left");
            if (left != null) {
                for (var side : new String[] {"Left", "Right"}) {
                    for (var part : new String[] {"Arm", "ForeArm", "Hand"}) {
                        left.bones.get((side.equals("Left") ? "Right" : "Left") + part).put("rotation",
                            mirrored(c.bones.get(side + part).get("rotation"), true));
                    }
                }
            }
        }
        var slide = clips.get("slide");
        slide.bones.get("AllBody").put("position", slideHeight(slide, sk));
        for (var entry : clips.entrySet()) {
            out.put("stage:" + entry.getKey(), json(entry.getValue(), false));
        }
    }

    /**
     * The canonical hashes of the slow backward walk as pack_original made it (Walk01_Backward retargeted, the thigh
     * repair, then the wrap and spike fix every rule clip gets), by clip name: the shipped overlays carry it, and the
     * copies the library index does not list as superseded give way to today's through these
     * ({@link ImportMotionDefaults#withoutSuperseded}). Empty without the reference data or a bone the rules pose.
     */
    static Map<String, Set<String>> earlierSlowBack(Map<String, TaczRetarget.Bone> skeleton) {
        if (Reference.CLIPS == null) {
            return Map.of();
        }
        var sk = RuleRig.joints(skeleton);
        for (var bone : REQUIRED) {
            if (!sk.containsKey(bone)) {
                return Map.of();
            }
        }
        var ref = clip("Walk01_Backward");
        var bones = retarget(ref, sk);
        bones.get("AllBody").remove("position");
        var length = ref.times()[ref.times().length - 1];
        hinge(ref, length, tracks(bones), sk).forEach((bone, keys) -> bones.computeIfAbsent(bone,
            b -> new LinkedHashMap<>()).put("rotation", keys));
        for (var channels : bones.values()) {
            channels.replaceAll((channel, keys) -> RuleRig.thin(keys, .25));
        }
        var legs = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
        bones.forEach((bone, channels) -> {
            if (bone.endsWith("Leg") || bone.endsWith("Foot")) {
                legs.put(bone, channels);
            }
        });
        for (var thigh : new String[] {"LeftLeg", "RightLeg"}) {
            var channels = bones.get(thigh);
            if (channels != null && channels.get("rotation") != null) {
                channels.put("rotation", unwrapThigh(channels.get("rotation")));
            }
        }
        return Map.of("stage:slow_back", Set.of(ImportMotionDefaults.canonicalHash(RuleKeyJumps.fix(
            json(new Stage(length, Boolean.TRUE, bones), true)))), "stage:slow_back_legs", Set.of(
            ImportMotionDefaults.canonicalHash(RuleKeyJumps.fix(json(new Stage(length, Boolean.TRUE, legs), true)))));
    }

    /** The slide's toe clearance over the standing height (px) and the lift's smoothing (Gaussian, in keys). */
    private static final double SLIDE_CLEARANCE = 0.8;
    private static final double SLIDE_SMOOTHING = 1.5;

    /**
     * stage:slide's height: the scripts' last step for it (the "slide soles" half of 滑铲鞋底与下落胸腔) did not ship; this
     * rule approximates the shipped clips (fitted on the 5 test rigs, at most 0.77 px off where the retargeted height
     * alone was up to 1.86): on 41 keys over the clip the body is raised wherever the pose would take a toe (a foot's
     * child, else the foot) less than SLIDE_CLEARANCE above its standing height, the lift smoothed over the keys.
     */
    private static RuleRig.Keys slideHeight(Stage slide, Map<String, RuleRig.Joint> sk) {
        var times = MotionRulesStageMath.linspace(slide.length, 41);
        var n = times.length;
        var height = track(slide.bones.get("AllBody").get("position"));
        var pose = new HashMap<String, double[][]>();
        var gap = new double[n];
        java.util.Arrays.fill(gap, Double.POSITIVE_INFINITY);
        for (var foot : new String[] {"LeftFoot", "RightFoot"}) {
            var toes = new ArrayList<String>();
            sk.forEach((bone, joint) -> {
                if (joint.parent().equals(foot)) {
                    toes.add(bone);
                }
            });
            if (toes.isEmpty()) {
                toes.add(foot);
            }
            for (var toe : toes) {
                var y = posedPivot(toe, sk, slide, times, pose);
                for (var i = 0; i < n; i++) {
                    gap[i] = Math.min(gap[i], y[i] - sk.get(toe).pivot()[1]);
                }
            }
        }
        var lift = new double[n];
        var base = new double[n];
        for (var i = 0; i < n; i++) {
            base[i] = height.at(times[i])[1];
            lift[i] = Math.max(0, SLIDE_CLEARANCE - (gap[i] + base[i]));
        }
        lift = MotionRulesStageFix.gaussian(lift, SLIDE_SMOOTHING, true);
        var keys = new ArrayList<String>();
        var values = new ArrayList<double[]>();
        for (var i = 0; i < n; i++) {
            keys.add(MotionRules.fixed(times[i], 6));
            values.add(new double[] {0.0, RuleRig.round(base[i] + lift[i], 4), 0.0});
        }
        return new RuleRig.Keys(keys, values, false);
    }

    /** A bone's pivot height per time, carried through the clip's posed chain (its rotation tracks, else rest). */
    private static double[] posedPivot(String bone, Map<String, RuleRig.Joint> sk, Stage clip, double[] times,
        Map<String, double[][]> pose) {
        var v = new double[times.length][];
        java.util.Arrays.fill(v, sk.get(bone).pivot());
        for (var par = sk.get(bone).parent(); sk.containsKey(par); par = sk.get(par).parent()) {
            var joint = sk.get(par);
            var local = RuleRig.mul(RuleRig.inv(posedWorld(joint.parent(), sk, clip, times, pose)),
                posedWorld(par, sk, clip, times, pose));
            for (var i = 0; i < times.length; i++) {
                v[i] = MotionRulesStageMath.plus(joint.pivot(), RuleRig.apply(local[local.length == 1 ? 0 : i],
                    minus(v[i], joint.pivot())));
            }
        }
        var y = new double[times.length];
        for (var i = 0; i < y.length; i++) {
            y[i] = v[i][1];
        }
        return y;
    }

    private static double[][] posedWorld(String bone, Map<String, RuleRig.Joint> sk, Stage clip, double[] times,
        Map<String, double[][]> pose) {
        var joint = sk.get(bone);
        if (joint == null) {
            return one(IDENTITY);
        }
        var known = pose.get(bone);
        if (known == null) {
            var channels = clip.bones.get(bone);
            var keys = channels == null ? null : channels.get("rotation");
            double[][] local;
            if (keys == null) {
                local = one(joint.rest());
            } else {
                var track = track(keys);
                local = new double[times.length][];
                for (var i = 0; i < times.length; i++) {
                    local[i] = MotionRulesStageMath.local(joint.restEuler(), track.at(times[i]));
                }
            }
            known = RuleRig.mul(posedWorld(joint.parent(), sk, clip, times, pose), local);
            pose.put(bone, known);
        }
        return known;
    }

    /** stage_export's bow heading: AllBody turned about up so the reference's last hand-to-hand line faces forward. */
    private static void heading(Clip ref, Map<String, RuleRig.Keys> body) {
        var left = ref.hands().get("LeftHand");
        var right = ref.hands().get("RightHand");
        var yaw = StrictMath.atan2(-(left[0] - right[0]), -(left[2] - right[2]));
        var fix = RuleRig.fromRotvec(new double[] {0, -yaw, 0});
        var keys = body.get("rotation");
        var turns = new double[keys.values().size()][];
        for (var i = 0; i < turns.length; i++) {
            var v = keys.values().get(i);
            var turned = RuleRig.mul(fix, RuleRig.euler(new double[] {v[0] * -1 * DEGREES, v[1] * -1 * DEGREES,
                v[2] * DEGREES}));
            turns[i] = RuleRig.toEuler(turned);
        }
        turns = RuleRig.unwrap(turns);
        var values = new ArrayList<double[]>();
        for (var row : turns) {
            values.add(new double[] {RuleRig.round(row[0] * RADIANS * -1, 3), RuleRig.round(row[1] * RADIANS * -1, 3),
                RuleRig.round(row[2] * RADIANS, 3)});
        }
        body.put("rotation", new RuleRig.Keys(keys.times(), values, false));
    }

    /** stage_export / swim_hinge mirror: rotation [x, -y, -z], position [-x, y, z]. */
    private static RuleRig.Keys mirrored(RuleRig.Keys keys, boolean rotation) {
        var values = new ArrayList<double[]>();
        for (var v : keys.values()) {
            values.add(rotation ? new double[] {v[0], -v[1], -v[2]} : new double[] {-v[0], v[1], v[2]});
        }
        return new RuleRig.Keys(keys.times(), values, keys.ints());
    }

    static Map<String, RuleRig.Track> tracks(Map<String, LinkedHashMap<String, RuleRig.Keys>> bones) {
        var tracks = new HashMap<String, RuleRig.Track>();
        bones.forEach((bone, channels) -> {
            if (channels.get("rotation") != null) {
                tracks.put(bone, track(channels.get("rotation")));
            }
        });
        return tracks;
    }

    static RuleRig.Track track(RuleRig.Keys keys) {
        var times = new double[keys.times().size()];
        for (var i = 0; i < times.length; i++) {
            times[i] = Double.parseDouble(keys.times().get(i));
        }
        return new RuleRig.Track(times, keys.values().toArray(double[][]::new), false);
    }

    /**
     * v20fix fixdefaults.unwrap_thigh (r9 fix 1): a key whose x is a stray value between two keys 360 degrees apart is
     * dropped and the keys after it unwrapped (round(x + shift, 6)).
     */
    private static RuleRig.Keys unwrapThigh(RuleRig.Keys keys) {
        var times = new ArrayList<String>();
        var values = new ArrayList<double[]>();
        var shift = 0.0;
        for (var i = 0; i < keys.times().size(); i++) {
            var v = keys.values().get(i).clone();
            if (shift != 0) {
                v[0] = MotionRules.round(v[0] + shift, 6);
            }
            if (!values.isEmpty()) {
                var prev = values.get(values.size() - 1)[0];
                if (Math.abs(v[0] - prev) > 90) {
                    var turn = Math.rint((prev - v[0]) / 360.0) * 360.0;
                    if (Math.abs(v[0] + turn - prev) <= 90) {
                        shift += turn;
                        v[0] = MotionRules.round(v[0] + turn, 6);
                    } else if (i + 1 < keys.times().size()) {
                        var next = keys.values().get(i + 1)[0] + shift;
                        turn = Math.rint((prev - next) / 360.0) * 360.0;
                        if (Math.abs(next + turn - prev) <= 90) {
                            shift += turn;
                            continue;
                        }
                    }
                }
            }
            times.add(keys.times().get(i));
            values.add(v);
        }
        return new RuleRig.Keys(times, values, keys.ints());
    }

    /** The clip as JSON in the scripts' key order (pack_original's: mode, length, loop, bones). */
    private static JsonObject json(Stage stage, boolean loopFirst) {
        var bones = new JsonObject();
        stage.bones.forEach((bone, channels) -> {
            var object = new JsonObject();
            channels.forEach((channel, keys) -> object.add(channel, keys(keys)));
            bones.add(bone, object);
        });
        var clip = new JsonObject();
        clip.addProperty(MODE, REPLACE);
        clip.addProperty("animation_length", stage.length);
        if (loopFirst) {
            loop(clip, stage.loop);
            clip.add("bones", bones);
        } else {
            clip.add("bones", bones);
            loop(clip, stage.loop);
        }
        return clip;
    }

    private static void loop(JsonObject clip, Object loop) {
        if (loop instanceof Boolean flag) {
            clip.addProperty("loop", flag);
        } else {
            clip.addProperty("loop", loop.toString());
        }
    }

    /** Keys as a JSON track (ints: a position whose x and z are the integer 0). */
    static JsonObject keys(RuleRig.Keys keys) {
        var track = new JsonObject();
        for (var i = 0; i < keys.times().size(); i++) {
            var v = keys.values().get(i);
            var array = new JsonArray();
            for (var c = 0; c < 3; c++) {
                if (keys.ints() && c != 1) {
                    array.add(0L);
                } else {
                    array.add(v[c]);
                }
            }
            track.add(keys.times().get(i), array);
        }
        return track;
    }

    // ---- stage_motion.retarget ---------------------------------------------------------------------------------------

    /** The bones a reference clip drives, by YSM name, in stage_motion's mapping order. */
    private static final List<String> MAPPING = mapping();

    private static List<String> mapping() {
        var result = new ArrayList<>(List.of("AllBody", "UpBody", "AllHead", "Head"));
        for (var side : new String[] {"Left", "Right"}) {
            for (var part : new String[] {"Arm", "ForeArm", "Hand", "Leg", "LowerLeg", "Foot"}) {
                result.add(side + part);
            }
            for (var finger : new String[] {"Thumb", "Index", "Middle", "Ring", "Pinky"}) {
                for (var i = 1; i <= 3; i++) {
                    result.add(side + finger + i);
                }
            }
        }
        return result;
    }

    /**
     * stage_motion.retarget: every mapped bone the model has turned so the reference's character-space turns act on
     * the model's rest pose (each limb's bind direction aligned to the model's own child pivot), as local Euler angles
     * per frame (3 decimals, "%.5f" times), and AllBody's height scaled from the reference's hips-to-foot to the
     * model's.
     */
    static LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>> retarget(Clip ref,
        Map<String, RuleRig.Joint> sk) {
        var t = ref.times();
        var rests = new HashMap<String, double[]>();
        var poses = new HashMap<String, double[][]>();
        var out = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
        var times = new ArrayList<String>();
        for (var x : t) {
            times.add(MotionRules.fixed(x, 5));
        }
        for (var b : MAPPING) {
            if (!sk.containsKey(b) || !ref.rotation().containsKey(b)) {
                continue;
            }
            var joint = sk.get(b);
            var local = RuleRig.mul(RuleRig.inv(posed(joint.parent(), sk, ref, rests, poses)),
                posed(b, sk, ref, rests, poses));
            var rows = new double[local.length][];
            for (var i = 0; i < local.length; i++) {
                rows[i] = RuleRig.toEuler(local[i]);
            }
            rows = RuleRig.unwrap(rows);
            var turns = new double[3];
            for (var c = 0; c < 3; c++) {
                turns[c] = 360 * Math.rint((rows[0][c] - joint.restEuler()[c]) * RADIANS * SIGN[c] / 360);
            }
            var values = new ArrayList<double[]>();
            for (var row : rows) {
                var v = new double[3];
                for (var c = 0; c < 3; c++) {
                    v[c] = RuleRig.round((row[c] - joint.restEuler()[c]) * RADIANS * SIGN[c] - turns[c], 3);
                }
                values.add(v);
            }
            var channels = new LinkedHashMap<String, RuleRig.Keys>();
            channels.put("rotation", new RuleRig.Keys(times, values, false));
            out.put(b, channels);
        }
        var hips = ref.hips();
        var size = Math.abs(sk.get("AllBody").pivot()[1] - sk.get("LeftFoot").pivot()[1])
            / Math.max(1, Math.abs(ref.bind().get("AllBody")[1] - ref.bind().get("LeftFoot")[1]));
        var height = new ArrayList<double[]>();
        for (var i = 0; i < t.length; i++) {
            height.add(new double[] {0, MotionRules.round((hips[i + 1] - hips[0]) * size, 3), 0});
        }
        out.get("AllBody").put("position", new RuleRig.Keys(times, height, true));
        return out;
    }

    private static double[] rest(String b, Map<String, RuleRig.Joint> sk, Map<String, double[]> cache) {
        var joint = sk.get(b);
        if (joint == null) {
            return IDENTITY;
        }
        var known = cache.get(b);
        if (known == null) {
            known = RuleRig.mul(rest(joint.parent(), sk, cache), joint.rest());
            cache.put(b, known);
        }
        return known;
    }

    private static double[][] posed(String b, Map<String, RuleRig.Joint> sk, Clip ref, Map<String, double[]> rests,
        Map<String, double[][]> cache) {
        var joint = sk.get(b);
        if (joint == null) {
            return one(IDENTITY);
        }
        var known = cache.get(b);
        if (known != null) {
            return known;
        }
        var points = ref.bind();
        if (!MAPPING.contains(b) || !ref.rotation().containsKey(b)) {
            known = RuleRig.mul(posed(joint.parent(), sk, ref, rests, cache), one(joint.rest()));
        } else {
            double[] align = IDENTITY;
            String child = null;
            for (var x : new String[] {"LeftForeArm", "LeftHand", "RightForeArm", "RightHand", "LeftLowerLeg",
                "LeftFoot", "RightLowerLeg", "RightFoot"}) {
                if (sk.containsKey(x) && sk.get(x).parent().equals(b) && points.containsKey(x)) {
                    child = x;
                    break;
                }
            }
            if (child != null) {
                align = between(minus(points.get(child), points.get(b)),
                    RuleRig.apply(rest(b, sk, rests), minus(sk.get(child).pivot(), joint.pivot())));
            } else if ((b.startsWith("Left") || b.startsWith("Right")) && (b.contains("Hand") || b.contains("Thumb")
                || b.contains("Index") || b.contains("Ring") || b.contains("Middle") || b.contains("Pinky"))) {
                var side = b.startsWith("Left") ? "Left" : "Right";
                align = between(minus(points.get(side + "ForeArm"), points.get(side + "Arm")),
                    RuleRig.apply(rest(side + "Arm", sk, rests), minus(sk.get(side + "ForeArm").pivot(),
                        sk.get(side + "Arm").pivot())));
            }
            known = RuleRig.mul(RuleRig.mul(ref.rotation().get(b), one(RuleRig.inv(align))),
                one(rest(b, sk, rests)));
        }
        cache.put(b, known);
        return known;
    }

    // ---- swim_hinge.change -------------------------------------------------------------------------------------------

    /**
     * swim_hinge.change: each arm's upper arm and forearm turned onto the reference's elbow hinge plane with the
     * model's own elbow axis, the hand following the reference hand (rotation vector soft-capped 55 / 70 / 35
     * degrees), under the clip's own trunk; per bone the keys (3 decimals, "%.6f" times over the clip's length) thinned
     * within 0.25 degrees. tracks: the clip's rotation tracks by bone (degrees, as keyed).
     */
    static Map<String, RuleRig.Keys> hinge(Clip ref, double length, Map<String, RuleRig.Track> tracks,
        Map<String, RuleRig.Joint> sk) {
        var out = new LinkedHashMap<String, RuleRig.Keys>();
        var n = ref.times().length;
        var time = new double[n];
        for (var i = 0; i < n; i++) {
            time[i] = ref.times()[i] / ref.times()[n - 1] * length;
        }
        var keys = new ArrayList<String>();
        for (var x : time) {
            keys.add(MotionRules.fixed(x, 6));
        }
        var none = Map.<String, double[][]>of();
        for (var side : new String[] {"Left", "Right"}) {
            var u = side + "Arm";
            var m = side + "ForeArm";
            var h = side + "Hand";
            var hinge = ref.hinge().get(side);
            var posed = new HashMap<String, double[][]>();
            var chain = new ArrayList<String>();
            for (var j = sk.get(u).parent(); sk.containsKey(j); j = sk.get(j).parent()) {
                chain.add(0, j);
            }
            for (var j : chain) {
                posed.put(j, RuleRig.mul(world(sk.get(j).parent(), sk, posed), sampled(tracks.get(j), sk.get(j),
                    time)));
            }
            var d1 = effective(sk, u, m);
            var d2 = effective(sk, m, h);
            var axis = RuleRig.apply(world(m, sk, none)[0], new double[] {1, 0, 0});
            for (var j : new String[] {u, m, h}) {
                var parent = world(sk.get(j).parent(), sk, posed);
                var rest = sk.get(j).rest();
                double[][] local;
                if (!j.equals(h)) {
                    var bone = RuleRig.apply(world(j, sk, none)[0], j.equals(u) ? d1 : d2);
                    var vectors = j.equals(u) ? hinge.upper() : hinge.fore();
                    var frames = new double[n][];
                    for (var i = 0; i < n; i++) {
                        frames[i] = basis(hinge.axis()[i], vectors[i]);
                    }
                    var target = RuleRig.mul(RuleRig.mul(frames, one(RuleRig.inv(basis(axis, bone)))),
                        one(world(j, sk, none)[0]));
                    local = RuleRig.mul(RuleRig.inv(parent), target);
                } else {
                    var wanted = RuleRig.mul(RuleRig.mul(RuleRig.mul(RuleRig.inv(parent), hinge.hand()),
                        one(between(d2, hinge.bind()))), one(rest));
                    var turn = RuleRig.mul(one(RuleRig.inv(rest)), wanted);
                    var cap = new double[] {55. * DEGREES, 70. * DEGREES, 35. * DEGREES};
                    local = new double[turn.length][];
                    for (var i = 0; i < turn.length; i++) {
                        var rv = RuleRig.rotvec(turn[i]);
                        var capped = new double[3];
                        for (var c = 0; c < 3; c++) {
                            capped[c] = cap[c] * StrictMath.tanh(rv[c] / cap[c]);
                        }
                        local[i] = RuleRig.mul(rest, RuleRig.fromRotvec(capped));
                    }
                }
                posed.put(j, RuleRig.mul(parent, local));
                var values = new ArrayList<double[]>();
                for (var row : angles(local, sk.get(j).restEuler())) {
                    values.add(new double[] {RuleRig.round(row[0], 3), RuleRig.round(row[1], 3),
                        RuleRig.round(row[2], 3)});
                }
                out.put(j, RuleRig.thin(new RuleRig.Keys(keys, values, false), .25));
            }
        }
        return out;
    }

    /** swim_hinge.sample: a bone's local turn at the times (rest without a track). */
    private static double[][] sampled(@Nullable RuleRig.Track track, RuleRig.Joint joint, double[] times) {
        if (track == null) {
            return one(joint.rest());
        }
        var result = new double[times.length][];
        for (var i = 0; i < times.length; i++) {
            var v = track.at(times[i]);
            var r = joint.restEuler();
            result[i] = RuleRig.euler(new double[] {r[0] + v[0] * SIGN[0] * DEGREES, r[1] + v[1] * SIGN[1] * DEGREES,
                r[2] + v[2] * SIGN[2] * DEGREES});
        }
        return result;
    }
}
