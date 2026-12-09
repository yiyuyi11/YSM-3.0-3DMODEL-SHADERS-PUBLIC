package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * The hands of the jog, the backward jog and the sprint (walk, walk_back, run) on a loose wrist, in the rule clips that
 * put the classic arms back on them ({@link MotionRules}, pose_patch classic_arms), and the starts and stops that show
 * those stances eased onto it at their joins (user: sprinting, the wrist kept reaching forward on the back swing).
 *
 * <p>
 * The classic arms turn each hand by Endfield's hand mount in the world ({@link EndfieldLocomotion#pose}); the sprint's
 * holds the hand pointing forward the whole cycle (its pitch within 89 to 101 degrees while the forearm swings through
 * 180), so the wrist bends up to 113 degrees against the forearm and the hand looks steadied in mid-air. Here each hand
 * keeps the mean of its roll about the forearm (the palm faces as it did on average) and hangs straight from the wrist,
 * swinging loose about it: a damped spring, the hand's centre of mass {@link #HAND_REACH} of the forearm out, flexing at
 * {@link #FLEX_HZ} and deviating, stiffer, at {@link #DEVIATE_HZ}, critically damped, driven by the palm's swing in the
 * loop's periodic steady state (Fourier, its first {@link #HARMONICS} harmonics). It trails behind at the back of the
 * swing and leads at the front, a frame or two after the forearm, within the wrist's range (HumanMegaArms' limits).
 *
 * <p>
 * Only the free branch of the hand channels changes (held items keep HeldItems' grip); arms, forearms, clavicles and
 * every other channel stay. A start or stop whose first or last key shows one of these stances (its arm keys within
 * {@link #JOIN_MATCH} degrees there) takes its own hand from or into the loose one over {@link #BLEND} seconds.
 */
final class MotionRulesLooseWrist {
    /** The stances whose hands swing loose. */
    private static final List<String> STANCES = List.of("walk", "walk_back", "run");
    private static final String[] SIDES = {"Left", "Right"};
    private static final String[] ARMS = {"LeftArm", "LeftForeArm", "RightArm", "RightForeArm"};
    /** The hand's centre of mass from the wrist, as a share of the forearm's length. */
    private static final float HAND_REACH = 0.35f;
    /** Natural frequencies (Hz) of the loose hand's flexion and of its stiffer deviation, and their damping ratio. */
    private static final double FLEX_HZ = 5;
    private static final double DEVIATE_HZ = 10;
    private static final double DAMPING = 1;
    /** Harmonics of the loop that drive the hand. */
    private static final int HARMONICS = 4;
    /** The wrist's range (HumanMegaArms' limits), degrees. */
    private static final float FLEX = 80f;
    private static final float EXTEND = 70f;
    private static final float DEVIATE = 35f;
    /** Seconds over which a start or stop takes its own hand from or into a stance's loose one. */
    private static final float BLEND = 0.25f;
    /** Largest turn (degrees) of an arm key from the stance's at which a start or stop counts as showing it. */
    private static final float JOIN_MATCH = 2f;
    /** Samples over a stance's loop when finding where a start or stop shows it. */
    private static final int JOIN_SAMPLES = 480;
    /** A held-item choice's free value, last in HeldItems' choice: "condition ? (held) : (free)". */
    private static final Pattern FREE = Pattern.compile("^(.*: \\()(-?[0-9]+(?:\\.[0-9]+)?)(\\))$", Pattern.DOTALL);

    private MotionRulesLooseWrist() {}

    /**
     * Loosens the stances' hands, and those of the starts and stops at their joins, in the rule clips (in place);
     * generated: the import's generated set. Returns per changed rule clip the canonical hash of its form before (the
     * one the shipped overlays carry, which then gives way: {@link ImportMotionDefaults#withoutSuperseded}).
     */
    static Map<String, Set<String>> repair(JsonObject rules, JsonObject generated,
        Map<String, TaczRetarget.Bone> skeleton) {
        var before = new LinkedHashMap<String, Set<String>>();
        for (var side : SIDES) {
            for (var part : new String[] {"Arm", "ForeArm", "Hand", "HandLocator"}) {
                if (!skeleton.containsKey(side + part)) {
                    return before;
                }
            }
        }
        var target = new EndfieldLocomotion.Target(skeleton);
        // The bones that place the hands: both hand locators and everything above them.
        var chain = new java.util.HashSet<String>();
        for (var side : SIDES) {
            for (String bone = side + "HandLocator"; bone != null; bone = target.bone(bone).parent()) {
                chain.add(bone);
            }
        }
        var loose = new LinkedHashMap<String, Loose>();
        for (var name : STANCES) {
            var played = played(rules, generated, name, chain);
            if (played == null) {
                continue;
            }
            var hash = ImportMotionDefaults.canonicalHash(rules.get(name));
            var made = Loose.of(target, played, rules.getAsJsonObject(name));
            if (made != null) {
                loose.put(name, made);
                before.put(name, Set.of(hash));
            }
        }
        if (loose.isEmpty()) {
            return before;
        }
        for (var name : new ArrayList<>(rules.keySet())) {
            if (!name.startsWith(LocoTransitions.PREFIX)) {
                continue;
            }
            var played = played(rules, generated, name, chain);
            if (played == null) {
                continue;
            }
            var hash = ImportMotionDefaults.canonicalHash(rules.get(name));
            if (blend(target, played, rules.getAsJsonObject(name), loose)) {
                before.put(name, Set.of(hash));
            }
        }
        return before;
    }

    /**
     * A merge rule clip keying both hands, as it plays where it places the hands (the chain's bones): the generated
     * clip's channels with the rule clip's in place, every Molang value at its neutral number (empty hands); null
     * otherwise, or where a value there is no Molang NeutralMolang reads.
     */
    @Nullable
    private static JsonObject played(JsonObject rules, JsonObject generated, String name, Set<String> chain) {
        if (!(rules.get(name) instanceof JsonObject rule) || !(generated.get(name) instanceof JsonObject clip)
            || rule.has(AnimationOverlay.MODE_KEY) || !(rule.get("bones") instanceof JsonObject ruleBones)
            || !(clip.get("bones") instanceof JsonObject clipBones)) {
            return null;
        }
        for (var side : SIDES) {
            if (!(ruleBones.get(side + "Hand") instanceof JsonObject hand)
                || !(hand.get("rotation") instanceof JsonObject)) {
                return null;
            }
        }
        var bones = new JsonObject();
        for (var source : new JsonObject[] {clipBones, ruleBones}) {
            for (var entry : source.entrySet()) {
                if (!chain.contains(entry.getKey()) || !entry.getValue().isJsonObject()) {
                    continue;
                }
                var channels = bones.get(entry.getKey()) instanceof JsonObject own ? own : new JsonObject();
                for (var channel : entry.getValue().getAsJsonObject().entrySet()) {
                    channels.add(channel.getKey(), channel.getValue().deepCopy());
                }
                bones.add(entry.getKey(), channels);
            }
        }
        var played = new JsonObject();
        played.addProperty("animation_length", HumanMegaArms.length(clip));
        played.add("bones", bones);
        try {
            return HumanMegaArms.neutral(played);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    /** A stance's loose hands: its pose as played, its loop, per side the hand keys' times and local rotations. */
    private record Loose(HeldItems.Pose pose, float seconds, float[] times, Quaternionf[][] hands) {
        /** The loose hand's local rotation (rest included) at a time of the loop, between keys. */
        Quaternionf at(int side, float time) {
            var t = time - (float)Math.floor(time / seconds) * seconds;
            var n = times.length;
            for (var k = 0; k < n; k++) {
                var next = k + 1 < n ? times[k + 1] : seconds;
                if (t <= next + 1e-6f) {
                    var share = (t - times[k]) / Math.max(next - times[k], 1e-6f);
                    return new Quaternionf(hands[side][k]).slerp(hands[side][(k + 1) % n],
                        Math.min(Math.max(share, 0f), 1f));
                }
            }
            return new Quaternionf(hands[side][0]);
        }

        /**
         * The loose hands of a stance as played (one loop, the hand keys evenly spaced, the last closing it), written
         * into the rule clip's hand channels; null (the clip unchanged) where the keys are not even or not numbers.
         */
        @Nullable
        static Loose of(EndfieldLocomotion.Target target, JsonObject played, JsonObject rule) {
            var seconds = HumanMegaArms.length(played);
            if (seconds <= 0f) {
                return null;
            }
            var pose = new HeldItems.Pose(played);
            var ruleBones = rule.getAsJsonObject("bones");
            float[] times = null;
            var hands = new Quaternionf[2][];
            var written = new JsonObject[2];
            for (var s = 0; s < 2; s++) {
                var hand = SIDES[s] + "Hand";
                var channel = ruleBones.getAsJsonObject(hand).getAsJsonObject("rotation");
                var keyTimes = loopTimes(channel, seconds);
                if (keyTimes == null || times != null && !java.util.Arrays.equals(keyTimes, times)) {
                    return null;
                }
                times = keyTimes;
                hands[s] = swing(target, pose, SIDES[s], times, seconds);
                written[s] = rewrite(channel, target.bone(hand).rest(), pose.keys(times[0]).get(hand), times,
                    hands[s], true, seconds);
                if (written[s] == null) {
                    return null;
                }
            }
            for (var s = 0; s < 2; s++) {
                ruleBones.getAsJsonObject(SIDES[s] + "Hand").add("rotation", written[s]);
            }
            return new Loose(pose, seconds, times, hands);
        }
    }

    /**
     * Key times of a loop's channel before its closing key, when they fall evenly over the loop (Fourier needs that) and
     * the last key closes it; null otherwise.
     */
    private static float @Nullable [] loopTimes(JsonObject channel, float seconds) {
        var all = new ArrayList<Float>();
        for (var key : channel.keySet()) {
            try {
                all.add(Float.parseFloat(key));
            } catch (NumberFormatException notTime) {
                return null;
            }
        }
        all.sort(null);
        if (all.size() < 5 || Math.abs(all.get(all.size() - 1) - seconds) > 2e-3f) {
            return null;
        }
        var n = all.size() - 1;
        var times = new float[n];
        for (var k = 0; k < n; k++) {
            times[k] = all.get(k);
            if (Math.abs(times[k] - seconds * k / n) > 2e-3f) {
                return null;
            }
        }
        return times;
    }

    /** The loose hand of one side at the loop's key times: local rotations, rest included. */
    private static Quaternionf[] swing(EndfieldLocomotion.Target target, HeldItems.Pose pose, String side, float[] times,
        float seconds) {
        var left = side.equals("Left");
        var hand = side + "Hand";
        var fore = side + "ForeArm";
        var locator = side + "HandLocator";
        var n = times.length;
        var rest = target.rest(hand);
        var reach = HAND_REACH * target.pivot(fore).distance(target.pivot(hand));
        var axes = new Vector3f[n];
        var rolls = new float[n];
        var posed = new ArrayList<Map<String, Matrix3f>>();
        var roots = new Vector3f[n];
        var sin = 0.0;
        var cos = 0.0;
        for (var k = 0; k < n; k++) {
            var locals = new java.util.HashMap<String, Matrix3f>();
            pose.keys(times[k]).forEach((bone, key) -> {
                if (target.bones.containsKey(bone)) {
                    locals.put(bone, HeldItems.Frame.local(target.bone(bone).rest(), key));
                }
            });
            roots[k] = pose.rootOffset(times[k]);
            var parent = target.parentRotation(hand, locals);
            var elbow = point(target, fore, locals, roots[k]);
            var wrist = point(target, hand, locals, roots[k]);
            // The forearm's axis in the hand's parent frame, and the hand's roll about it (relative to rest).
            axes[k] = new Vector3f(wrist).sub(elbow).mul(new Matrix3f(parent).transpose()).normalize();
            var relative = HumanMegaArms.quat(new Matrix3f(locals.getOrDefault(hand, rest)).mul(
                new Matrix3f(rest).transpose()));
            rolls[k] = HumanMegaArms.twist(relative, axes[k]);
            sin += Math.sin(rolls[k]);
            cos += Math.cos(rolls[k]);
            posed.add(locals);
        }
        var roll = (float)Math.atan2(sin, cos);
        // The straight hand with the mean roll: where its centre of mass would be, and the wrist's axes in the world.
        var centres = new double[3][n];
        var directions = new Vector3f[n];
        var flexAxes = new Vector3f[n];
        var deviateAxes = new Vector3f[n];
        var forwards = new Vector3f[n];
        var sideways = new Vector3f[n];
        var bases = new Quaternionf[n];
        for (var k = 0; k < n; k++) {
            var locals = posed.get(k);
            bases[k] = new Quaternionf().fromAxisAngleRad(axes[k].x, axes[k].y, axes[k].z, roll);
            locals.put(hand, new Matrix3f().set(bases[k]).mul(rest));
            var wrist = point(target, hand, locals, roots[k]);
            var palm = point(target, locator, locals, roots[k]);
            directions[k] = new Vector3f(palm).sub(wrist).normalize();
            centres[0][k] = wrist.x + directions[k].x * reach;
            centres[1][k] = wrist.y + directions[k].y * reach;
            centres[2][k] = wrist.z + directions[k].z * reach;
            var parent = target.parentRotation(hand, locals);
            forwards[k] = new Vector3f(0, 0, 1).sub(new Vector3f(axes[k]).mul(axes[k].z)).normalize();
            sideways[k] = new Vector3f(axes[k]).cross(forwards[k]).normalize();
            flexAxes[k] = new Vector3f(forwards[k]).mul(parent);
            deviateAxes[k] = new Vector3f(sideways[k]).mul(parent);
        }
        var acceleration = new double[3][];
        for (var c = 0; c < 3; c++) {
            acceleration[c] = acceleration(centres[c], seconds);
        }
        // Angular drive of each wrist axis: the centre of mass pushed opposite to its acceleration.
        var flexDrive = new double[n];
        var deviateDrive = new double[n];
        for (var k = 0; k < n; k++) {
            var a = new Vector3f((float)acceleration[0][k], (float)acceleration[1][k], (float)acceleration[2][k]);
            flexDrive[k] = -a.dot(new Vector3f(flexAxes[k]).cross(directions[k])) / reach;
            deviateDrive[k] = -a.dot(new Vector3f(deviateAxes[k]).cross(directions[k])) / reach;
        }
        var flex = respond(flexDrive, seconds, FLEX_HZ);
        var deviate = respond(deviateDrive, seconds, DEVIATE_HZ);
        var result = new Quaternionf[n];
        for (var k = 0; k < n; k++) {
            // HumanMegaArms.wrist's signs: flexion toward the palm, the left palm facing +X and the right -X.
            var flexDegrees = (float)Math.toDegrees(flex[k]) * (left ? 1 : -1);
            var deviateDegrees = (float)Math.toDegrees(deviate[k]);
            flexDegrees = Math.max(-EXTEND, Math.min(FLEX, flexDegrees));
            deviateDegrees = Math.max(-DEVIATE, Math.min(DEVIATE, deviateDegrees));
            var vector = new Vector3f(forwards[k]).mul((float)Math.toRadians(flexDegrees) * (left ? 1 : -1))
                .add(new Vector3f(sideways[k]).mul((float)Math.toRadians(deviateDegrees)));
            var angle = vector.length();
            var swing = angle < 1e-9f ? new Quaternionf()
                : new Quaternionf().fromAxisAngleRad(vector.x / angle, vector.y / angle, vector.z / angle, angle);
            result[k] = HumanMegaArms.quat(new Matrix3f().set(swing.mul(bases[k])).mul(rest));
        }
        return result;
    }

    /** Posed position of a bone's pivot: its parents' locals (rest where not posed) and the Root offset. */
    private static Vector3f point(EndfieldLocomotion.Target target, String bone, Map<String, Matrix3f> locals,
        Vector3f root) {
        return target.parentTransform(bone, locals, root).transformPosition(target.pivot(bone));
    }

    /**
     * Second derivative of evenly spaced samples of one loop of seconds, through the loop's first HARMONICS harmonics
     * (fewer when the keys are too few for them).
     */
    private static double[] acceleration(double[] values, double seconds) {
        var n = values.length;
        var result = new double[n];
        for (var h = 1; h <= Math.min(HARMONICS, (n - 1) / 2); h++) {
            var omega = 2 * Math.PI * h / seconds;
            var re = 0.0;
            var im = 0.0;
            for (var k = 0; k < n; k++) {
                re += values[k] * Math.cos(2 * Math.PI * h * k / n);
                im -= values[k] * Math.sin(2 * Math.PI * h * k / n);
            }
            re *= 2.0 / n;
            im *= 2.0 / n;
            for (var k = 0; k < n; k++) {
                var phase = 2 * Math.PI * h * k / n;
                result[k] -= omega * omega * (re * Math.cos(phase) - im * Math.sin(phase));
            }
        }
        return result;
    }

    /**
     * Periodic steady state of x'' + 2 DAMPING w0 x' + w0^2 x = drive (w0 = 2 pi hz) over a loop of seconds, the drive
     * evenly sampled, through the loop's first HARMONICS harmonics.
     */
    private static double[] respond(double[] drive, double seconds, double hz) {
        var n = drive.length;
        var w0 = 2 * Math.PI * hz;
        var result = new double[n];
        for (var h = 1; h <= Math.min(HARMONICS, (n - 1) / 2); h++) {
            var omega = 2 * Math.PI * h / seconds;
            var re = 0.0;
            var im = 0.0;
            for (var k = 0; k < n; k++) {
                re += drive[k] * Math.cos(2 * Math.PI * h * k / n);
                im -= drive[k] * Math.sin(2 * Math.PI * h * k / n);
            }
            re *= 2.0 / n;
            im *= 2.0 / n;
            // Response 1 / (w0^2 - omega^2 + 2i zeta w0 omega).
            var dr = w0 * w0 - omega * omega;
            var di = 2 * DAMPING * w0 * omega;
            var norm = dr * dr + di * di;
            var gr = dr / norm;
            var gi = -di / norm;
            var xr = re * gr - im * gi;
            var xi = re * gi + im * gr;
            for (var k = 0; k < n; k++) {
                var phase = 2 * Math.PI * h * k / n;
                result[k] += xr * Math.cos(phase) - xi * Math.sin(phase);
            }
        }
        return result;
    }

    /**
     * A start or stop that shows a loosened stance at its first or last key: its hands taken from or into the loose ones
     * over BLEND seconds there, in the rule clip (in place). Whether it changed.
     */
    private static boolean blend(EndfieldLocomotion.Target target, JsonObject played, JsonObject rule,
        Map<String, Loose> loose) {
        var seconds = HumanMegaArms.length(played);
        if (seconds <= 0f) {
            return false;
        }
        var pose = new HeldItems.Pose(played);
        var start = join(target, pose.keys(0f), loose);
        var end = join(target, pose.keys(seconds), loose);
        if (start == null && end == null) {
            return false;
        }
        var ruleBones = rule.getAsJsonObject("bones");
        var written = new JsonObject[2];
        for (var s = 0; s < 2; s++) {
            var hand = SIDES[s] + "Hand";
            var channel = ruleBones.getAsJsonObject(hand).getAsJsonObject("rotation");
            var times = new float[channel.size()];
            var i = 0;
            for (var key : channel.keySet()) {
                times[i++] = Float.parseFloat(key);
            }
            java.util.Arrays.sort(times);
            var rest = target.bone(hand).rest();
            var hands = new Quaternionf[times.length];
            for (var k = 0; k < times.length; k++) {
                var key = pose.keys(times[k]).get(hand);
                var own = HumanMegaArms.quat(HeldItems.Frame.local(rest, key));
                if (start != null && times[k] < BLEND) {
                    own = start.loose.at(s, start.time + times[k]).slerp(own, HumanMegaArms.smoother(times[k] / BLEND));
                }
                if (end != null && seconds - times[k] < BLEND) {
                    var left = seconds - times[k];
                    own = end.loose.at(s, end.time - left).slerp(own, HumanMegaArms.smoother(left / BLEND));
                }
                hands[k] = own;
            }
            written[s] = rewrite(channel, rest, pose.keys(times[0]).get(hand), times, hands, false, seconds);
            if (written[s] == null) {
                return false;
            }
        }
        for (var s = 0; s < 2; s++) {
            ruleBones.getAsJsonObject(SIDES[s] + "Hand").add("rotation", written[s]);
        }
        return true;
    }

    /** Where a start or stop meets a loosened stance: that stance and its time there. */
    private record Join(Loose loose, float time) {
    }

    /** The loosened stance and time whose arm keys (both arms, both forearms) the keys show, within JOIN_MATCH. */
    @Nullable
    private static Join join(EndfieldLocomotion.Target target, Map<String, float[]> keys, Map<String, Loose> loose) {
        Join best = null;
        var bestTurn = JOIN_MATCH;
        for (var stance : loose.values()) {
            var step = stance.seconds / JOIN_SAMPLES;
            for (var i = 0; i < JOIN_SAMPLES; i++) {
                var turn = turn(target, keys, stance.pose.keys(i * step));
                if (turn < bestTurn) {
                    bestTurn = turn;
                    best = new Join(stance, i * step);
                }
            }
        }
        return best;
    }

    /** Largest turn (degrees) between the arm keys of two poses. */
    private static float turn(EndfieldLocomotion.Target target, Map<String, float[]> a, Map<String, float[]> b) {
        var largest = 0f;
        for (var bone : ARMS) {
            if (!a.containsKey(bone) || !b.containsKey(bone)) {
                return Float.MAX_VALUE;
            }
            var rest = target.bone(bone).rest();
            var qa = HumanMegaArms.quat(HeldItems.Frame.local(rest, a.get(bone)));
            var qb = HumanMegaArms.quat(HeldItems.Frame.local(rest, b.get(bone)));
            largest = Math.max(largest, (float)Math.toDegrees(2 * Math.acos(Math.min(1f, Math.abs(qa.dot(qb))))));
        }
        return largest;
    }

    /**
     * The channel with each key's free values turned to the local rotation given for its time (keys in time order, each
     * on the Euler branch nearest the key before, the first nearest seed: the channel's own first key, keyframe
     * degrees, so the clips it meets still meet it on one branch); a loop's closing key (at seconds, when loop) repeats
     * the first. Held-item choices keep their held values. Null where a value is neither a number nor such a choice.
     */
    @Nullable
    private static JsonObject rewrite(JsonObject channel, Vector3f rest, float[] seed, float[] times,
        Quaternionf[] locals, boolean loop, float seconds) {
        var keys = new ArrayList<>(channel.keySet());
        keys.sort((x, y) -> Float.compare(Float.parseFloat(x), Float.parseFloat(y)));
        var result = new JsonObject();
        var previous = new Vector3f(rest.x - (float)Math.toRadians(seed[0]), rest.y - (float)Math.toRadians(seed[1]),
            rest.z + (float)Math.toRadians(seed[2]));
        float[] first = null;
        for (var key : keys) {
            var time = Float.parseFloat(key);
            float[] degrees;
            if (loop && Math.abs(time - seconds) < 2e-3f && first != null) {
                degrees = first;
            } else {
                var k = 0;
                while (k + 1 < times.length && Math.abs(times[k] - time) > 1e-4f) {
                    k++;
                }
                var euler = EndfieldLocomotion.unwrap(new Matrix3f().set(locals[k]).getEulerAnglesZYX(new Vector3f()),
                    previous);
                previous = new Vector3f(euler);
                euler.sub(rest);
                degrees = new float[] {(float)-Math.toDegrees(euler.x), (float)-Math.toDegrees(euler.y),
                    (float)Math.toDegrees(euler.z)};
                first = first == null ? degrees : first;
            }
            var value = values(channel.get(key), degrees);
            if (value == null) {
                return null;
            }
            result.add(key, value);
        }
        return result;
    }

    /** A key's three values with their free numbers replaced; null where one is neither a number nor a choice. */
    @Nullable
    private static JsonArray values(JsonElement key, float[] degrees) {
        if (!(key instanceof JsonArray array) || array.size() != 3) {
            return null;
        }
        var result = new JsonArray();
        for (var c = 0; c < 3; c++) {
            var value = array.get(c);
            if (!(value instanceof JsonPrimitive primitive)) {
                return null;
            }
            var number = String.format(Locale.ROOT, "%.2f", Math.round(degrees[c] * 100f) / 100f + 0f);
            if (primitive.isNumber()) {
                result.add(Float.parseFloat(number));
            } else if (primitive.isString()) {
                var matcher = FREE.matcher(primitive.getAsString().trim());
                if (matcher.matches()) {
                    result.add(matcher.group(1) + number + matcher.group(3));
                } else {
                    try {
                        Float.parseFloat(primitive.getAsString().trim());
                    } catch (NumberFormatException molang) {
                        return null;
                    }
                    result.add(number);
                }
            } else {
                return null;
            }
        }
        return result;
    }
}
