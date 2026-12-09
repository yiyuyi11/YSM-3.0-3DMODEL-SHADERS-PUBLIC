package com.elfmcys.ysm.format.parser;

import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.DEGREES;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.SIGN;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.angles;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.apply;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.basis;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.between;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.cross;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.dot;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.effective;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.fromMatrix;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.fromQuat;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.linspace;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.local;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.matrix;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.minus;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.mul;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.norm;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.one;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.plus;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.repeat;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.times;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.unit;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * The airborne jump clips of {@link MotionRulesStage}: stage:jump_up / stage:fall (thighs and shins), the held-item
 * airborne torso (stage:held_air_up / _fall), the empty-hand arms over a jump with a held item's legs (stage:jump_arms
 * / stage:fall_arms) and the empty-hand plain jump (stage:plain_jump_body / _arms), from pelica's run_jump_start_l
 * (Endfield) on the model's legs and arms as the v19.63 scripts made them, then rewritten by the jump fix package's
 * generator (gen.py: the chest carries the arm swing, the arms soft-limited in the chest frame, at most 23 degrees
 * per 1/30 s):
 * <ul>
 * <li>handed.jump: each leg's two-bone IK to the clip's foot goals (frames 0-24 by 2 in 0.25 s, 26-83 by 3 in 0.48 s,
 * 0-84 in 1.4 s for the plain jump, whose feet take the goals' turn on the rounded legs).</li>
 * <li>hinged_jump_geometry.tracks: each arm's IK to the clip's hand goals (scaled by the model's height) on an elbow
 * hinge, the hand following the goal's turn (soft-capped), under the clip's UpBody; pack_balanced's softening and the
 * helper bones at rest; air_gaze / pack_original's gaze (neck and head turned back toward the view).</li>
 * <li>pack_original, jump_shoulder (the chest and collarbones share the UpBody lean and the arm swing; the settings
 * table below), correct_elbow_pole (the right elbow on the source's muscle-FK elbow plane), jump_follow (the torso
 * turns with the arms, keys between frames on the shortest path, arm turns rate-limited).</li>
 * </ul>
 */
final class MotionRulesStageJump {
    private static final String MODE = AnimationOverlay.MODE_KEY;
    private static final String HOLD = "hold_on_last_frame";
    private static final double[] DOWN = {0, -1, 0};
    private static final double[][] FLIP = {{1, 0, 0}, {0, 1, 0}, {0, 0, -1}};

    private MotionRulesStageJump() {}

    // ---- data --------------------------------------------------------------------------------------------------------

    /** The resource's jump data: frames 0-84 (42 humanoid values), idle frame 0, right arm FK, constant tracks. */
    private record Data(double[][] frames, double[] idle, double[][][] reference, double[][] heldUp,
        double[][] heldFall, double[] fallYaw, double[][] plainUp) {}

    /** The jump data, read once (null without the resource). */
    private static final class Holder {
        @Nullable
        static final Data DATA = data();
    }

    @Nullable
    private static Data data() {
        var jump = MotionRulesStage.jumpData();
        if (jump == null) {
            return null;
        }
        var reference = jump.getAsJsonArray("reference");
        var points = new double[reference.size()][][];
        for (var i = 0; i < points.length; i++) {
            points[i] = MotionRulesStage.rows(reference.get(i).getAsJsonArray());
        }
        return new Data(MotionRulesStage.rows(jump.getAsJsonArray("frames")),
            MotionRulesStage.column(jump.getAsJsonArray("idle")), points,
            MotionRulesStage.rows(jump.getAsJsonArray("held_air_up")),
            MotionRulesStage.rows(jump.getAsJsonArray("held_air_fall")),
            MotionRulesStage.column(jump.getAsJsonArray("fall_chest_yaw")),
            MotionRulesStage.rows(jump.getAsJsonArray("plain_upbody")));
    }

    /** A rotation channel: keys (times as written, degrees) or a constant (times null; ints: written as integers). */
    static final class Channel {
        @Nullable
        final List<String> times;
        final List<double[]> values;
        final boolean ints;

        Channel(@Nullable List<String> times, List<double[]> values, boolean ints) {
            this.times = times;
            this.values = values;
            this.ints = ints;
        }

        static Channel zero() {
            return new Channel(null, List.of(new double[] {0, 0, 0}), true);
        }

        double[] keyTimes() {
            var result = new double[times.size()];
            for (var i = 0; i < result.length; i++) {
                result[i] = Double.parseDouble(times.get(i));
            }
            return result;
        }

        /** numpy.interp of each column at the times (a constant: itself). */
        double[][] at(double[] at) {
            if (times == null) {
                return repeat(values.get(0), at.length);
            }
            var kt = keyTimes();
            var result = new double[at.length][3];
            var column = new double[values.size()];
            for (var c = 0; c < 3; c++) {
                for (var i = 0; i < column.length; i++) {
                    column[i] = values.get(i)[c];
                }
                for (var i = 0; i < at.length; i++) {
                    result[i][c] = RuleRig.interp(at[i], kt, column);
                }
            }
            return result;
        }

        /** The values in key order (a constant: one row). */
        double[][] rows() {
            return values.toArray(double[][]::new);
        }
    }

    /** A jump clip: its length and per bone the rotation channel (null: the bone keys no rotation). */
    static final class Clip {
        final double length;
        final LinkedHashMap<String, Channel> bones = new LinkedHashMap<>();

        Clip(double length) {
            this.length = length;
        }
    }

    // ---- entry -------------------------------------------------------------------------------------------------------

    /**
     * Puts the eight jump clips made for the skeleton into out (nothing without the reference data; no plain jump pair
     * for a rig whose collarbones have other names than jump_shoulder knows, see {@link #namedClavicles}), each with its
     * mirror image "&lt;name&gt;_r" ({@link RuleMirror}): the source jump leads with the left side, StagePlayback
     * alternates the two from jump to jump.
     */
    static void clips(Map<String, RuleRig.Joint> sk, String model, Map<String, JsonObject> out) {
        var data = Holder.DATA;
        if (data == null) {
            return;
        }
        var clips = userClips(sk, model, data);
        if (MotionRulesStageFix.fits(clips)) {
            MotionRulesStageFix.rewrite(clips);
        } else {
            System.out.println("[YSM] stage jump clips, " + model + ": no Bip001 or MMD spine and collarbones in the "
                + "rig, " + (clips.containsKey("stage:plain_jump_body") ? "" : "no plain jump pair, ")
                + "the jump clips stay as retargeted");
        }
        var images = new LinkedHashMap<String, JsonObject>();
        for (var entry : clips.entrySet()) {
            var clip = json(entry.getValue());
            out.put(entry.getKey(), clip);
            var image = RuleMirror.clip(clip, sk);
            if (image != null) {
                images.put(entry.getKey() + RuleMirror.SUFFIX, image);
            }
        }
        out.putAll(images);
    }

    /** The jump clip a mirror image "&lt;name&gt;_r" of {@link #clips} was made from, null for any other name. */
    @Nullable
    static String mirrored(String name) {
        if (!name.startsWith("stage:") || !name.endsWith(RuleMirror.SUFFIX)) {
            return null;
        }
        var base = name.substring(0, name.length() - RuleMirror.SUFFIX.length());
        return JUMP_CLIPS.contains(base) ? base : null;
    }

    /** The clips {@link #clips} makes (and mirrors). */
    private static final java.util.Set<String> JUMP_CLIPS = java.util.Set.of("stage:jump_up", "stage:fall",
        "stage:held_air_up", "stage:jump_arms", "stage:held_air_fall", "stage:fall_arms", "stage:plain_jump_body",
        "stage:plain_jump_arms");

    /** The clips as the user's operation package carried them (gen.py's input), by name. */
    private static LinkedHashMap<String, Clip> userClips(Map<String, RuleRig.Joint> sk, String model, Data data) {
        var clips = new LinkedHashMap<String, Clip>();
        clips.put("stage:jump_up", legs(sk, data, "jump_up"));
        clips.put("stage:fall", legs(sk, data, "fall"));
        var heldUp = held(sk, data.heldUp(), .25);
        clips.put("stage:held_air_up", heldUp);
        clips.put("stage:jump_arms", airArms(sk, data, heldUp, heldUp.bones.get("UpBody"), range(0, 26, 2), 1));
        var heldFall = held(sk, data.heldFall(), .48);
        clips.put("stage:held_air_fall", heldFall);
        // The fall arms were solved under the held fall torso's yaw before a later step raised it.
        var fallChest = new ArrayList<double[]>();
        for (var i = 0; i < data.heldFall().length; i++) {
            fallChest.add(new double[] {data.heldFall()[i][0], data.fallYaw()[i], data.heldFall()[i][2]});
        }
        var chest = new Channel(heldFall.bones.get("UpBody").times, fallChest, false);
        clips.put("stage:fall_arms", airArms(sk, data, heldFall, chest, range(26, 85, 3), .83));
        // jump_shoulder finds the collarbones by their Bip001 / MMD names; without them no plain jump pair
        // (StagePlayback then plays stage:jump_up / stage:fall and their arm clips for an empty-handed jump too)
        if (namedClavicles(sk)) {
            plain(sk, model, data, clips);
        }
        return clips;
    }

    /** Whether both hand chains hold a collarbone jump_shoulder takes by name (…Clavicle, 左肩, 右肩). */
    private static boolean namedClavicles(Map<String, RuleRig.Joint> sk) {
        for (var hand : new String[] {"LeftHand", "RightHand"}) {
            if (chainTo(sk, hand).stream()
                .noneMatch(j -> j.endsWith("Clavicle") || j.equals("左肩") || j.equals("右肩"))) {
                return false;
            }
        }
        return true;
    }

    private static int[] range(int start, int stop, int step) {
        var result = new int[(stop - start + step - 1) / step];
        for (var i = 0; i < result.length; i++) {
            result[i] = start + i * step;
        }
        return result;
    }

    private static JsonObject json(Clip clip) {
        var bones = new JsonObject();
        clip.bones.forEach((bone, channel) -> {
            var object = new JsonObject();
            if (channel != null) {
                object.add("rotation", json(channel));
            }
            bones.add(bone, object);
        });
        var result = new JsonObject();
        result.addProperty(MODE, AnimationOverlay.REPLACE);
        result.addProperty("animation_length", clip.length);
        result.addProperty("loop", HOLD);
        result.add("bones", bones);
        return result;
    }

    private static com.google.gson.JsonElement json(Channel channel) {
        if (channel.times == null) {
            var array = new JsonArray();
            for (var v : channel.values.get(0)) {
                if (channel.ints) {
                    array.add((long)v);
                } else {
                    array.add(v);
                }
            }
            return array;
        }
        var track = new JsonObject();
        for (var i = 0; i < channel.times.size(); i++) {
            var array = new JsonArray();
            for (var v : channel.values.get(i)) {
                array.add(v);
            }
            track.add(channel.times.get(i), array);
        }
        return track;
    }

    // ---- the source's frames -----------------------------------------------------------------------------------------

    /** hinged_jump_geometry.quat: a Unity (left-handed) quaternion of the frame as a turn in the scripts' axes. */
    private static double[] quat(double[] row, int at) {
        var m = matrix(fromQuat(new double[] {row[at], row[at + 1], row[at + 2], row[at + 3]}));
        var f = new double[3][3];
        for (var i = 0; i < 3; i++) {
            for (var j = 0; j < 3; j++) {
                f[i][j] = FLIP[i][i] * m[i][j] * FLIP[j][j];
            }
        }
        return fromMatrix(f);
    }

    private static double[][] quats(double[][] rows, int at) {
        var result = new double[rows.length][];
        for (var i = 0; i < rows.length; i++) {
            result[i] = quat(rows[i], at);
        }
        return result;
    }

    private static double[][] select(double[][] frames, int[] index) {
        var result = new double[index.length][];
        for (var i = 0; i < index.length; i++) {
            result[i] = frames[index[i]];
        }
        return result;
    }

    private static List<String> keys(double length, int n) {
        var result = new ArrayList<String>();
        for (var x : linspace(length, n)) {
            result.add(MotionRules.fixed(x, 6));
        }
        return result;
    }

    // ---- handed.jump -------------------------------------------------------------------------------------------------

    /** handed.jump: thigh and shin per side solved to the foot goal (stage:jump_up, stage:fall, the plain jump). */
    private static Clip legs(Map<String, RuleRig.Joint> sk, Data data, String kind) {
        double[][] a;
        double dur;
        switch (kind) {
            case "jump_up" -> {
                a = select(data.frames(), range(0, 26, 2));
                dur = .25;
            }
            case "fall" -> {
                a = select(data.frames(), range(26, 85, 3));
                dur = .48;
            }
            default -> {
                a = select(data.frames(), range(0, 85, 1));
                dur = 1.4;
            }
        }
        var clip = new Clip(dur);
        var pose = new HashMap<String, double[][]>();
        var n = a.length;
        for (var side : new Object[][] {{"Left", 14, -1.0}, {"Right", 21, 1.0}}) {
            var u = side[0] + "Leg";
            var m = side[0] + "LowerLeg";
            var e = side[0] + "Foot";
            int off = (Integer)side[1];
            double sgn = (Double)side[2];
            var d1 = effective(sk, u, m);
            var d2 = effective(sk, m, e);
            var l1 = norm(d1);
            var l2 = norm(d2);
            var upper = new double[n][];
            var lower = new double[n][];
            for (var i = 0; i < n; i++) {
                var body = fromQuat(new double[] {a[i][10], a[i][11], a[i][12], a[i][13]});
                var goal = RuleRig.apply(body, new double[] {a[i][off], a[i][off + 1], a[i][off + 2]});
                goal = new double[] {goal[0] * 1 - sgn * .10, goal[1] * 1, goal[2] * -1};
                var length = norm(goal);
                var direction = new double[] {goal[0] / length, goal[1] / length, goal[2] / length};
                var reach = Math.min(Math.max(length * (l1 + l2), Math.abs(l1 - l2) + .01), (l1 + l2) * .995);
                var pole = new double[] {sgn * .11, 0, -1};
                var along = dot(direction, pole);
                var perp = minus(pole, times(direction, along * 1.0));
                var size = norm(perp);
                perp = new double[] {perp[0] / size, perp[1] / size, perp[2] / size};
                var line = (l1 * l1 - l2 * l2 + reach * reach) / (2 * reach);
                var lift = Math.sqrt(Math.max(0, l1 * l1 - line * line));
                upper[i] = plus(times(direction, line), times(perp, lift));
                lower[i] = minus(times(direction, reach), upper[i]);
            }
            for (var j : new String[] {u, m}) {
                var parent = world(sk.get(j).parent(), sk, pose);
                var rest = sk.get(j).rest();
                var target = j.equals(u) ? upper : lower;
                var d = j.equals(u) ? d1 : d2;
                var local = new double[n][];
                for (var i = 0; i < n; i++) {
                    var inLocal = RuleRig.apply(RuleRig.inv(parent[parent.length == 1 ? 0 : i]), target[i]);
                    local[i] = RuleRig.mul(between(RuleRig.apply(rest, d), inLocal), rest);
                }
                pose.put(j, RuleRig.mul(parent, local));
                clip.bones.put(j, new Channel(keys(dur, n), MotionRulesStageMath.round3(angles(local,
                    sk.get(j).restEuler())), false));
            }
        }
        return clip;
    }

    /**
     * The plain jump's feet: the foot goal's turn against idle_loop's first frame, under the shins as keyed (the rounded
     * legs).
     */
    private static void feet(Map<String, RuleRig.Joint> sk, Data data, Clip clip) {
        var f = select(data.frames(), range(0, 85, 1));
        var pose = new HashMap<String, double[][]>();
        var nominal = Map.<String, double[][]>of();
        var hips = quats(f, 10);
        for (var side : new Object[][] {{"Left", 14}, {"Right", 21}}) {
            var e = side[0] + "Foot";
            int off = (Integer)side[1];
            for (var j : new String[] {side[0] + "Leg", side[0] + "LowerLeg"}) {
                pose.put(j, RuleRig.mul(world(sk.get(j).parent(), sk, pose),
                    MotionRulesStageMath.locals(sk.get(j).restEuler(), clip.bones.get(j).values)));
            }
            var parent = world(sk.get(e).parent(), sk, pose);
            var original = RuleRig.mul(quat(data.idle(), 10), quat(data.idle(), off + 3));
            var wanted = mul(RuleRig.inv(parent), hips, quats(f, off + 3), one(RuleRig.inv(original)),
                world(e, sk, nominal));
            clip.bones.put(e, new Channel(keys(1.4, f.length), MotionRulesStageMath.round3(angles(wanted,
                sk.get(e).restEuler())), false));
        }
    }

    // ---- hinged_jump_geometry.tracks, pack_balanced, air_gaze ----------------------------------------------------------

    /**
     * hinged_jump_geometry.tracks: per side the arm solved to the source's hand goals (frames ix) on the elbow hinge,
     * the hand following the goal's turn soft-capped 48 / 65 / 30 degrees, under the clip's UpBody (its keys' times).
     */
    private static Clip tracks(Map<String, RuleRig.Joint> sk, Data data, double length, Channel upBody, int[] ix) {
        var clip = new Clip(length);
        var times = upBody.times;
        var n = upBody.values.size();
        var pose = new HashMap<String, double[][]>();
        var nominal = Map.<String, double[][]>of();
        var upJoint = sk.get("UpBody");
        var up = new double[n][];
        for (var i = 0; i < n; i++) {
            var v = upBody.values.get(i);
            var e = RuleRig.toEuler(RuleRig.euler(new double[] {v[0] * SIGN[0] * DEGREES, v[1] * SIGN[1] * DEGREES,
                v[2] * SIGN[2] * DEGREES}));
            up[i] = RuleRig.euler(new double[] {e[0] + upJoint.restEuler()[0], e[1] + upJoint.restEuler()[1],
                e[2] + upJoint.restEuler()[2]});
        }
        pose.put("UpBody", RuleRig.mul(world(upJoint.parent(), sk, pose), up));
        var origin = sk.get("AllBody").pivot();
        var idle = data.idle();
        var height = norm(minus(sk.get("LeftFoot").pivot(), origin)) / norm(new double[] {idle[14], idle[15],
            idle[16]});
        var r = select(data.frames(), ix);
        var hip = quats(r, 10);
        for (var side : new Object[][] {{"Left", 28, -1.0}, {"Right", 35, 1.0}}) {
            var u = side[0] + "Arm";
            var m = side[0] + "ForeArm";
            var h = side[0] + "Hand";
            int offset = (Integer)side[1];
            double sgn = (Double)side[2];
            var d1 = effective(sk, u, m);
            var d2 = effective(sk, m, h);
            var l1 = norm(d1);
            var l2 = norm(d2);
            var goal = new double[n][];
            for (var i = 0; i < n; i++) {
                var g = RuleRig.apply(hip[i], new double[] {r[i][offset], r[i][offset + 1], -r[i][offset + 2]});
                goal[i] = plus(origin, times(g, height));
            }
            var shoulder = repeat(sk.get(u).pivot(), n);
            for (var par = sk.get(u).parent(); sk.containsKey(par); par = sk.get(par).parent()) {
                var joint = sk.get(par);
                var local = RuleRig.mul(RuleRig.inv(world(joint.parent(), sk, pose)), world(par, sk, pose));
                var moved = new double[n][];
                for (var i = 0; i < n; i++) {
                    moved[i] = plus(joint.pivot(), RuleRig.apply(local[local.length == 1 ? 0 : i],
                        minus(shoulder[i], joint.pivot())));
                }
                shoulder = moved;
            }
            var poleDirections = apply(pose.get("UpBody"), new double[] {sgn * .65, -.40, .75});
            var elbow = new double[n][];
            var lower = new double[n][];
            var hinge = new double[n][];
            for (var i = 0; i < n; i++) {
                var delta = minus(goal[i], shoulder[i]);
                var distance = norm(delta);
                var direction = new double[] {delta[0] / distance, delta[1] / distance, delta[2] / distance};
                var pole = poleDirections[poleDirections.length == 1 ? 0 : i];
                var sideways = minus(pole, times(direction, dot(direction, pole)));
                var size = Math.max(norm(sideways), .0001);
                sideways = new double[] {sideways[0] / size, sideways[1] / size, sideways[2] / size};
                var reach = Math.min(Math.max(distance, Math.abs(l1 - l2) + .005), (l1 + l2) * .995);
                var along = (l1 * l1 - l2 * l2 + reach * reach) / (2 * reach);
                elbow[i] = plus(times(direction, along), times(sideways, Math.sqrt(Math.max(0,
                    l1 * l1 - along * along))));
                lower[i] = minus(times(direction, reach), elbow[i]);
                var c = cross(elbow[i], lower[i]);
                var cn = norm(c);
                hinge[i] = new double[] {c[0] / cn, c[1] / cn, c[2] / cn};
            }
            var axis = RuleRig.apply(world(m, sk, nominal)[0], new double[] {1, 0, 0});
            for (var joint : new String[] {u, m, h}) {
                var parent = world(sk.get(joint).parent(), sk, pose);
                var rest = sk.get(joint).rest();
                double[][] local;
                if (!joint.equals(h)) {
                    var neutral = world(joint, sk, nominal)[0];
                    var bone = joint.equals(u) ? elbow : lower;
                    var fixed = RuleRig.inv(basis(axis, RuleRig.apply(neutral, joint.equals(u) ? d1 : d2)));
                    var aligned = new double[n][];
                    for (var i = 0; i < n; i++) {
                        aligned[i] = RuleRig.mul(RuleRig.mul(basis(hinge[i], bone[i]), fixed), neutral);
                    }
                    local = RuleRig.mul(RuleRig.inv(parent), aligned);
                } else {
                    var original = RuleRig.mul(quat(idle, 10), quat(idle, offset + 3));
                    var wanted = mul(RuleRig.inv(parent), hip, quats(r, offset + 3), one(RuleRig.inv(original)),
                        world(joint, sk, nominal));
                    var turn = RuleRig.mul(one(RuleRig.inv(rest)), wanted);
                    var caps = new double[] {48. * DEGREES, 65. * DEGREES, 30. * DEGREES};
                    local = new double[n][];
                    for (var i = 0; i < n; i++) {
                        var rv = RuleRig.rotvec(turn[i]);
                        var capped = new double[3];
                        for (var c = 0; c < 3; c++) {
                            capped[c] = caps[c] * StrictMath.tanh(rv[c] / caps[c]);
                        }
                        local[i] = RuleRig.mul(rest, RuleRig.fromRotvec(capped));
                    }
                }
                pose.put(joint, RuleRig.mul(parent, local));
                clip.bones.put(joint, new Channel(times, MotionRulesStageMath.round3(angles(local,
                    sk.get(joint).restEuler())), false));
            }
        }
        return clip;
    }

    /** pack_balanced.soften: each arm channel eased toward a neutral within limits, scaled by amount (3 decimals). */
    private static void soften(Clip clip, double amount) {
        for (var side : new Object[][] {{"Left", -1}, {"Right", 1}}) {
            int sgn = (Integer)side[1];
            for (var part : new Object[][] {{"Arm", new double[] {-10, 0, sgn * 7}, new double[] {38, 21, 25}},
                {"ForeArm", new double[] {-32, 0, 0}, new double[] {28, 10, 10}},
                {"Hand", new double[] {0, 0, 0}, new double[] {24, 28, 18}}}) {
                var channel = clip.bones.get(side[0] + (String)part[0]);
                var base = (double[])part[1];
                var cap = (double[])part[2];
                for (var v : channel.values) {
                    for (var c = 0; c < 3; c++) {
                        v[c] = RuleRig.round(base[c] + cap[c] * StrictMath.tanh((v[c] - base[c]) / cap[c]) * amount, 3);
                    }
                }
            }
        }
    }

    /** pack_balanced.supports: the helper bones between the trunk and each arm part, at rest. */
    private static void supports(Map<String, RuleRig.Joint> sk, Clip clip) {
        for (var side : new String[] {"Left", "Right"}) {
            for (var link : new String[][] {{"Arm", "UpBody"}, {"ForeArm", side + "Arm"}, {"Hand", side + "ForeArm"}}) {
                for (var j = sk.get(side + link[0]).parent(); sk.containsKey(j) && !j.equals(link[1]);
                    j = sk.get(j).parent()) {
                    clip.bones.putIfAbsent(j, Channel.zero());
                }
            }
        }
    }

    /**
     * air_gaze (setBack false) / pack_original.gaze (setBack true): AllHead and Head turned back by 0.68 and all of the
     * UpBody's bend, less a small tanh share of it.
     */
    private static void gaze(Map<String, RuleRig.Joint> sk, Clip clip, boolean pack) {
        var upBody = clip.bones.get("UpBody");
        var n = upBody.values.size();
        var pose = new HashMap<String, double[][]>();
        var base = Map.<String, double[][]>of();
        var joint = sk.get("UpBody");
        pose.put("UpBody", RuleRig.mul(world(joint.parent(), sk, pose), MotionRulesStageMath.locals(joint.restEuler(),
            upBody.values)));
        var bend = RuleRig.mul(pose.get("UpBody"), one(RuleRig.inv(world("UpBody", sk, base)[0])));
        var limits = new double[] {22 * DEGREES, 23 * DEGREES, 14 * DEGREES};
        var amounts = new double[] {2.5 * DEGREES, 4 * DEGREES, 1 * DEGREES};
        var gaze = new double[n][];
        for (var i = 0; i < n; i++) {
            var rv = RuleRig.rotvec(bend[i]);
            gaze[i] = RuleRig.fromRotvec(new double[] {StrictMath.tanh(rv[0] / limits[0]) * amounts[0],
                StrictMath.tanh(rv[1] / limits[1]) * amounts[1], StrictMath.tanh(rv[2] / limits[2]) * amounts[2]});
        }
        var back = RuleRig.mul(gaze, RuleRig.inv(bend));
        for (var part : new Object[][] {{"AllHead", .68}, {"Head", 1.}}) {
            var j = (String)part[0];
            var share = MotionRulesStageMath.share(back, (Double)part[1]);
            var desired = mul(share, bend, world(j, sk, base));
            var parent = world(sk.get(j).parent(), sk, pose);
            var local = RuleRig.mul(RuleRig.inv(parent), desired);
            pose.put(j, pack ? desired : RuleRig.mul(parent, local));
            clip.bones.put(j, new Channel(upBody.times, MotionRulesStageMath.round3(angles(local,
                sk.get(j).restEuler())), false));
        }
    }

    /** pack_balanced's held-item airborne torso (centered UpBody, the resource's) with air_gaze's head. */
    private static Clip held(Map<String, RuleRig.Joint> sk, double[][] upBody, double length) {
        var clip = new Clip(length);
        var values = new ArrayList<double[]>();
        for (var v : upBody) {
            values.add(v.clone());
        }
        clip.bones.put("UpBody", new Channel(keys(length, upBody.length), values, false));
        gaze(sk, clip, false);
        return clip;
    }

    /** pack_balanced's airborne arms: tracks under the chest, softened, helpers at rest, the held torso, air_gaze. */
    private static Clip airArms(Map<String, RuleRig.Joint> sk, Data data, Clip held, Channel chest, int[] ix,
        double amount) {
        var clip = tracks(sk, data, held.length, chest, ix);
        soften(clip, amount);
        supports(sk, clip);
        var upBody = held.bones.get("UpBody");
        var values = new ArrayList<double[]>();
        for (var v : upBody.values) {
            values.add(v.clone());
        }
        clip.bones.put("UpBody", new Channel(upBody.times, values, false));
        gaze(sk, clip, false);
        return clip;
    }

    // ---- the plain jump: pack_original, jump_shoulder, correct_elbow_pole, jump_follow ----------------------------------

    /**
     * jump_shoulder_settings.json: chest share, clavicle swing share, clavicle limit (degrees), upper arm twist
     * retention; the overrides per model, keyed by the model file's name (the scripts keyed them by the model's folder:
     * OTs14皮肤_改 ships GirlsFrontline OTs14SSR0101.pmx).
     */
    private static final double[] SHOULDER = {.40, .18, 20.0, .20};
    private static final Map<String, double[]> SHOULDER_OVERRIDES = Map.of("GirlsFrontline OTs14SSR0101",
        new double[] {.40, .40, 20.0, 1.0});

    private static void plain(Map<String, RuleRig.Joint> sk, String model, Data data, Map<String, Clip> clips) {
        var body = legs(sk, data, "plain");
        var times = keys(1.4, 85);
        var up = new ArrayList<double[]>();
        for (var v : data.plainUp()) {
            up.add(v.clone());
        }
        body.bones.put("UpBody", new Channel(times, up, false));
        body.bones.put("AllHead", null);
        body.bones.put("Head", null);
        feet(sk, data, body);
        gaze(sk, body, true);
        var arms = tracks(sk, data, 1.4, body.bones.get("UpBody"), range(0, 85, 1));
        supports(sk, arms);
        shoulder(sk, body, arms, SHOULDER_OVERRIDES.getOrDefault(model, SHOULDER));
        elbowPole(sk, body, arms, data);
        follow(sk, body, arms, data);
        clips.put("stage:plain_jump_body", body);
        clips.put("stage:plain_jump_arms", arms);
    }

    private static List<String> chainTo(Map<String, RuleRig.Joint> sk, String end) {
        var chain = new ArrayList<String>();
        for (var j = end; sk.containsKey(j); j = sk.get(j).parent()) {
            chain.add(0, j);
        }
        return chain;
    }

    /** jump_shoulder.support: the UpBody lean shared with the chest, the collarbones taking a share of the arm swing. */
    private static void shoulder(Map<String, RuleRig.Joint> sk, Clip body, Clip arms, double[] cfg) {
        double chestShare = cfg[0];
        double swingShare = cfg[1];
        double limit = cfg[2] * DEGREES;
        double twistRetention = cfg[3];
        var ts = body.bones.get("UpBody").times;
        var time = body.bones.get("UpBody").keyTimes();
        var n = time.length;
        var neutral = Map.<String, double[][]>of();
        var old = new HashMap<String, double[][]>();
        var desired = new HashMap<String, double[][]>();
        var chains = new HashMap<String, List<String>>();
        for (var end : new String[] {"Head", "LeftHand", "RightHand"}) {
            var chain = chainTo(sk, end);
            for (var j : chain) {
                var channel = arms.bones.containsKey(j) ? arms.bones.get(j) : body.bones.get(j);
                var v = channel == null ? repeat(new double[] {0, 0, 0}, 1) : channel.at(time);
                var turn = new double[v.length][];
                for (var i = 0; i < v.length; i++) {
                    turn[i] = local(sk.get(j).restEuler(), v[i]);
                }
                old.put(j, RuleRig.mul(world(sk.get(j).parent(), sk, old), turn));
            }
            chains.put(end, chain);
        }
        var chest = new ArrayList<String>();
        for (var j : chains.get("Head")) {
            if ((j.contains("Spine") || j.contains("上半身")) && chains.get("LeftHand").contains(j)
                && chains.get("RightHand").contains(j)) {
                chest.add(j);
            }
        }
        if (chest.isEmpty()) {
            chest.add("UpperBody");
        }
        var delta = RuleRig.mul(world("UpBody", sk, old), one(RuleRig.inv(world("UpBody", sk, neutral)[0])));
        record(sk, body, "UpBody", RuleRig.mul(MotionRulesStageMath.share(delta, 1 - chestShare),
            world("UpBody", sk, neutral)), desired, ts);
        for (var i = 0; i < chest.size(); i++) {
            var j = chest.get(i);
            arms.bones.remove(j);
            record(sk, body, j, RuleRig.mul(MotionRulesStageMath.share(delta,
                1 - chestShare + chestShare * (i + 1) / chest.size()), world(j, sk, neutral)), desired, ts);
        }
        for (var side : new String[] {"Left", "Right"}) {
            var u = side + "Arm";
            var m = side + "ForeArm";
            var h = side + "Hand";
            var clav = chains.get(h).stream().filter(j -> j.endsWith("Clavicle") || j.equals("左肩")
                || j.equals("右肩")).findFirst().orElseThrow();
            var chestWorld = world(sk.get(clav).parent(), sk, desired);
            var rest = world(sk.get(clav).parent(), sk, neutral)[0];
            var carrier = RuleRig.mul(chestWorld, one(RuleRig.inv(rest)));
            var movement = mul(RuleRig.inv(carrier), world(u, sk, old), one(RuleRig.inv(world(u, sk, neutral)[0])));
            var d = RuleRig.apply(world(u, sk, neutral)[0], effective(sk, u, m));
            var swing = new double[n][];
            var shift = new double[n][];
            for (var i = 0; i < n; i++) {
                swing[i] = between(d, RuleRig.apply(movement[i], d));
                var rv = RuleRig.rotvec(swing[i]);
                var size = norm(rv);
                shift[i] = RuleRig.fromRotvec(times(rv, limit * StrictMath.tanh(swingShare * size / limit)
                    / Math.max(size, 1e-10)));
            }
            record(sk, arms, clav, mul(carrier, shift, world(clav, sk, neutral)), desired, ts);
            var twist = RuleRig.mul(RuleRig.inv(swing), movement);
            var axis = unit(d);
            double[][] relaxed;
            if (twistRetention == 1) {
                relaxed = movement;
            } else {
                var phase = new double[n][1];
                for (var i = 0; i < n; i++) {
                    phase[i][0] = dot(RuleRig.rotvec(twist[i]), axis);
                }
                phase = RuleRig.unwrap(phase);
                relaxed = new double[n][];
                for (var i = 0; i < n; i++) {
                    relaxed[i] = RuleRig.mul(swing[i], RuleRig.fromRotvec(times(axis, twistRetention * phase[i][0])));
                }
            }
            record(sk, arms, u, mul(carrier, relaxed, world(u, sk, neutral)), desired, ts);
            for (var j : new String[] {m, h}) {
                record(sk, arms, j, world(j, sk, old), desired, ts);
            }
        }
        for (var j : new String[] {"AllHead", "Head"}) {
            record(sk, body, j, world(j, sk, old), desired, ts);
        }
    }

    private static void record(Map<String, RuleRig.Joint> sk, Clip clip, String j, double[][] rotation,
        Map<String, double[][]> desired, List<String> ts) {
        var parent = world(sk.get(j).parent(), sk, desired);
        desired.put(j, rotation);
        var values = new ArrayList<double[]>();
        for (var row : angles(RuleRig.mul(RuleRig.inv(parent), rotation), sk.get(j).restEuler())) {
            values.add(new double[] {RuleRig.round(row[0], 4), RuleRig.round(row[1], 4), RuleRig.round(row[2], 4)});
        }
        clip.bones.put(j, new Channel(ts, values, false));
    }

    /** correct_elbow_pole: the right elbow turned about the shoulder-to-wrist line onto the source's elbow plane. */
    private static void elbowPole(Map<String, RuleRig.Joint> sk, Clip body, Clip arms, Data data) {
        var u = "RightArm";
        var m = "RightForeArm";
        var h = "RightHand";
        var ts = arms.bones.get(u).times;
        var pose = new HashMap<String, double[][]>();
        visit(sk, body, arms, h, pose);
        var s = point(sk, u, pose);
        var e = point(sk, m, pose);
        var w = point(sk, h, pose);
        var n = s.length;
        var ref = data.reference();
        var rs = new double[n][];
        var re = new double[n][];
        var rw = new double[n][];
        for (var i = 0; i < n; i++) {
            rs[i] = ref[i][0];
            re[i] = ref[i][1];
            rw[i] = ref[i][2];
        }
        var sourcePole = pole(rs, re, rw);
        var current = pole(s, e, w);
        var turn = new double[n][];
        var swing = new double[n][];
        for (var i = 0; i < n; i++) {
            var axis = normalize(minus(w[i], s[i]));
            var target = RuleRig.apply(between(normalize(minus(rw[i], rs[i])), axis), sourcePole[i]);
            var phase = StrictMath.atan2(dot(axis, cross(current[i], target)), dot(current[i], target));
            turn[i] = RuleRig.fromRotvec(times(axis, phase));
            var upper = minus(e[i], s[i]);
            swing[i] = between(upper, RuleRig.apply(turn[i], upper));
        }
        var next = new LinkedHashMap<String, double[][]>();
        next.put(u, RuleRig.mul(swing, world(u, sk, pose)));
        next.put(m, RuleRig.mul(turn, world(m, sk, pose)));
        next.put(h, world(h, sk, pose));
        for (var entry : next.entrySet()) {
            var j = entry.getKey();
            pose.clear();
            visit(sk, body, arms, sk.get(j).parent(), pose);
            var loc = RuleRig.mul(RuleRig.inv(world(sk.get(j).parent(), sk, pose)), entry.getValue());
            var values = new ArrayList<double[]>();
            for (var row : angles(loc, sk.get(j).restEuler())) {
                values.add(new double[] {RuleRig.round(row[0], 4), RuleRig.round(row[1], 4), RuleRig.round(row[2], 4)});
            }
            arms.bones.put(j, new Channel(ts, values, false));
        }
    }

    /** correct_elbow_pole's visit: a bone and its ancestors posed by their keys in order (the arms clip first). */
    private static void visit(Map<String, RuleRig.Joint> sk, Clip body, Clip arms, String j,
        Map<String, double[][]> pose) {
        if (!sk.containsKey(j) || pose.containsKey(j)) {
            return;
        }
        var parent = sk.get(j).parent();
        visit(sk, body, arms, parent, pose);
        var channel = arms.bones.containsKey(j) ? arms.bones.get(j) : body.bones.get(j);
        var rows = channel == null ? new double[][] {{0, 0, 0}} : channel.rows();
        var turn = new double[rows.length][];
        for (var i = 0; i < rows.length; i++) {
            turn[i] = local(sk.get(j).restEuler(), rows[i]);
        }
        pose.put(j, RuleRig.mul(world(parent, sk, pose), turn));
    }

    /** correct_elbow_pole's point: a bone's pivot carried through the posed chain. */
    private static double[][] point(Map<String, RuleRig.Joint> sk, String j, Map<String, double[][]> pose) {
        double[][] v = {sk.get(j).pivot()};
        for (var par = sk.get(j).parent(); sk.containsKey(par); par = sk.get(par).parent()) {
            var joint = sk.get(par);
            var local = RuleRig.mul(RuleRig.inv(world(joint.parent(), sk, pose)), world(par, sk, pose));
            var n = Math.max(v.length, local.length);
            var moved = new double[n][];
            for (var i = 0; i < n; i++) {
                moved[i] = plus(joint.pivot(), RuleRig.apply(local[local.length == 1 ? 0 : i],
                    minus(v[v.length == 1 ? 0 : i], joint.pivot())));
            }
            v = moved;
        }
        return v;
    }

    private static double[] normalize(double[] v) {
        var n = norm(v);
        return new double[] {v[0] / n, v[1] / n, v[2] / n};
    }

    /** reference_elbow.getpole: the elbow's offset from the shoulder-to-wrist line, normalized. */
    private static double[][] pole(double[][] s, double[][] e, double[][] h) {
        var result = new double[s.length][];
        for (var i = 0; i < s.length; i++) {
            var n = normalize(minus(h[i], s[i]));
            var el = minus(e[i], s[i]);
            var along = el[0] * n[0] + el[1] * n[1] + el[2] * n[2];
            result[i] = normalize(minus(el, times(n, along)));
        }
        return result;
    }

    /** jump_follow: the torso follows the arms' forward reach, keys between frames on the shortest path. */
    private static void follow(Map<String, RuleRig.Joint> sk, Clip body, Clip arms, Data data) {
        var ts = arms.bones.get("RightHand").times;
        var times = arms.bones.get("RightHand").keyTimes();
        var old = new HashMap<String, double[][]>();
        var fresh = new HashMap<String, double[][]>();
        for (var j : new String[] {"RightHand", "LeftHand", "Head"}) {
            visit(sk, body, arms, j, old);
        }
        var head = chainTo(sk, "Head");
        var right = chainTo(sk, "RightHand");
        var torso = new ArrayList<String>();
        for (var j : head) {
            if (body.bones.containsKey(j) && !j.equals("Head") && !j.equals("AllHead") && right.contains(j)) {
                torso.add(j);
            }
        }
        var rot = followTurn(data);
        var rv = new double[rot.length][];
        for (var i = 0; i < rot.length; i++) {
            rv[i] = RuleRig.rotvec(rot[i]);
        }
        for (var i = 0; i < torso.size(); i++) {
            var j = torso.get(i);
            var share = new double[rot.length][];
            for (var k = 0; k < rot.length; k++) {
                share[k] = RuleRig.fromRotvec(new double[] {rv[k][0] * (i + 1) / torso.size(),
                    rv[k][1] * (i + 1) / torso.size(), rv[k][2] * (i + 1) / torso.size()});
            }
            write(sk, arms, j, RuleRig.mul(share, world(j, sk, old)), fresh, times);
        }
        for (var j : new String[] {"AllHead", "Head"}) {
            write(sk, arms, j, world(j, sk, old), fresh, times);
        }
        for (var side : new String[] {"Left", "Right"}) {
            for (var j : chainTo(sk, side + "Hand")) {
                if (torso.contains(j) || !arms.bones.containsKey(j) || fresh.containsKey(j)) {
                    continue;
                }
                var w = RuleRig.mul(rot, world(j, sk, old));
                if (j.startsWith(side) && (j.endsWith("Arm") || j.endsWith("Hand"))) {
                    w = limitPath(w, j.endsWith("Hand") ? 18 : 16);
                }
                write(sk, arms, j, w, fresh, times);
            }
        }
    }

    /** jump_follow.follow: a turn about up by -8 degrees times the source's smoothed wrist reach (forward-back). */
    private static double[][] followTurn(Data data) {
        var ref = data.reference();
        var n = ref.length;
        var reach = new double[n];
        var most = 0.0;
        for (var i = 0; i < n; i++) {
            reach[i] = ref[i][2][2] - ref[i][0][2];
            most = Math.max(most, Math.abs(reach[i]));
        }
        var scaled = new double[n];
        for (var i = 0; i < n; i++) {
            scaled[i] = reach[i] / most;
        }
        var smooth = MotionRulesStageFix.gaussian(scaled, 2.0, false);
        var result = new double[n][];
        for (var i = 0; i < n; i++) {
            var angle = -8 * smooth[i] * DEGREES;
            result[i] = new double[] {0, StrictMath.sin(angle / 2.0), 0, StrictMath.cos(angle / 2.0)};
        }
        return result;
    }

    /** jump_follow.write: the local turn under the new parent, with keys between frames (Slerp), "%.8f" times. */
    private static void write(Map<String, RuleRig.Joint> sk, Clip arms, String j, double[][] w,
        Map<String, double[][]> fresh, double[] times) {
        var parent = world(sk.get(j).parent(), sk, fresh);
        var l = RuleRig.mul(RuleRig.inv(parent), w);
        fresh.put(j, w);
        var n = times.length;
        var sub = new double[2 * n - 1];
        for (var i = 0; i < n; i++) {
            sub[2 * i] = times[i];
            if (i + 1 < n) {
                sub[2 * i + 1] = (times[i + 1] + times[i]) / 2;
            }
        }
        java.util.Arrays.sort(sub);
        var values = continuous(slerp(times, l, sub), sk.get(j).restEuler());
        var keys = new ArrayList<String>();
        var rows = new ArrayList<double[]>();
        for (var i = 0; i < sub.length; i++) {
            keys.add(MotionRules.fixed(sub[i], 8));
            rows.add(new double[] {RuleRig.round(values[i][0], 5), RuleRig.round(values[i][1], 5),
                RuleRig.round(values[i][2], 5)});
        }
        arms.bones.put(j, new Channel(keys, rows, false));
    }

    /** scipy Slerp(times, rotations)(at). */
    static double[][] slerp(double[] times, double[][] rotations, double[] at) {
        var rotvecs = new double[times.length - 1][];
        for (var i = 0; i + 1 < times.length; i++) {
            rotvecs[i] = RuleRig.rotvec(RuleRig.mul(RuleRig.inv(rotations[i]), rotations[i + 1]));
        }
        var result = new double[at.length][];
        for (var k = 0; k < at.length; k++) {
            var t = at[k];
            var ind = 0;
            while (ind < times.length && times[ind] < t) {
                ind++;
            }
            ind -= 1;
            if (t == times[0]) {
                ind = 0;
            }
            var alpha = (t - times[ind]) / (times[ind + 1] - times[ind]);
            result[k] = RuleRig.mul(rotations[ind], RuleRig.fromRotvec(times(rotvecs[ind], alpha)));
        }
        return result;
    }

    /** jump_follow.continuous: Euler angles on the branch nearest the previous key (degrees from the rest). */
    private static double[][] continuous(double[][] local, double[] restEuler) {
        var out = new double[local.length][];
        out[0] = RuleRig.toEuler(local[0]);
        for (var i = 1; i < local.length; i++) {
            var v = RuleRig.toEuler(local[i]);
            var options = new double[][] {v, {v[0] + Math.PI, Math.PI - v[1], v[2] + Math.PI}};
            double[] best = null;
            var bestDistance = Double.POSITIVE_INFINITY;
            for (var option : options) {
                var o = new double[3];
                for (var c = 0; c < 3; c++) {
                    o[c] = option[c] + 2 * Math.PI * Math.rint((out[i - 1][c] - option[c]) / (2 * Math.PI));
                }
                var distance = norm(minus(o, out[i - 1]));
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = o;
                }
            }
            out[i] = best;
        }
        var result = new double[local.length][];
        for (var i = 0; i < local.length; i++) {
            result[i] = new double[3];
            for (var c = 0; c < 3; c++) {
                result[i][c] = (out[i][c] - restEuler[c]) * MotionRulesStageMath.RADIANS * SIGN[c];
            }
        }
        return result;
    }

    /** jump_follow.limit_path: the turn rate-limited both ways in time, averaged, limited again (degrees per key). */
    private static double[][] limitPath(double[][] rot, double limit) {
        var most = 0.0;
        for (var i = 0; i + 1 < rot.length; i++) {
            most = Math.max(most, MotionRulesStageMath.magnitude(RuleRig.mul(RuleRig.inv(rot[i]), rot[i + 1]))
                * MotionRulesStageMath.RADIANS);
        }
        if (most < limit) {
            return rot;
        }
        var a = traverse(rot, limit);
        var reversed = new double[rot.length][];
        for (var i = 0; i < rot.length; i++) {
            reversed[i] = rot[rot.length - 1 - i];
        }
        var b = traverse(reversed, limit);
        var blend = new double[rot.length][];
        for (var i = 0; i < rot.length; i++) {
            var other = b[rot.length - 1 - i];
            blend[i] = RuleRig.mul(a[i], RuleRig.fromRotvec(times(RuleRig.rotvec(RuleRig.mul(RuleRig.inv(a[i]), other)),
                .5)));
        }
        return traverse(blend, limit);
    }

    private static double[][] traverse(double[][] seq, double limit) {
        var out = new double[seq.length][];
        out[0] = seq[0];
        for (var i = 1; i < seq.length; i++) {
            var d = RuleRig.rotvec(RuleRig.mul(RuleRig.inv(out[i - 1]), seq[i]));
            var scale = Math.min(1, limit * DEGREES / Math.max(1e-12, norm(d)));
            out[i] = RuleRig.mul(out[i - 1], RuleRig.fromRotvec(times(d, scale)));
        }
        return out;
    }
}
