package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * The hands on the gun in the lying and crawling gun clips the prone rules make ({@link MotionRules}: gun_ref's lying
 * arms, 0.32 of the reference's lying idle less its aim added to each arm joint's turn), repaired after them: those
 * per-joint changes took the left hand off the gun (lying 28-31 cm) and turned the gun in the relaxed right hand (24
 * degrees aside, 14 up).
 * <ul>
 * <li>tac:climbing:&lt;class&gt; (lying), both ends of every key's aim mix ({@code (relaxed)+((aim)-(relaxed))
 * *v.ads_mix}): relaxed, the right hand turns about the wrist so the gun lies along the aim end's barrel line,
 * {@value #LOWER} degrees lower; then the left arm (two-bone, the elbow kept on its side) and hand go to where the
 * generated clip (the HumanMega prone aim, solved onto the TACZ anchor) holds them in the gun's frame
 * (RightHandLocator) at the same phase.</li>
 * <li>tac:climb:&lt;class&gt; (crawling): the aim end only (the lying aim under the crawling body); the crawl itself
 * plants the left hand on the ground as the reference crawl does.</li>
 * </ul>
 * Poses as YSM's FK (bone pivots and rest turns of the skeleton, the keys' turns with x and y negated, positions with x
 * negated, Molang at the neutral state); other channels and clips stay. {@link #repair} returns, per clip it changed,
 * the canonical hashes of the forms the shipped overlays carry: the clip before, and the same with coherent's girdle
 * clamp, which the scripts gave every model but pelica (ImportMotionDefaults drops those copies so the repaired clip
 * shows).
 */
final class MotionRulesGunGrip {
    private static final String[] CLASSES = {"rifle", "pistol", "rpg"};
    /** How far below the aim line the gun lies while lying without aiming (degrees). */
    private static final double LOWER = 10;
    private static final String LEFT_ARM = "LeftArm";
    private static final String LEFT_FORE = "LeftForeArm";
    private static final String LEFT_HAND = "LeftHand";
    private static final String LEFT_PALM = "LeftHandLocator";
    private static final String RIGHT_HAND = "RightHand";
    private static final String GUN = "RightHandLocator";
    /** gun_ref's aim mix: relaxed and aim values. */
    private static final Pattern MIX =
        Pattern.compile("return \\(([^()]+)\\)\\+\\(\\(([^()]+)\\)-\\(([^()]+)\\)\\)\\*v\\.ads_mix;\\s*$");
    private static final String MIX_HEAD = "t.ads = ctrl.tac_is_aim ? 1 : 0; t.now = query.life_time; t.dt = "
        + "math.clamp(t.now-v.ads_last,0,0.2); v.ads_mix = v.ads_mix + math.clamp(t.ads-v.ads_mix,-t.dt*5,t.dt*5); "
        + "v.ads_last=t.now; return (";

    private MotionRulesGunGrip() {}

    /**
     * Repairs the rule clips in place (see the class); generated: the import's generated set. Returns, per lying or
     * crawling gun clip (tac:climbing:*, tac:climb:*) the repair changed or the girdle clamp would have, the canonical
     * hashes of the forms the shipped overlays carry of it: unrepaired, with and without coherent's girdle clamp (the
     * rules dropped the clamp, so its copies give way to today's clip too: fire, reload and draw included).
     */
    static Map<String, Set<String>> repair(JsonObject rules, JsonObject generated,
        Map<String, TaczRetarget.Bone> skeleton) {
        var before = new LinkedHashMap<String, Set<String>>();
        for (var bone : new String[] {LEFT_ARM, LEFT_FORE, LEFT_HAND, LEFT_PALM, RIGHT_HAND, GUN}) {
            if (!skeleton.containsKey(bone)) {
                return before;
            }
        }
        var rig = RuleRig.joints(skeleton);
        for (var name : new ArrayList<>(rules.keySet())) {
            if (!(name.startsWith("tac:climbing:") || name.startsWith("tac:climb:"))
                || !(rules.get(name) instanceof JsonObject clip) || !(generated.get(name) instanceof JsonObject source)) {
                continue;
            }
            var type = name.substring(name.lastIndexOf(':') + 1);
            var grip = generated.get("tac:climbing:" + type) instanceof JsonObject own ? own
                : generated.get("tac:climbing:rifle") instanceof JsonObject rifle ? rifle : null;
            var forms = new LinkedHashSet<String>();
            forms.add(ImportMotionDefaults.canonicalHash(clip));
            // The scripts' order: the clamp, then the wrap and spike fix MotionRules runs over every clip.
            var clamped = clip.deepCopy();
            MotionRules.girdle(clamped, source, grip, rig);
            forms.add(ImportMotionDefaults.canonicalHash(RuleKeyJumps.fix(clamped)));
            var lying = name.equals("tac:climbing:" + type);
            var repaired = grip != null && List.of(CLASSES).contains(type) && generated.has("tac:climbing:" + type)
                && (lying || name.equals("tac:climb:" + type)) && repairClip(clip, grip, skeleton, lying);
            if (repaired || forms.size() > 1) {
                before.put(name, forms);
            }
        }
        return before;
    }

    /** One clip's keys repaired; whether any changed. */
    private static boolean repairClip(JsonObject clip, JsonObject grip, Map<String, TaczRetarget.Bone> sk,
        boolean lying) {
        var bones = clip.getAsJsonObject("bones");
        if (bones == null) {
            return false;
        }
        var joints = lying ? List.of(LEFT_ARM, LEFT_FORE, LEFT_HAND, RIGHT_HAND) : List.of(LEFT_ARM, LEFT_FORE,
            LEFT_HAND);
        var times = new TreeMap<Double, String>();
        for (var joint : joints) {
            if (!(bones.get(joint) instanceof JsonObject channels)
                || !(channels.get("rotation") instanceof JsonObject keys)) {
                return false;
            }
            for (var key : keys.keySet()) {
                times.putIfAbsent(Double.parseDouble(key), key);
            }
        }
        var length = length(clip);
        var gripLength = length(grip);
        var changed = false;
        for (var entry : times.entrySet()) {
            double t = entry.getKey();
            var u = length > 0 ? Math.min(1, t / length) : 0;
            // Where the generated clip holds the left palm and hand in the gun's frame at this phase.
            var g = new Pose(sk, grip, u * gripLength, null);
            var gun = g.frame(GUN);
            var gripPalm = gun.inverse().point(g.point(LEFT_PALM));
            var gripHand = mul(transpose(gun.r), g.frame(LEFT_HAND).r);
            var ends = new HashMap<String, double[][]>();
            for (var end : lying ? new int[] {0, 1} : new int[] {1}) {
                var pose = new Pose(sk, clip, t, end);
                if (!pose.mixed
                    || !pose.keys.keySet().containsAll(List.of(LEFT_ARM, LEFT_FORE, LEFT_HAND, RIGHT_HAND))) {
                    continue;
                }
                if (end == 0) {
                    // Relaxed: the gun back on the aim end's barrel line, lowered.
                    var aim = barrel(new Pose(sk, clip, t, 1).frame(GUN));
                    var side = cross(aim, new double[] {0, 1, 0});
                    var target = norm(side) > 1e-6 ? apply(axisAngle(side, Math.toRadians(-LOWER)), aim) : aim;
                    var hand = pose.frame(RIGHT_HAND);
                    var turned = mul(between(barrel(pose.frame(GUN)), target), hand.r);
                    var key = pose.key(RIGHT_HAND, mul(transpose(pose.parentFrame(RIGHT_HAND).r), turned));
                    pose.set(RIGHT_HAND, key);
                    ends.computeIfAbsent(RIGHT_HAND, k -> new double[2][])[end] = key;
                }
                var target = pose.frame(GUN);
                var palm = target.point(gripPalm);
                var handTurn = mul(target.r, gripHand);
                for (var solved : pose.leftArm(palm, handTurn).entrySet()) {
                    ends.computeIfAbsent(solved.getKey(), k -> new double[2][])[end] = solved.getValue();
                }
            }
            for (var joint : joints) {
                var solved = ends.get(joint);
                if (solved != null && write(bones.getAsJsonObject(joint).getAsJsonObject("rotation"), entry.getValue(),
                    solved)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** The key's components with the solved ends put in (a null end stays as it was); whether it changed. */
    private static boolean write(JsonObject keys, String time, double[][] solved) {
        if (!(keys.get(time) instanceof JsonArray old) || old.size() != 3) {
            return false;
        }
        var result = new JsonArray();
        for (var c = 0; c < 3; c++) {
            var element = old.get(c);
            String relaxed;
            String aim;
            var mix = element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? MIX.matcher(element.getAsString()) : null;
            if (mix != null && mix.find()) {
                relaxed = mix.group(1);
                aim = mix.group(2);
            } else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
                relaxed = aim = MotionRules.repr(element.getAsDouble());
            } else {
                return false;
            }
            if (solved[0] != null) {
                relaxed = MotionRules.repr(MotionRules.round(solved[0][c], 4));
            }
            if (solved.length > 1 && solved[1] != null) {
                aim = MotionRules.repr(MotionRules.round(solved[1][c], 4));
            }
            if (relaxed.equals(aim)) {
                result.add(Double.parseDouble(relaxed));
            } else {
                result.add(MIX_HEAD + relaxed + ")+((" + aim + ")-(" + relaxed + "))*v.ads_mix;");
            }
        }
        var changed = !result.equals(old);
        keys.add(time, result);
        return changed;
    }

    private static double length(JsonObject clip) {
        var length = clip.get("animation_length");
        return length != null && length.isJsonPrimitive() && length.getAsJsonPrimitive().isNumber()
            ? length.getAsDouble() : 0;
    }

    /** The gun's barrel in the model: the item's -y in the RightHandLocator frame (TACZ's third-person chain). */
    private static double[] barrel(Frame gun) {
        return apply(gun.r, new double[] {0, -1, 0});
    }

    /**
     * A clip's pose at a time for one end of the aim mixes (0 relaxed, 1 aim; null: the clip has none), as YSM's FK:
     * world frames of the bones on the chains to the hands, in model pixels.
     */
    private static final class Pose {
        final Map<String, TaczRetarget.Bone> sk;
        final Map<String, double[]> keys = new HashMap<>();
        final Map<String, double[]> offsets = new HashMap<>();
        final Map<String, Frame> frames = new HashMap<>();
        boolean mixed;

        Pose(Map<String, TaczRetarget.Bone> sk, JsonObject clip, double t, @Nullable Integer end) {
            this.sk = sk;
            var bones = clip.getAsJsonObject("bones");
            if (bones == null) {
                return;
            }
            for (var entry : bones.entrySet()) {
                if (!sk.containsKey(entry.getKey()) || !(entry.getValue() instanceof JsonObject channels)) {
                    continue;
                }
                var rotation = sample(channels.get("rotation"), t, end);
                if (rotation != null) {
                    keys.put(entry.getKey(), rotation);
                }
                var position = sample(channels.get("position"), t, end);
                if (position != null) {
                    offsets.put(entry.getKey(), position);
                }
            }
        }

        /** A channel's value at t (linear between keys; a pre / post key's post), null when absent or not numeric. */
        @Nullable
        double[] sample(@Nullable JsonElement track, double t, @Nullable Integer end) {
            if (track == null) {
                return null;
            }
            if (track instanceof JsonArray array) {
                return vector(array, end);
            }
            if (!(track instanceof JsonObject object) || object.size() == 0) {
                return null;
            }
            if (object.has("post") || object.has("pre") || object.has("vector")) {
                return vector(post(object), end);
            }
            var times = new TreeMap<Double, JsonElement>();
            for (var key : object.entrySet()) {
                times.put(Double.parseDouble(key.getKey()), key.getValue() instanceof JsonObject k ? post(k)
                    : key.getValue());
            }
            var low = times.floorEntry(t);
            var high = times.ceilingEntry(t);
            if (low == null) {
                return vector(high.getValue(), end);
            }
            if (high == null || high.getKey().equals(low.getKey())) {
                return vector(low.getValue(), end);
            }
            var a = vector(low.getValue(), end);
            var b = vector(high.getValue(), end);
            if (a == null || b == null) {
                return null;
            }
            var s = (t - low.getKey()) / (high.getKey() - low.getKey());
            return new double[] {a[0] + (b[0] - a[0]) * s, a[1] + (b[1] - a[1]) * s, a[2] + (b[2] - a[2]) * s};
        }

        private static JsonElement post(JsonObject key) {
            return key.has("post") ? key.get("post") : key.has("pre") ? key.get("pre") : key.get("vector");
        }

        @Nullable
        double[] vector(@Nullable JsonElement value, @Nullable Integer end) {
            if (!(value instanceof JsonArray array) || array.size() == 0) {
                return null;
            }
            var result = new double[3];
            for (var c = 0; c < 3; c++) {
                var element = array.get(array.size() == 3 ? c : 0);
                if (!element.isJsonPrimitive()) {
                    return null;
                }
                if (element.getAsJsonPrimitive().isNumber()) {
                    result[c] = element.getAsDouble();
                    continue;
                }
                var text = element.getAsString();
                Matcher mix = MIX.matcher(text);
                try {
                    if (mix.find()) {
                        mixed = true;
                        result[c] = NeutralMolang.evaluate(end != null && end == 1 ? mix.group(2) : mix.group(1));
                    } else {
                        result[c] = NeutralMolang.evaluate(text);
                    }
                } catch (IllegalArgumentException unreadable) {
                    return null;
                }
            }
            return result;
        }

        /** The bone's world frame (memoized). */
        Frame frame(String bone) {
            var known = frames.get(bone);
            if (known != null) {
                return known;
            }
            var b = sk.get(bone);
            var local = local(b, keys.get(bone));
            var world = b.parent() == null || !sk.containsKey(b.parent()) ? local : frame(b.parent()).mul(local);
            frames.put(bone, world);
            return world;
        }

        Frame parentFrame(String bone) {
            var parent = sk.get(bone).parent();
            return parent == null || !sk.containsKey(parent) ? new Frame(identity(), new double[3]) : frame(parent);
        }

        private Frame local(TaczRetarget.Bone b, @Nullable double[] key) {
            var k = key == null ? new double[3] : key;
            var r = rotationZyx(b.rest().x - Math.toRadians(k[0]), b.rest().y - Math.toRadians(k[1]),
                b.rest().z + Math.toRadians(k[2]));
            var p = new double[] {b.pivot().x, b.pivot().y, b.pivot().z};
            var o = offsets.getOrDefault(b.name(), new double[3]);
            var shifted = new double[] {p[0] - o[0], p[1] + o[1], p[2] + o[2]};
            var rp = apply(r, p);
            return new Frame(r, new double[] {shifted[0] - rp[0], shifted[1] - rp[1], shifted[2] - rp[2]});
        }

        double[] point(String bone) {
            var b = sk.get(bone);
            return frame(bone).point(new double[] {b.pivot().x, b.pivot().y, b.pivot().z});
        }

        /** Sets a bone's key and drops the frames below it. */
        void set(String bone, double[] key) {
            keys.put(bone, key);
            frames.clear();
        }

        /** The key (degrees, YSM's signs) giving the bone a local rotation, nearest the bone's current key. */
        double[] key(String bone, double[][] local) {
            var rest = sk.get(bone).rest();
            var now = keys.getOrDefault(bone, new double[3]);
            double[] best = null;
            var bestDistance = Double.MAX_VALUE;
            for (var angles : eulerZyx(local)) {
                var key = new double[] {-Math.toDegrees(angles[0] - rest.x), -Math.toDegrees(angles[1] - rest.y),
                    Math.toDegrees(angles[2] - rest.z)};
                var distance = 0.0;
                for (var c = 0; c < 3; c++) {
                    key[c] += 360 * Math.rint((now[c] - key[c]) / 360);
                    distance += Math.abs(now[c] - key[c]);
                }
                if (distance < bestDistance) {
                    best = key;
                    bestDistance = distance;
                }
            }
            return best;
        }

        /**
         * Two-bone IK of the left arm bringing the palm (LeftHandLocator) to palm with the hand turned to hand (world):
         * the shoulder fixed, the elbow kept on its side of the shoulder-wrist line; the new keys of the upper arm,
         * forearm and hand.
         */
        Map<String, double[]> leftArm(double[] palm, double[][] hand) {
            var shoulder = point(LEFT_ARM);
            var elbow = point(LEFT_FORE);
            var wrist = point(LEFT_HAND);
            var palmOffset = minus(point(LEFT_PALM), wrist);
            var handNow = frame(LEFT_HAND).r;
            // The palm's offset from the wrist stays in the hand's frame.
            var reach = minus(palm, apply(hand, apply(transpose(handNow), palmOffset)));
            double upper = norm(minus(elbow, shoulder));
            double lower = norm(minus(wrist, elbow));
            var toTarget = minus(reach, shoulder);
            double distance = Math.min(Math.max(norm(toTarget), Math.abs(upper - lower) + 1e-4), upper + lower - 1e-4);
            var direction = unit(toTarget);
            // The current arm's plane, oriented so turning toward the target about it puts the elbow on its side.
            var bend = cross(minus(wrist, shoulder), minus(elbow, shoulder));
            if (norm(bend) < 1e-6) {
                bend = cross(minus(elbow, shoulder), new double[] {0, 1, 0});
            }
            bend = minus(bend, scale(direction, dot(bend, direction)));
            bend = unit(bend);
            double angle = Math.acos(Math.max(-1, Math.min(1,
                (upper * upper + distance * distance - lower * lower) / (2 * upper * distance))));
            var newElbow = plus(shoulder, scale(apply(axisAngle(bend, angle), direction), upper));
            var turnUpper = between(minus(elbow, shoulder), minus(newElbow, shoulder));
            var turnedWrist = plus(newElbow, apply(turnUpper, minus(wrist, elbow)));
            var turnFore = between(minus(turnedWrist, newElbow), minus(reach, newElbow));
            var result = new LinkedHashMap<String, double[]>();
            var upperWorld = mul(turnUpper, frame(LEFT_ARM).r);
            var upperKey = key(LEFT_ARM, mul(transpose(parentFrame(LEFT_ARM).r), upperWorld));
            var foreWorld = mul(turnFore, mul(turnUpper, frame(LEFT_FORE).r));
            // Bones between (twist bones) keep their local turns: their world turns follow the upper arm.
            var foreParent = mul(turnUpper, parentFrame(LEFT_FORE).r);
            var foreKey = key(LEFT_FORE, mul(transpose(foreParent), foreWorld));
            var handParent = mul(turnFore, mul(turnUpper, parentFrame(LEFT_HAND).r));
            var handKey = key(LEFT_HAND, mul(transpose(handParent), hand));
            result.put(LEFT_ARM, upperKey);
            result.put(LEFT_FORE, foreKey);
            result.put(LEFT_HAND, handKey);
            return result;
        }
    }

    /** A rigid frame: rotation (row-major) and translation, model pixels. */
    private record Frame(double[][] r, double[] t) {
        Frame mul(Frame other) {
            var rt = apply(r, other.t);
            return new Frame(MotionRulesGunGrip.mul(r, other.r), new double[] {rt[0] + t[0], rt[1] + t[1], rt[2] + t[2]});
        }

        double[] point(double[] p) {
            var rp = apply(r, p);
            return new double[] {rp[0] + t[0], rp[1] + t[1], rp[2] + t[2]};
        }

        Frame inverse() {
            var rt = transpose(r);
            var back = apply(rt, t);
            return new Frame(rt, new double[] {-back[0], -back[1], -back[2]});
        }
    }

    // ---- 3x3 rotations (row-major) and vectors --------------------------------------------------------------------

    private static double[][] identity() {
        return new double[][] {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
    }

    /** Rz(z) Ry(y) Rx(x): YSM's bone turn (JOML rotationZYX). */
    private static double[][] rotationZyx(double x, double y, double z) {
        double cx = Math.cos(x), sx = Math.sin(x), cy = Math.cos(y), sy = Math.sin(y);
        double cz = Math.cos(z), sz = Math.sin(z);
        var rx = new double[][] {{1, 0, 0}, {0, cx, -sx}, {0, sx, cx}};
        var ry = new double[][] {{cy, 0, sy}, {0, 1, 0}, {-sy, 0, cy}};
        var rz = new double[][] {{cz, -sz, 0}, {sz, cz, 0}, {0, 0, 1}};
        return mul(rz, mul(ry, rx));
    }

    /** Both (x, y, z) with Rz(z) Ry(y) Rx(x) = r. */
    private static List<double[]> eulerZyx(double[][] r) {
        var y = Math.asin(Math.max(-1, Math.min(1, -r[2][0])));
        var x = Math.atan2(r[2][1], r[2][2]);
        var z = Math.atan2(r[1][0], r[0][0]);
        var result = new ArrayList<double[]>(2);
        result.add(new double[] {x, y, z});
        result.add(new double[] {x + Math.PI, Math.PI - y, z + Math.PI});
        return result;
    }

    private static double[][] mul(double[][] a, double[][] b) {
        var m = new double[3][3];
        for (var i = 0; i < 3; i++) {
            for (var j = 0; j < 3; j++) {
                m[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
            }
        }
        return m;
    }

    private static double[][] transpose(double[][] a) {
        return new double[][] {{a[0][0], a[1][0], a[2][0]}, {a[0][1], a[1][1], a[2][1]}, {a[0][2], a[1][2], a[2][2]}};
    }

    private static double[] apply(double[][] a, double[] v) {
        return new double[] {a[0][0] * v[0] + a[0][1] * v[1] + a[0][2] * v[2],
            a[1][0] * v[0] + a[1][1] * v[1] + a[1][2] * v[2], a[2][0] * v[0] + a[2][1] * v[1] + a[2][2] * v[2]};
    }

    /** Rodrigues: the turn by angle (radians) about axis. */
    private static double[][] axisAngle(double[] axis, double angle) {
        var u = unit(axis);
        double c = Math.cos(angle), s = Math.sin(angle), t = 1 - c;
        return new double[][] {
            {c + u[0] * u[0] * t, u[0] * u[1] * t - u[2] * s, u[0] * u[2] * t + u[1] * s},
            {u[1] * u[0] * t + u[2] * s, c + u[1] * u[1] * t, u[1] * u[2] * t - u[0] * s},
            {u[2] * u[0] * t - u[1] * s, u[2] * u[1] * t + u[0] * s, c + u[2] * u[2] * t}};
    }

    /** The shortest turn from a's direction to b's. */
    private static double[][] between(double[] a, double[] b) {
        var c = cross(a, b);
        var s = norm(c);
        if (s < 1e-9) {
            return identity();
        }
        return axisAngle(c, Math.atan2(s, dot(a, b)));
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double norm(double[] v) {
        return Math.sqrt(dot(v, v));
    }

    private static double[] unit(double[] v) {
        var n = norm(v);
        return new double[] {v[0] / n, v[1] / n, v[2] / n};
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] minus(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] plus(double[] a, double[] b) {
        return new double[] {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    private static double[] scale(double[] v, double s) {
        return new double[] {v[0] * s, v[1] * s, v[2] * s};
    }
}
