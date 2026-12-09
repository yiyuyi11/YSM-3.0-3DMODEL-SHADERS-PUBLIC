package com.elfmcys.ysm.format.parser;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * The downed and revive clips that the Conquest compat (gd656conquest) plays on its own controller, made by rule from
 * the model's skeleton like the stage clips: HumanMega reference clips retargeted whole and the arms rebuilt on the
 * reference's elbow hinge ({@link MotionRulesStage}'s steps), then put on the ground by the body's mesh points.
 * <ul>
 * <li>stage:downed_in (Knockdown01 - Fall): falling onto the back when downed, the arms easing into the lying pose's.
 * stage:downed_out (Knockdown01 - StandUp): getting up when revived, from the lying pose into the reference's crouch
 * (its kip-up off the back is left out) and standing up from there.</li>
 * <li>stage:downed (Knockdown01 - Ground): lying on the back with the left hand pressed on the wound (IdleWounded01's
 * left arm), breathing slowly, shallower as the bleed-out runs; being revived, the chest and head lift by the revive's
 * progress and the head turns toward the reviver's side; calling for help, the right arm reaches for the sky (the
 * pressing arm below, from the lying chest) and the hand waves. Molang eases each of these from the inputs
 * ysm.conquest_being_revived, revive_progress, reviver_side, calling_help and bleed_out (absent symbols read 0: the
 * plain lying pose).</li>
 * <li>stage:reviving_in / reviving / reviving_out (HammeringGround01_R - Begin / Loop / Stop): kneeling beside the
 * patient, both hands pressing on its chest in front of the knees (the strike's right arm and its mirror image), the
 * body leaning into the press and back a little a hundred times a minute, the arms held; the arms ease into and out
 * of the press while kneeling down and standing up.</li>
 * </ul>
 * Every clip holds the bones above the posed ones (root, pelvis, spine, shoulder girdle) at rest, so nothing of the
 * gait or held-item controllers under it shows through. The lowest mesh point (cloth left out) lies on the ground: the
 * lying and kneeling poses are lowered or raised onto it, the falls and rises ease that shift in with the hips' drop and
 * never let a point sink under the ground. The reference data is the resource {@value #RESOURCE} (added
 * to the build like humanmega_rules_stage.json; made by ~/ysm/tools/rulegen/conquest/conquestdata.py): without
 * it, or without a bone the rules pose by name, no clip is made.
 */
final class MotionRulesConquest {
    private static final String RESOURCE = "humanmega_rules_conquest.json";
    /** The bones the rules pose by name (every imported humanoid has them). */
    private static final List<String> REQUIRED = List.of("AllBody", "UpBody", "AllHead", "Head", "LeftArm",
        "LeftForeArm", "LeftHand", "RightArm", "RightForeArm", "RightHand", "LeftLeg", "LeftLowerLeg", "LeftFoot",
        "RightLeg", "RightLowerLeg", "RightFoot");
    private static final String FALL = "Knockdown01 - Fall";
    private static final String GROUND = "Knockdown01 - Ground";
    private static final String STAND_UP = "Knockdown01 - StandUp";
    private static final String WOUNDED = "IdleWounded01";
    private static final String KNEEL = "HammeringGround01_R - Begin";
    private static final String STRIKE = "HammeringGround01_R - Loop";
    private static final String RISE = "HammeringGround01_R - Stop";
    /** The strike loop's frame where the striking hand is lowest, in front of the knees at the body's middle. */
    private static final int PRESS_FRAME = 11;
    /** StandUp's frame (index) of its deepest crouch, after the kip-up: the revived body rises into it from lying. */
    private static final int CROUCH_FRAME = 15;
    /** Seconds from lying to that crouch, and the keys made over them. */
    private static final double RISE_TIME = 0.5;
    private static final int RISE_STEPS = 10;
    /**
     * The press: one every PRESS_PERIOD seconds (100 a minute), the body (the arms held) swaying PRESS_SWAY of the way
     * from the strike toward the strike loop's upright first frame and back, keyed PRESS_STEPS times a press.
     */
    private static final double PRESS_PERIOD = 0.6;
    private static final double PRESS_SWAY = 0.3;
    private static final int PRESS_STEPS = 12;
    /** Resampled arm keys are thinned within this many degrees (as the elbow hinge's), heights within these pixels. */
    private static final double ARM_THIN = .25;
    private static final double HEIGHT_THIN = .045;
    private static final String HOLD = "hold_on_last_frame";

    private MotionRulesConquest() {}

    /** The resource read once (the JSON tree is not kept); null without it. */
    private static final class Reference {
        @Nullable
        static final Map<String, MotionRulesStage.Clip> CLIPS = load();

        @Nullable
        private static Map<String, MotionRulesStage.Clip> load() {
            try (var stream = MotionRulesConquest.class.getResourceAsStream(RESOURCE)) {
                if (stream == null) {
                    return null;
                }
                var data = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
                    .getAsJsonObject();
                var clips = new HashMap<String, MotionRulesStage.Clip>();
                data.getAsJsonObject("clips").entrySet().forEach(e -> clips.put(e.getKey(),
                    MotionRulesStage.parse(e.getValue().getAsJsonObject())));
                return Map.copyOf(clips);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /** A reference clip on the skeleton: its length (s), its frame times over that length, the keys per channel. */
    private record Pose(double length, double[] times,
        LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>> bones) {
        double[] at(String bone, String channel, double time) {
            return MotionRulesStage.track(bones.get(bone).get(channel)).at(time);
        }

        /** Every rotated bone's turn at a time (degrees, as keyed). */
        Map<String, double[]> frame(double time) {
            var result = new LinkedHashMap<String, double[]>();
            bones.forEach((bone, channels) -> {
                if (channels.containsKey("rotation")) {
                    result.put(bone, at(bone, "rotation", time));
                }
            });
            return result;
        }

        double height(double time) {
            return at("AllBody", "position", time)[1];
        }

        double end() {
            return times[times.length - 1];
        }
    }

    /**
     * Puts the six clips (whole clips, "replace") into rules. body: the finished body's measures and mesh points
     * ({@link HumanoidImport#proneBody}).
     */
    static void clips(JsonObject rules, Map<String, TaczRetarget.Bone> skeleton, HumanoidMotion.ProneBody body) {
        var references = Reference.CLIPS;
        if (references == null) {
            return;
        }
        var sk = RuleRig.joints(skeleton);
        for (var bone : REQUIRED) {
            if (!sk.containsKey(bone)) {
                return;
            }
        }
        var ground = new Ground(new EndfieldLocomotion.Target(skeleton), body.points());
        var made = new LinkedHashMap<String, JsonObject>();

        // The press: the strike's right arm and its mirror image, both hands in front of the knees at the middle.
        var strike = pose(references.get(STRIKE), sk);
        var press = new LinkedHashMap<String, double[]>();
        strike.frame(strike.times()[PRESS_FRAME]).forEach((bone, turn) -> {
            if (arm(bone, "Right")) {
                press.put(bone, turn);
                var mirror = "Left" + bone.substring("Right".length());
                if (sk.containsKey(mirror)) {
                    press.put(mirror, new double[] {turn[0], -turn[1], -turn[2]});
                }
            }
        });

        // Lying: Ground's pose with the left hand on the wound; for the call for help the pressing right arm, which
        // points from the lying chest to the sky.
        var lying = pose(references.get(GROUND), sk);
        var down = lying.frame(0);
        pose(references.get(WOUNDED), sk).frame(0).forEach((bone, turn) -> {
            if (arm(bone, "Left")) {
                down.put(bone, turn);
            }
        });
        var reach = new LinkedHashMap<String, double[]>();
        for (var part : new String[] {"RightArm", "RightForeArm", "RightHand"}) {
            reach.put(part, press.get(part));
        }
        var downHeight = lying.height(0) - ground.lowest(still(down, lying.height(0), sk), 0);
        made.put("stage:downed", downed(down, reach, downHeight, sk));
        var fall = pose(references.get(FALL), sk);
        var lyingFall = fall.height(fall.end());
        made.put("stage:downed_in", transition(fall, down, sk, ground, t -> smooth((t / fall.end() - .55) / .45),
            share(fall.height(0), lyingFall), downHeight - lyingFall));
        var getUp = getUp(down, lying.height(0), pose(references.get(STAND_UP), sk));
        made.put("stage:downed_out", transition(getUp, Map.of(), sk, ground, t -> 0,
            share(getUp.height(getUp.end()), lying.height(0)), downHeight - lying.height(0)));

        // Kneeling down, pressing, standing up. The strike loop's first frame (where kneeling down ends and standing
        // up starts) with the pressing arms, on the ground:
        var upright = -ground.lowest(json(withArms(strike, press, t -> 1), sk), 0);
        made.put("stage:reviving", pressLoop(pressing(strike, press), sk, ground));
        var kneel = pose(references.get(KNEEL), sk);
        made.put("stage:reviving_in", transition(kneel, press, sk, ground, t -> smooth((t / kneel.end() - .3) / .7),
            share(kneel.height(0), kneel.height(kneel.end())), upright));
        var rise = pose(references.get(RISE), sk);
        made.put("stage:reviving_out", transition(rise, press, sk, ground, t -> 1 - smooth(t / rise.end() / .5),
            share(rise.height(rise.end()), rise.height(0)), upright));

        made.forEach(rules::add);
    }

    /** A reference clip retargeted onto the skeleton, keys thinned, the arms rebuilt on its elbow hinge. */
    private static Pose pose(MotionRulesStage.Clip ref, Map<String, RuleRig.Joint> sk) {
        var bones = MotionRulesStage.retarget(ref, sk);
        for (var channels : bones.values()) {
            channels.replaceAll((channel, keys) -> RuleRig.thin(keys, channel.equals("position") ? .045 : .65));
        }
        var n = ref.times().length;
        var length = MotionRules.round(ref.times()[n - 1], 5);
        MotionRulesStage.hinge(ref, length, MotionRulesStage.tracks(bones), sk).forEach((bone, keys) -> bones
            .computeIfAbsent(bone, b -> new LinkedHashMap<>()).put("rotation", keys));
        var times = new double[n];
        for (var i = 0; i < n; i++) {
            times[i] = ref.times()[i] / ref.times()[n - 1] * length;
        }
        return new Pose(length, times, bones);
    }

    /**
     * Getting up: from the lying pose (turns and AllBody's height) into StandUp's crouch over RISE_TIME (smoothstep,
     * each lying angle taken nearest the crouch's), then StandUp from the crouch to its end.
     */
    private static Pose getUp(Map<String, double[]> lying, double height, Pose standUp) {
        var crouchTime = standUp.times()[CROUCH_FRAME];
        var times = new double[RISE_STEPS + standUp.times().length - CROUCH_FRAME];
        for (var i = 0; i < RISE_STEPS; i++) {
            times[i] = RISE_TIME * i / RISE_STEPS;
        }
        for (var i = CROUCH_FRAME; i < standUp.times().length; i++) {
            times[RISE_STEPS + i - CROUCH_FRAME] = RISE_TIME + standUp.times()[i] - crouchTime;
        }
        var bones = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
        standUp.bones().forEach((bone, channels) -> {
            var made = new LinkedHashMap<String, RuleRig.Keys>();
            channels.forEach((channel, keys) -> {
                var position = channel.equals("position");
                var crouch = standUp.at(bone, channel, crouchTime);
                var start = position ? new double[] {0, height, 0} : lying.getOrDefault(bone, crouch);
                var keyTimes = new ArrayList<String>();
                var values = new ArrayList<double[]>();
                for (var t : times) {
                    var value = standUp.at(bone, channel, Math.max(0, t - RISE_TIME) + crouchTime);
                    if (t < RISE_TIME) {
                        var w = smooth(t / RISE_TIME);
                        for (var c = 0; c < 3; c++) {
                            var from = position ? start[c] : start[c] + 360 * Math.rint((crouch[c] - start[c]) / 360);
                            value[c] = from + (crouch[c] - from) * w;
                        }
                    }
                    for (var c = 0; c < 3; c++) {
                        value[c] = RuleRig.round(value[c], 3);
                    }
                    keyTimes.add(MotionRules.fixed(t, 6));
                    values.add(value);
                }
                made.put(channel, RuleRig.thin(new RuleRig.Keys(keyTimes, values, position), position ? .045 : .65));
            });
            bones.put(bone, made);
        });
        return new Pose(MotionRules.round(times[times.length - 1], 5), times, bones);
    }

    /** A bone of one side's arm chain (upper arm, forearm, hand, fingers) as the retarget names them. */
    private static boolean arm(String bone, String side) {
        return bone.startsWith(side) && !bone.contains("Leg") && !bone.contains("Foot");
    }

    /** Smoothstep of x clamped to [0, 1]. */
    private static double smooth(double x) {
        var u = Math.max(0, Math.min(1, x));
        return u * u * (3 - 2 * u);
    }

    /** The share (clamped to [0, 1]) of the way from one hips height to another at a height. */
    private static DoubleUnaryOperator share(double from, double to) {
        return height -> Math.abs(to - from) < 1e-6 ? 1 : Math.max(0, Math.min(1, (height - from) / (to - from)));
    }

    /**
     * A fall into a held pose or a rise out of it: the clip's keys, each arm chain eased toward the pose's (weight: the
     * pose's share at a time), the key jumps fixed ({@link RuleKeyJumps}), and AllBody's height shifted by the held
     * pose's ground shift times the hips' share of the way to the held pose (lowShare of the height), raised wherever a
     * mesh point would sink under the ground.
     */
    private static JsonObject transition(Pose clip, Map<String, double[]> held, Map<String, RuleRig.Joint> sk,
        Ground ground, DoubleUnaryOperator weight, DoubleUnaryOperator lowShare, double shift) {
        var result = RuleKeyJumps.fix(clip(json(withArms(clip, held, weight), sk), clip.length(), HOLD));
        var bones = result.getAsJsonObject("bones");
        var keys = new ArrayList<String>();
        var values = new ArrayList<double[]>();
        for (var t : halfFrames(clip.times())) {
            var base = clip.height(t);
            var lift = Math.max(lowShare.applyAsDouble(base) * shift, -ground.lowest(bones, t));
            keys.add(MotionRules.fixed(t, 6));
            values.add(new double[] {0, RuleRig.round(base + lift, 3), 0});
        }
        bones.getAsJsonObject("AllBody").add("position",
            MotionRulesStage.keys(RuleRig.thin(new RuleRig.Keys(keys, values, true), HEIGHT_THIN)));
        return result;
    }

    /** The frame times and the times halfway between them: the fast turns of a fall or rise dip between frames. */
    private static double[] halfFrames(double[] times) {
        var result = new double[times.length * 2 - 1];
        for (var i = 0; i < times.length; i++) {
            result[2 * i] = times[i];
            if (i + 1 < times.length) {
                result[2 * i + 1] = (times[i] + times[i + 1]) / 2;
            }
        }
        return result;
    }

    /**
     * The clip's keys with each arm chain bone the pose holds resampled at the clip's frames, eased from the clip's
     * turn to the pose's by weight (time to the pose's share), the pose's angles taken nearest the clip's.
     */
    private static LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>> withArms(Pose clip,
        Map<String, double[]> held, DoubleUnaryOperator weight) {
        var result = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
        clip.bones().forEach((bone, channels) -> result.put(bone, new LinkedHashMap<>(channels)));
        held.forEach((bone, turn) -> {
            if (!arm(bone, "Left") && !arm(bone, "Right") || !result.containsKey(bone)
                || !result.get(bone).containsKey("rotation")) {
                return;
            }
            var keys = new ArrayList<String>();
            var values = new ArrayList<double[]>();
            for (var t : clip.times()) {
                var from = clip.at(bone, "rotation", t);
                var w = weight.applyAsDouble(t);
                var value = new double[3];
                for (var c = 0; c < 3; c++) {
                    var to = turn[c] + 360 * Math.rint((from[c] - turn[c]) / 360);
                    value[c] = RuleRig.round(from[c] + (to - from[c]) * w, 3);
                }
                keys.add(MotionRules.fixed(t, 6));
                values.add(value);
            }
            result.get(bone).put("rotation", RuleRig.thin(new RuleRig.Keys(keys, values, false), ARM_THIN));
        });
        return result;
    }

    /**
     * The press: every bone at the strike (the arms at the pressing pose) swaying PRESS_SWAY of the way toward the
     * strike loop's upright first frame and back over PRESS_PERIOD, cosine-eased, the arms held.
     */
    private static Pose pressing(Pose strike, Map<String, double[]> press) {
        var times = new double[PRESS_STEPS + 1];
        for (var i = 0; i <= PRESS_STEPS; i++) {
            times[i] = PRESS_PERIOD * i / PRESS_STEPS;
        }
        var strikeTime = strike.times()[PRESS_FRAME];
        var bones = new LinkedHashMap<String, LinkedHashMap<String, RuleRig.Keys>>();
        strike.bones().forEach((bone, channels) -> {
            var made = new LinkedHashMap<String, RuleRig.Keys>();
            channels.forEach((channel, keys) -> {
                var position = channel.equals("position");
                var held = !position && press.containsKey(bone);
                var at = held ? press.get(bone) : strike.at(bone, channel, strikeTime);
                var upright = strike.at(bone, channel, 0);
                var keyTimes = new ArrayList<String>();
                var values = new ArrayList<double[]>();
                for (var t : times) {
                    var sway = held ? 0 : PRESS_SWAY * (1 - Math.cos(2 * Math.PI * t / PRESS_PERIOD)) / 2;
                    var value = new double[3];
                    for (var c = 0; c < 3; c++) {
                        var to = position ? upright[c] : upright[c] + 360 * Math.rint((at[c] - upright[c]) / 360);
                        value[c] = RuleRig.round(at[c] + (to - at[c]) * sway, 3);
                    }
                    keyTimes.add(MotionRules.fixed(t, 6));
                    values.add(value);
                }
                made.put(channel, RuleRig.thin(new RuleRig.Keys(keyTimes, values, position), position ? .045 : .25));
            });
            bones.put(bone, made);
        });
        return new Pose(PRESS_PERIOD, times, bones);
    }

    /** The press loop: the key jumps fixed, AllBody's height keeping the lowest point on the ground. */
    private static JsonObject pressLoop(Pose pressing, Map<String, RuleRig.Joint> sk, Ground ground) {
        var result = RuleKeyJumps.fix(clip(json(pressing.bones(), sk), pressing.length(), Boolean.TRUE));
        var bones = result.getAsJsonObject("bones");
        var keys = new ArrayList<String>();
        var values = new ArrayList<double[]>();
        for (var t : pressing.times()) {
            keys.add(MotionRules.fixed(t, 6));
            values.add(new double[] {0, RuleRig.round(pressing.height(t) - ground.lowest(bones, t), 3), 0});
        }
        bones.getAsJsonObject("AllBody").add("position",
            MotionRulesStage.keys(RuleRig.thin(new RuleRig.Keys(keys, values, true), HEIGHT_THIN)));
        return result;
    }

    /** The lying pose: every bone still but for the Molang the inputs drive (see the class). */
    private static JsonObject downed(Map<String, double[]> down, Map<String, double[]> reach, double height,
        Map<String, RuleRig.Joint> sk) {
        var bones = still(down, height, sk);
        var body = turn(down, "AllBody");
        bones.getAsJsonObject("AllBody").add("rotation", array(driver(body[0]), body[1], body[2]));
        var chest = turn(down, "UpBody");
        bones.getAsJsonObject("UpBody").add("rotation",
            array(number(chest[0]) + " + 1.2 * v.cq_breath + 14 * v.cq_lift + 3 * v.cq_help",
                number(chest[1]) + " + 3 * math.sin(query.life_time * 260) * v.cq_help", chest[2]));
        var neck = turn(down, "AllHead");
        bones.getAsJsonObject("AllHead").add("rotation",
            array(number(neck[0]) + " + 0.6 * v.cq_breath + 8 * v.cq_lift + 6 * v.cq_help - 4 * v.cq_bleed",
                number(neck[1]) + " + 14 * v.cq_side * v.cq_rev", neck[2]));
        var head = turn(down, "Head");
        bones.getAsJsonObject("Head").add("rotation", array(number(head[0]) + " + 6 * v.cq_lift + 4 * v.cq_help",
            number(head[1]) + " + 26 * v.cq_side * v.cq_rev", head[2]));
        reach.forEach((bone, raised) -> {
            var lying = turn(down, bone);
            var components = new Object[3];
            for (var c = 0; c < 3; c++) {
                var to = raised[c] + 360 * Math.rint((lying[c] - raised[c]) / 360);
                var term = number(lying[c]) + " + " + number(to - lying[c]) + " * v.cq_help";
                if (bone.equals("RightHand") && c == 2) {
                    term += " + 20 * math.sin(query.life_time * 420) * v.cq_help";
                }
                components[c] = term;
            }
            bones.getAsJsonObject(bone).add("rotation", array(components));
        });
        return clip(bones, 4.0, Boolean.TRUE);
    }

    /**
     * The Molang that eases the inputs, run by AllBody's X rotation each frame (it keeps that rotation's value): being
     * revived, calling for help, the reviver's side, the bleed-out, the lift (being revived times the revive's
     * progress) and the breath (a 4 s cycle, shallower as the bleed-out runs).
     */
    private static String driver(double value) {
        return "v.cq_dt = math.clamp(query.life_time - v.cq_t, 0, 0.25); v.cq_t = query.life_time;"
            + " v.cq_rev = v.cq_rev + ((ysm.conquest_being_revived ? 1 : 0) - v.cq_rev) * math.min(v.cq_dt / 0.35, 1);"
            + " v.cq_help = v.cq_help + ((ysm.conquest_calling_help ? 1 : 0) - v.cq_help) * math.min(v.cq_dt / 0.2, 1);"
            + " v.cq_side = v.cq_side + (math.clamp(ysm.conquest_reviver_side, -1, 1) - v.cq_side)"
            + " * math.min(v.cq_dt / 0.5, 1);"
            + " v.cq_bleed = v.cq_bleed + (math.clamp(ysm.conquest_bleed_out, 0, 1) - v.cq_bleed)"
            + " * math.min(v.cq_dt, 1);"
            + " v.cq_lift = v.cq_rev * (0.45 + 0.55 * math.clamp(ysm.conquest_revive_progress, 0, 1));"
            + " v.cq_breath = math.sin(query.life_time * 90) * (1 - 0.6 * v.cq_bleed);"
            + " return " + number(value) + ";";
    }

    private static double[] turn(Map<String, double[]> pose, String bone) {
        var turn = pose.get(bone);
        return turn != null ? turn : new double[3];
    }

    /** A clip's bones as JSON, the bones above the posed ones held at rest. */
    private static JsonObject json(Map<String, LinkedHashMap<String, RuleRig.Keys>> bones,
        Map<String, RuleRig.Joint> sk) {
        var result = new JsonObject();
        bones.forEach((bone, channels) -> {
            var object = new JsonObject();
            channels.forEach((channel, keys) -> object.add(channel, MotionRulesStage.keys(keys)));
            result.add(bone, object);
        });
        rest(result, sk);
        return result;
    }

    /** A still pose's bones as JSON: each rotation constant, AllBody at a height, the bones above held at rest. */
    private static JsonObject still(Map<String, double[]> pose, double height, Map<String, RuleRig.Joint> sk) {
        var bones = new JsonObject();
        pose.forEach((bone, turn) -> bones.add(bone, channel("rotation", vector(turn))));
        bones.getAsJsonObject("AllBody").add("position", position(height));
        rest(bones, sk);
        return bones;
    }

    /**
     * Holds at rest every bone above the posed ones that the clip does not key (root, pelvis, spine and chest, the
     * shoulder girdle, neck helpers), so no controller under this one moves them.
     */
    private static void rest(JsonObject bones, Map<String, RuleRig.Joint> sk) {
        var above = new LinkedHashSet<String>();
        for (var bone : List.copyOf(bones.keySet())) {
            var joint = sk.get(bone);
            for (var parent = joint == null ? "" : joint.parent(); sk.containsKey(parent);
                parent = sk.get(parent).parent()) {
                above.add(parent);
            }
        }
        for (var bone : above) {
            if (!bones.has(bone)) {
                var channels = channel("rotation", vector(new double[3]));
                channels.add("position", vector(new double[3]));
                bones.add(bone, channels);
            }
        }
    }

    private static JsonObject clip(JsonObject bones, double length, Object loop) {
        var clip = new JsonObject();
        clip.addProperty(AnimationOverlay.MODE_KEY, AnimationOverlay.REPLACE);
        clip.addProperty("animation_length", length);
        clip.add("bones", bones);
        if (loop instanceof Boolean flag) {
            clip.addProperty("loop", flag);
        } else {
            clip.addProperty("loop", loop.toString());
        }
        return clip;
    }

    private static JsonObject channel(String name, JsonArray value) {
        var channels = new JsonObject();
        channels.add(name, value);
        return channels;
    }

    private static JsonArray vector(double[] value) {
        var array = new JsonArray();
        for (var c = 0; c < 3; c++) {
            array.add(RuleRig.round(value[c], 3));
        }
        return array;
    }

    private static JsonArray position(double height) {
        var array = new JsonArray();
        array.add(0L);
        array.add(RuleRig.round(height, 3));
        array.add(0L);
        return array;
    }

    /**
     * A vector of Molang strings, its number components (Double) written as strings too: in game a vector mixing
     * numbers and expressions drops its expression ({@link HumanoidImport#stringifyMixedVectors}).
     */
    private static JsonArray array(Object... components) {
        var array = new JsonArray();
        for (var component : components) {
            array.add(component instanceof String text ? text : number((Double)component));
        }
        return array;
    }

    /** A number inside Molang: 3 decimals, no negative zero. */
    private static String number(double value) {
        var rounded = RuleRig.round(value, 3);
        return MotionRules.fixed(rounded == 0 ? 0 : rounded, 3);
    }

    /** The body's mesh points (cloth left out), for the lowest point under a pose. */
    private record Ground(EndfieldLocomotion.Target target, List<HumanoidMotion.Contact> points) {
        /** The lowest point's height (pixels) posed by the bones' keys at a time; 0 without points. */
        double lowest(JsonObject bones, double time) {
            var pose = PosedSkeleton.of(target, bones, (float)time);
            var transforms = new HashMap<String, Matrix4f>();
            var point = new Vector3f();
            var low = Double.POSITIVE_INFINITY;
            for (var contact : points) {
                if (target.bones.containsKey(contact.bone())) {
                    low = Math.min(low, transforms.computeIfAbsent(contact.bone(), pose::transform)
                        .transformPosition(contact.point(), point).y);
                }
            }
            return Double.isInfinite(low) ? 0 : low;
        }
    }
}
