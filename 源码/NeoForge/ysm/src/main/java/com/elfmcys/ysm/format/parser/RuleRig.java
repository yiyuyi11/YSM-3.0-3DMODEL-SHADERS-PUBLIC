package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * The geometry of the motion rules ({@link MotionRules}) on the model's own skeleton, computed as the v19.63 scripts
 * computed it with SciPy's Rotation and NumPy, so the rules give the scripts' numbers: rotations are quaternions (x, y,
 * z, w) composed and normalized as SciPy does, Euler angles are SciPy's extrinsic "xyz" in radians of the scripts' axes
 * (YSM's x and y negated, {@link #SIGN}), interp, unwrap and round are NumPy's.
 * <ul>
 * <li>The HumanMega reference data, {@value #RESOURCE} (derived from motion data keyed by the author in Blender with
 * AI assistance and brought back into Unity, made for the author's own game in development; added to the build like
 * humanmega_female.json): the model-independent values the scripts computed from its FBX files
 * with their own functions: arm accent curves (extra_fbx), the prone gun aim offsets (gun_ref) and, per full-body
 * reference clip, its frames (stage_motion.read) and elbow hinge (swim_hinge.refpose). Without it (a build without the
 * resources) the rules that need it make nothing.</li>
 * <li>{@link #retarget}: a reference clip on the skeleton (stage_motion.retarget), {@link #hinge}: the arms rebuilt on
 * the reference's elbow hinge (swim_hinge.change), {@link #girdle}: the shoulder girdle clamped, the upper arm keeping
 * its turn (coherent.shoulder), {@link #thin}: keys dropped within a tolerance (stage_export.thin).</li>
 * </ul>
 */
final class RuleRig {
    private static final String RESOURCE = "humanmega_rules.json";
    /** The scripts' axes against YSM's: x and y turn the other way. */
    private static final double[] SIGN = {-1, -1, 1};
    private static final double[] IDENTITY = {0, 0, 0, 1};
    private static final double DEGREES = Math.PI / 180.0;
    private static final double RADIANS = 180.0 / Math.PI;

    private RuleRig() {}

    // ---- reference data ----------------------------------------------------------------------------------------------

    private static final class Reference {
        @Nullable
        static final JsonObject DATA = load();
        static final Map<String, Clip> CLIPS = new ConcurrentHashMap<>();

        @Nullable
        static JsonObject load() {
            try (var stream = RuleRig.class.getResourceAsStream(RESOURCE)) {
                return stream == null ? null
                    : JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /** Whether the HumanMega reference data ships. */
    static boolean available() {
        return Reference.DATA != null;
    }

    /** extra_fbx.curves: per frame (30 fps and both ends) a joint's accent turn in a reference clip, degrees. */
    static double[][] curve(String clip, String joint) {
        return rows(Reference.DATA.getAsJsonObject("curves").getAsJsonObject(clip).getAsJsonArray(joint));
    }

    /** gun_ref.difference: per phase (25) a gun class's lying idle less its aim at a joint, rotation vector, degrees. */
    static double[][] aimOffset(String gunClass, String joint) {
        return rows(Reference.DATA.getAsJsonObject("aim").getAsJsonObject(gunClass).getAsJsonArray(joint));
    }

    /**
     * A full-body reference clip (stage_motion.read): frame times, per mapped YSM bone its turn from the bind pose in
     * the character's axes and its position (row 0: the bind pose, then one per frame), and per side the elbow hinge
     * (swim_hinge.refpose: upper arm and forearm vectors, hinge axis, hand turn per frame, bind forearm-to-hand).
     */
    record Clip(double[] times, Map<String, double[][]> rotation, Map<String, double[][]> position,
        Map<String, Hinge> hinge) {}

    record Hinge(double[][] upper, double[][] fore, double[][] axis, double[][] hand, double[] bind) {}

    static Clip clip(String name) {
        return Reference.CLIPS.computeIfAbsent(name, key -> {
            var data = Reference.DATA.getAsJsonObject("clips").getAsJsonObject(key);
            var times = column(data.getAsJsonArray("times"));
            var rotation = new LinkedHashMap<String, double[][]>();
            data.getAsJsonObject("rotation").entrySet().forEach(e -> rotation.put(e.getKey(), rows(e.getValue()
                .getAsJsonArray())));
            var position = new LinkedHashMap<String, double[][]>();
            data.getAsJsonObject("position").entrySet().forEach(e -> position.put(e.getKey(), rows(e.getValue()
                .getAsJsonArray())));
            var hinge = new HashMap<String, Hinge>();
            for (var side : data.getAsJsonObject("hinge").entrySet()) {
                var h = side.getValue().getAsJsonObject();
                hinge.put(side.getKey(), new Hinge(rows(h.getAsJsonArray("upper")), rows(h.getAsJsonArray("fore")),
                    rows(h.getAsJsonArray("hinge")), rows(h.getAsJsonArray("hand")), column(h.getAsJsonArray("bind"))));
            }
            return new Clip(times, rotation, position, hinge);
        });
    }

    private static double[][] rows(JsonArray array) {
        var result = new double[array.size()][];
        for (var i = 0; i < result.length; i++) {
            result[i] = column(array.get(i).getAsJsonArray());
        }
        return result;
    }

    private static double[] column(JsonArray array) {
        var result = new double[array.size()];
        for (var i = 0; i < result.length; i++) {
            result[i] = array.get(i).getAsDouble();
        }
        return result;
    }

    // ---- skeleton ----------------------------------------------------------------------------------------------------

    /** A bone as the scripts read the model: parent ("" at the root), pivot, rest turn (and its Euler angles). */
    record Joint(String parent, double[] pivot, double[] rest, double[] restEuler) {}

    static Map<String, Joint> joints(Map<String, TaczRetarget.Bone> skeleton) {
        var result = new HashMap<String, Joint>();
        for (var bone : skeleton.values()) {
            var rest = euler(new double[] {bone.rest().x, bone.rest().y, bone.rest().z});
            result.put(bone.name(), new Joint(bone.parent() == null ? "" : bone.parent(),
                new double[] {bone.pivot().x, bone.pivot().y, bone.pivot().z}, rest, toEuler(rest)));
        }
        return result;
    }

    /**
     * A keyed track (times ascending, one row per key; a single key: a constant). integral: a constant of JSON integers,
     * which NumPy kept integers when the scripts turned them to the scripts' axes (a 0 stays +0).
     */
    record Track(double[] times, double[][] values, boolean integral) {
        /** numpy.interp of each column at a time. */
        double[] at(double time) {
            var result = new double[3];
            var column = new double[values.length];
            for (var c = 0; c < 3; c++) {
                for (var i = 0; i < values.length; i++) {
                    column[i] = values[i][c];
                }
                result[c] = interp(time, times, column);
            }
            return result;
        }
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

    /** A retargeted clip: its length (s) and per bone and channel the keys ("%.5f" times) in mapping order. */
    record Retargeted(double length, Map<String, Map<String, Keys>> bones) {}

    /** Keys of a channel: times as written, values (a position's x and z are the integer 0, ints true). */
    record Keys(List<String> times, List<double[]> values, boolean ints) {}

    /**
     * stage_motion.retarget: every mapped bone the model has turned so the reference's character-space turns act on
     * the model's rest pose (each limb's bind direction aligned to the model's own child pivot), as local Euler angles
     * per frame (3 decimals), and AllBody's height scaled from the reference's hips-to-foot to the model's.
     */
    static Retargeted retarget(String name, Map<String, Joint> sk) {
        var ref = clip(name);
        var t = ref.times();
        var rot = ref.rotation();
        var points = ref.position();
        var rests = new HashMap<String, double[]>();
        var poses = new HashMap<String, double[][]>();
        var out = new LinkedHashMap<String, Map<String, Keys>>();
        for (var b : MAPPING) {
            if (!sk.containsKey(b) || !rot.containsKey(b)) {
                continue;
            }
            var joint = sk.get(b);
            var local = mul(inv(posed(joint.parent(), sk, rot, points, rests, poses)),
                posed(b, sk, rot, points, rests, poses));
            var angles = new double[local.length][];
            for (var i = 0; i < local.length; i++) {
                angles[i] = toEuler(local[i]);
            }
            angles = unwrap(angles);
            for (var row : angles) {
                for (var c = 0; c < 3; c++) {
                    row[c] = (row[c] - joint.restEuler()[c]) * RADIANS * SIGN[c];
                }
            }
            var turns = new double[3];
            for (var c = 0; c < 3; c++) {
                turns[c] = 360 * Math.rint(angles[0][c] / 360);
            }
            var keys = new Keys(new ArrayList<>(), new ArrayList<>(), false);
            for (var i = 0; i < t.length; i++) {
                var row = new double[3];
                for (var c = 0; c < 3; c++) {
                    row[c] = round(angles[i][c] - turns[c], 3);
                }
                keys.times().add(MotionRules.fixed(t[i], 5));
                keys.values().add(row);
            }
            var channels = new LinkedHashMap<String, Keys>();
            channels.put("rotation", keys);
            out.put(b, channels);
        }
        var hips = points.get("AllBody");
        var size = Math.abs(sk.get("AllBody").pivot()[1] - sk.get("LeftFoot").pivot()[1])
            / Math.max(1, Math.abs(hips[0][1] - points.get("LeftFoot")[0][1]));
        var height = new Keys(new ArrayList<>(), new ArrayList<>(), true);
        for (var i = 0; i < t.length; i++) {
            height.times().add(MotionRules.fixed(t[i], 5));
            height.values().add(new double[] {0, MotionRules.round((hips[i + 1][1] - hips[0][1]) * size, 3), 0});
        }
        out.get("AllBody").put("position", height);
        return new Retargeted(t[t.length - 1], out);
    }

    private static double[] rest(String b, Map<String, Joint> sk, Map<String, double[]> cache) {
        var joint = sk.get(b);
        if (joint == null) {
            return IDENTITY;
        }
        var known = cache.get(b);
        if (known == null) {
            known = mul(rest(joint.parent(), sk, cache), joint.rest());
            cache.put(b, known);
        }
        return known;
    }

    private static double[][] posed(String b, Map<String, Joint> sk, Map<String, double[][]> rot,
        Map<String, double[][]> points, Map<String, double[]> rests, Map<String, double[][]> cache) {
        var joint = sk.get(b);
        if (joint == null) {
            return new double[][] {IDENTITY};
        }
        var known = cache.get(b);
        if (known != null) {
            return known;
        }
        if (!MAPPING.contains(b) || !rot.containsKey(b)) {
            known = mul(posed(joint.parent(), sk, rot, points, rests, cache), new double[][] {joint.rest()});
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
                align = between(minus(points.get(child)[0], points.get(b)[0]),
                    apply(rest(b, sk, rests), minus(sk.get(child).pivot(), joint.pivot())));
            } else if ((b.startsWith("Left") || b.startsWith("Right")) && (b.contains("Hand") || b.contains("Thumb")
                || b.contains("Index") || b.contains("Ring") || b.contains("Middle") || b.contains("Pinky"))) {
                var side = b.startsWith("Left") ? "Left" : "Right";
                align = between(minus(points.get(side + "ForeArm")[0], points.get(side + "Arm")[0]),
                    apply(rest(side + "Arm", sk, rests), minus(sk.get(side + "ForeArm").pivot(),
                        sk.get(side + "Arm").pivot())));
            }
            var turns = rot.get(b);
            var frames = new double[turns.length - 1][];
            System.arraycopy(turns, 1, frames, 0, frames.length);
            known = mul(mul(frames, new double[][] {inv(align)}), new double[][] {rest(b, sk, rests)});
        }
        cache.put(b, known);
        return known;
    }

    // ---- swim_hinge.change -------------------------------------------------------------------------------------------

    /**
     * swim_hinge.change on a clip: each arm's upper arm and forearm turned onto the reference's elbow hinge plane with
     * the model's own elbow axis, the hand following the reference hand (rotation vector soft-capped 55 / 70 / 35
     * degrees), under the clip's own trunk; per bone the keys (3 decimals, "%.6f" times over the clip's length) thinned
     * within 0.25 degrees. tracks: the clip's rotation tracks by bone (degrees, as keyed).
     */
    static Map<String, Keys> hinge(String name, double length, Map<String, Track> tracks, Map<String, Joint> sk) {
        var ref = clip(name);
        var out = new LinkedHashMap<String, Keys>();
        var n = ref.times().length;
        var time = new double[n];
        for (var i = 0; i < n; i++) {
            time[i] = ref.times()[i] / ref.times()[n - 1] * length;
        }
        var keys = new ArrayList<String>();
        for (var x : time) {
            keys.add(MotionRules.fixed(x, 6));
        }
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
                posed.put(j, mul(world(sk.get(j).parent(), sk, posed), sampled(tracks.get(j), sk.get(j), time)));
            }
            var d1 = effective(sk, u, m);
            var d2 = effective(sk, m, h);
            var none = Map.<String, double[][]>of();
            var axis = apply(world(m, sk, none)[0], new double[] {1, 0, 0});
            for (var j : new String[] {u, m, h}) {
                var parent = world(sk.get(j).parent(), sk, posed);
                var rest = sk.get(j).rest();
                double[][] local;
                if (!j.equals(h)) {
                    var bone = apply(world(j, sk, none)[0], j.equals(u) ? d1 : d2);
                    var vectors = j.equals(u) ? hinge.upper() : hinge.fore();
                    var frames = new double[n][];
                    for (var i = 0; i < n; i++) {
                        frames[i] = basis(hinge.axis()[i], vectors[i]);
                    }
                    var target = mul(mul(frames, new double[][] {inv(basis(axis, bone))}),
                        new double[][] {world(j, sk, none)[0]});
                    local = mul(inv(parent), target);
                } else {
                    var wanted = mul(mul(mul(inv(parent), hinge.hand()), new double[][] {between(d2, hinge.bind())}),
                        new double[][] {rest});
                    var turn = mul(new double[][] {inv(rest)}, wanted);
                    var cap = new double[] {55. * DEGREES, 70. * DEGREES, 35. * DEGREES};
                    local = new double[turn.length][];
                    for (var i = 0; i < turn.length; i++) {
                        var rv = rotvec(turn[i]);
                        var capped = new double[3];
                        for (var c = 0; c < 3; c++) {
                            capped[c] = cap[c] * StrictMath.tanh(rv[c] / cap[c]);
                        }
                        local[i] = mul(rest, fromRotvec(capped));
                    }
                }
                posed.put(j, mul(parent, local));
                var angles = angles(local, sk.get(j).restEuler());
                var values = new ArrayList<double[]>();
                for (var row : angles) {
                    values.add(new double[] {round(row[0], 3), round(row[1], 3), round(row[2], 3)});
                }
                out.put(j, thin(new Keys(keys, values, false), .25));
            }
        }
        return out;
    }

    /** handed.setup's world: a bone's turn in the posed parent chain, rest below the posed ones. */
    private static double[][] world(String j, Map<String, Joint> sk, Map<String, double[][]> posed) {
        var known = posed.get(j);
        if (known != null) {
            return known;
        }
        var joint = sk.get(j);
        if (joint == null) {
            return new double[][] {IDENTITY};
        }
        return mul(world(joint.parent(), sk, posed), new double[][] {joint.rest()});
    }

    /** swim_hinge.sample: a bone's local turn at the times (rest without a track). */
    private static double[][] sampled(@Nullable Track track, Joint joint, double[] times) {
        if (track == null) {
            return new double[][] {joint.rest()};
        }
        if (track.times().length == 1) {
            return new double[][] {euler(offset(joint.restEuler(), track.values()[0], track.integral()))};
        }
        var result = new double[times.length][];
        for (var i = 0; i < times.length; i++) {
            result[i] = euler(offset(joint.restEuler(), track.at(times[i]), false));
        }
        return result;
    }

    /** handed.effective: the vector from a bone's pivot to a descendant's, through bind-posed helper bones. */
    private static double[] effective(Map<String, Joint> sk, String b, String child) {
        var v = sk.get(child).pivot().clone();
        for (var par = sk.get(child).parent(); !par.equals(b); par = sk.get(par).parent()) {
            var joint = sk.get(par);
            v = plus(joint.pivot(), apply(joint.rest(), minus(v, joint.pivot())));
        }
        return minus(v, sk.get(b).pivot());
    }

    /** handed.angles: local turns as unwrapped Euler degrees from the rest, the first key within half a turn. */
    private static double[][] angles(double[][] local, double[] restEuler) {
        var a = new double[local.length][];
        for (var i = 0; i < local.length; i++) {
            a[i] = toEuler(local[i]);
        }
        a = unwrap(a);
        for (var row : a) {
            for (var c = 0; c < 3; c++) {
                row[c] = (row[c] - restEuler[c]) * 180 / Math.PI * SIGN[c];
            }
        }
        var turns = new double[3];
        for (var c = 0; c < 3; c++) {
            turns[c] = 360 * Math.rint(a[0][c] / 360);
        }
        for (var row : a) {
            for (var c = 0; c < 3; c++) {
                row[c] -= turns[c];
            }
        }
        return a;
    }

    // ---- coherent.shoulder -------------------------------------------------------------------------------------------

    /**
     * coherent.shoulder for one arm: the shoulder girdle's turn (arm, degrees per time) clamped to pitch +-24 and the
     * other axes +-10, the upper arm's local turn (stand / aim: its track as standing and as aiming) recomputed so its
     * world turn stays, through the helper bones between girdle and upper arm (chain, girdle side first, and their
     * turns). Returns the upper arm's Euler degrees standing and aiming (within half a turn of standing) and the
     * clamped girdle.
     */
    static double[][][] girdle(double[][] arm, List<Joint> chain, List<double[][]> chainTurns, Joint girdle,
        Joint upper, double[][] stand, double[][] aim) {
        var n = arm.length;
        var parent = new double[n][];
        var neutral = new double[n][];
        var reduced = new double[n][];
        for (var i = 0; i < n; i++) {
            reduced[i] = new double[] {Math.min(Math.max(arm[i][0], -24), 24), Math.min(Math.max(arm[i][1], -10), 10),
                Math.min(Math.max(arm[i][2], -10), 10)};
            parent[i] = euler(offset(girdle.restEuler(), arm[i], false));
            neutral[i] = euler(offset(girdle.restEuler(), reduced[i], false));
        }
        var mid = new double[][] {IDENTITY};
        for (var k = 0; k < chain.size(); k++) {
            var turns = chainTurns.get(k);
            var step = new double[n][];
            for (var i = 0; i < n; i++) {
                step[i] = euler(offset(chain.get(k).restEuler(), turns[i], false));
            }
            mid = mul(mid, step);
        }
        var result = new double[3][][];
        for (var ads = 0; ads < 2; ads++) {
            var source = ads == 0 ? stand : aim;
            var joint = new double[n][];
            for (var i = 0; i < n; i++) {
                joint[i] = euler(offset(upper.restEuler(), source[i], false));
            }
            var fix = mul(mul(mul(mul(inv(mid), inv(neutral)), parent), mid), joint);
            var v = new double[n][];
            for (var i = 0; i < n; i++) {
                v[i] = toEuler(fix[i]);
            }
            v = unwrap(v);
            for (var row : v) {
                for (var c = 0; c < 3; c++) {
                    row[c] = (row[c] - upper.restEuler()[c]) * RADIANS * SIGN[c];
                }
            }
            var turns = new double[3];
            for (var c = 0; c < 3; c++) {
                turns[c] = 360 * Math.rint(v[0][c] / 360);
            }
            for (var row : v) {
                for (var c = 0; c < 3; c++) {
                    row[c] -= turns[c];
                }
            }
            result[ads] = v;
        }
        var shift = new double[3];
        for (var c = 0; c < 3; c++) {
            shift[c] = 360 * Math.rint((result[0][0][c] - result[1][0][c]) / 360);
        }
        for (var row : result[1]) {
            for (var c = 0; c < 3; c++) {
                row[c] += shift[c];
            }
        }
        result[2] = reduced;
        return result;
    }

    /**
     * rest + deg2rad(turn * sign): a YSM turn (degrees) on a rest pose, as the scripts' Euler radians (integral: the turn
     * was JSON integers, which stay integers through the sign, so a 0 stays +0).
     */
    private static double[] offset(double[] restEuler, double[] turn, boolean integral) {
        var result = new double[3];
        for (var c = 0; c < 3; c++) {
            var signed = turn[c] * SIGN[c];
            result[c] = restEuler[c] + (integral ? signed + 0.0 : signed) * DEGREES;
        }
        return result;
    }

    // ---- stage_export.thin -------------------------------------------------------------------------------------------

    /** stage_export.thin: the keys a linear interpolation between kept keys cannot miss by more than eps. */
    static Keys thin(Keys keys, double eps) {
        var n = keys.times().size();
        var ts = new double[n];
        for (var i = 0; i < n; i++) {
            ts[i] = Double.parseDouble(keys.times().get(i));
        }
        var vs = keys.values();
        var keep = new TreeSet<Integer>(List.of(0, n - 1));
        var todo = new ArrayDeque<int[]>();
        todo.push(new int[] {0, n - 1});
        while (!todo.isEmpty()) {
            var span = todo.pop();
            int i = span[0];
            int j = span[1];
            if (j <= i + 1) {
                continue;
            }
            var worst = -1;
            var most = Double.NEGATIVE_INFINITY;
            for (var k = i + 1; k < j; k++) {
                var u = (ts[k] - ts[i]) / (ts[j] - ts[i]);
                var error = Double.NEGATIVE_INFINITY;
                for (var c = 0; c < vs.get(k).length; c++) {
                    error = Math.max(error, Math.abs(vs.get(k)[c] - vs.get(i)[c] - u * (vs.get(j)[c] - vs.get(i)[c])));
                }
                if (error > most) {
                    most = error;
                    worst = k;
                }
            }
            if (most > eps) {
                keep.add(worst);
                todo.push(new int[] {i, worst});
                todo.push(new int[] {worst, j});
            }
        }
        var result = new Keys(new ArrayList<>(), new ArrayList<>(), keys.ints());
        for (var k : keep) {
            result.times().add(keys.times().get(k));
            result.values().add(vs.get(k));
        }
        return result;
    }

    // ---- NumPy -------------------------------------------------------------------------------------------------------

    /** numpy.interp. */
    static double interp(double x, double[] xp, double[] fp) {
        var n = xp.length;
        if (n == 1) {
            return fp[0];
        }
        if (x > xp[n - 1]) {
            return fp[n - 1];
        }
        if (x < xp[0]) {
            return fp[0];
        }
        var j = 0;
        while (j + 1 < n && xp[j + 1] <= x) {
            j++;
        }
        if (j == n - 1 || xp[j] == x) {
            return fp[j];
        }
        var slope = (fp[j + 1] - fp[j]) / (xp[j + 1] - xp[j]);
        var result = slope * (x - xp[j]) + fp[j];
        if (Double.isNaN(result)) {
            result = slope * (x - xp[j + 1]) + fp[j + 1];
            if (Double.isNaN(result) && fp[j] == fp[j + 1]) {
                result = fp[j];
            }
        }
        return result;
    }

    /** numpy.unwrap along the rows (period 2 pi). */
    static double[][] unwrap(double[][] p) {
        var result = new double[p.length][];
        for (var i = 0; i < p.length; i++) {
            result[i] = p[i].clone();
        }
        for (var c = 0; c < (p.length == 0 ? 0 : p[0].length); c++) {
            var correction = 0.0;
            for (var i = 1; i < p.length; i++) {
                var dd = p[i][c] - p[i - 1][c];
                var ddmod = mod(dd + Math.PI, 2 * Math.PI) - Math.PI;
                if (ddmod == -Math.PI && dd > 0) {
                    ddmod = Math.PI;
                }
                var step = Math.abs(dd) < Math.PI ? 0 : ddmod - dd;
                correction += step;
                result[i][c] = p[i][c] + correction;
            }
        }
        return result;
    }

    /** numpy's float remainder (the divisor's sign). */
    private static double mod(double a, double b) {
        var m = a % b;
        if (m != 0) {
            if ((b < 0) != (m < 0)) {
                m += b;
            }
        } else {
            m = Math.copySign(0.0, b);
        }
        return m;
    }

    /** numpy.round(x, decimals). */
    static double round(double x, int decimals) {
        var scale = decimals == 3 ? 1000.0 : decimals == 4 ? 10000.0 : Math.pow(10, decimals);
        return Math.rint(x * scale) / scale;
    }

    // ---- SciPy's Rotation --------------------------------------------------------------------------------------------

    /** Rotation * Rotation, element-wise or one against many (SciPy composes, then normalizes). */
    static double[][] mul(double[][] a, double[][] b) {
        var n = Math.max(a.length, b.length);
        var result = new double[n][];
        for (var i = 0; i < n; i++) {
            result[i] = mul(a[a.length == 1 ? 0 : i], b[b.length == 1 ? 0 : i]);
        }
        return result;
    }

    static double[] mul(double[] p, double[] q) {
        var c = compose(p, q);
        return normalized(c[0], c[1], c[2], c[3]);
    }

    private static double[] compose(double[] p, double[] q) {
        var cx = p[1] * q[2] - p[2] * q[1];
        var cy = p[2] * q[0] - p[0] * q[2];
        var cz = p[0] * q[1] - p[1] * q[0];
        return new double[] {p[3] * q[0] + q[3] * p[0] + cx, p[3] * q[1] + q[3] * p[1] + cy,
            p[3] * q[2] + q[3] * p[2] + cz, p[3] * q[3] - p[0] * q[0] - p[1] * q[1] - p[2] * q[2]};
    }

    private static double[] normalized(double x, double y, double z, double w) {
        var norm = Math.sqrt(x * x + y * y + z * z + w * w);
        return new double[] {x / norm, y / norm, z / norm, w / norm};
    }

    static double[][] inv(double[][] q) {
        var result = new double[q.length][];
        for (var i = 0; i < q.length; i++) {
            result[i] = inv(q[i]);
        }
        return result;
    }

    static double[] inv(double[] q) {
        return new double[] {-q[0], -q[1], -q[2], q[3]};
    }

    /** Rotation.from_euler("xyz", angles) (extrinsic, radians). */
    static double[] euler(double[] angles) {
        var q = elementary(0, angles[0]);
        q = compose(elementary(1, angles[1]), q);
        return compose(elementary(2, angles[2]), q);
    }

    private static double[] elementary(int axis, double angle) {
        var q = new double[] {0, 0, 0, StrictMath.cos(angle / 2.0)};
        q[axis] = StrictMath.sin(angle / 2.0);
        return q;
    }

    /** Rotation.as_euler("xyz") (extrinsic, radians). */
    static double[] toEuler(double[] q) {
        var a = q[3] - q[1];
        var b = q[0] + q[2];
        var c = q[1] + q[3];
        var d = q[2] - q[0];
        var angles = new double[3];
        angles[1] = 2 * StrictMath.atan2(StrictMath.hypot(c, d), StrictMath.hypot(a, b));
        var halfSum = StrictMath.atan2(b, a);
        var halfDiff = StrictMath.atan2(d, c);
        if (Math.abs(angles[1]) <= 1e-7) {
            angles[0] = 2 * halfSum;
        } else if (Math.abs(angles[1] - Math.PI) <= 1e-7) {
            angles[0] = -(2 * halfDiff);
        } else {
            angles[0] = halfSum - halfDiff;
            angles[2] = halfSum + halfDiff;
        }
        angles[1] -= Math.PI / 2;
        for (var i = 0; i < 3; i++) {
            if (angles[i] < -Math.PI) {
                angles[i] += 2 * Math.PI;
            } else if (angles[i] > Math.PI) {
                angles[i] -= 2 * Math.PI;
            }
        }
        return angles;
    }

    /** Rotation.apply. */
    static double[] apply(double[] q, double[] v) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        double x2 = x * x, y2 = y * y, z2 = z * z, w2 = w * w;
        double xy = x * y, zw = z * w, xz = x * z, yw = y * w, yz = y * z, xw = x * w;
        double m00 = x2 - y2 - z2 + w2, m01 = 2 * (xy - zw), m02 = 2 * (xz + yw);
        double m10 = 2 * (xy + zw), m11 = -x2 + y2 - z2 + w2, m12 = 2 * (yz - xw);
        double m20 = 2 * (xz - yw), m21 = 2 * (yz + xw), m22 = -x2 - y2 + z2 + w2;
        return new double[] {m00 * v[0] + m01 * v[1] + m02 * v[2], m10 * v[0] + m11 * v[1] + m12 * v[2],
            m20 * v[0] + m21 * v[1] + m22 * v[2]};
    }

    /** Rotation.from_rotvec (radians). */
    static double[] fromRotvec(double[] v) {
        var angle = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        double scale;
        if (angle <= 1e-3) {
            var angle2 = angle * angle;
            scale = 0.5 - angle2 / 48 + angle2 * angle2 / 3840;
        } else {
            scale = StrictMath.sin(angle / 2) / angle;
        }
        return new double[] {v[0] * scale, v[1] * scale, v[2] * scale, StrictMath.cos(angle / 2)};
    }

    /** Rotation.as_rotvec (radians). */
    static double[] rotvec(double[] quat) {
        var q = quat;
        if (q[3] < 0 || q[3] == 0 && (q[0] < 0 || q[0] == 0 && (q[1] < 0 || q[1] == 0 && q[2] < 0))) {
            q = new double[] {-q[0], -q[1], -q[2], -q[3]};
        }
        var norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2]);
        var angle = 2 * StrictMath.atan2(norm, q[3]);
        double scale;
        if (angle <= 1e-3) {
            var angle2 = angle * angle;
            scale = 2 + angle2 / 12 + 7 * (angle2 * angle2) / 2880;
        } else {
            scale = angle / StrictMath.sin(angle / 2.0);
        }
        return new double[] {scale * q[0], scale * q[1], scale * q[2]};
    }

    /** hinged_jump_geometry.basis: the frame with y against the bone and x the axis made orthogonal to it. */
    private static double[] basis(double[] axis, double[] bone) {
        var length = Math.sqrt(bone[0] * bone[0] + bone[1] * bone[1] + bone[2] * bone[2]);
        var y = new double[] {-bone[0] / length, -bone[1] / length, -bone[2] / length};
        var along = axis[0] * y[0] + axis[1] * y[1] + axis[2] * y[2];
        var x = new double[] {axis[0] - y[0] * along, axis[1] - y[1] * along, axis[2] - y[2] * along};
        var size = Math.sqrt(x[0] * x[0] + x[1] * x[1] + x[2] * x[2]);
        x = new double[] {x[0] / size, x[1] / size, x[2] / size};
        var z = cross(x, y);
        return fromMatrix(new double[][] {{x[0], y[0], z[0]}, {x[1], y[1], z[1]}, {x[2], y[2], z[2]}});
    }

    /** Rotation.from_matrix of a rotation matrix. */
    private static double[] fromMatrix(double[][] m) {
        var trace = m[0][0] + m[1][1] + m[2][2];
        var decision = new double[] {m[0][0], m[1][1], m[2][2], trace};
        var choice = 0;
        for (var i = 1; i < 4; i++) {
            if (decision[i] > decision[choice]) {
                choice = i;
            }
        }
        double[] q = switch (choice) {
            case 0 -> new double[] {1 - trace + 2 * m[0][0], m[1][0] + m[0][1], m[2][0] + m[0][2], m[2][1] - m[1][2]};
            case 1 -> new double[] {m[1][0] + m[0][1], 1 - trace + 2 * m[1][1], m[2][1] + m[1][2], m[0][2] - m[2][0]};
            case 2 -> new double[] {m[2][0] + m[0][2], m[2][1] + m[1][2], 1 - trace + 2 * m[2][2], m[1][0] - m[0][1]};
            default -> new double[] {m[2][1] - m[1][2], m[0][2] - m[2][0], m[1][0] - m[0][1], 1 + trace};
        };
        return normalized(q[0], q[1], q[2], q[3]);
    }

    /** stage_motion.between: the shortest turn from a's direction to b's. */
    private static double[] between(double[] a, double[] b) {
        a = unit(a);
        b = unit(b);
        var c = cross(a, b);
        var q = new double[] {c[0], c[1], c[2], 1 + dot(a, b)};
        var norm = Math.sqrt(dot4(q));
        if (norm < 1e-6) {
            var axis = unit(cross(a, new double[] {0, 0, 1}));
            return fromRotvec(new double[] {axis[0] * Math.PI, axis[1] * Math.PI, axis[2] * Math.PI});
        }
        return normalized(q[0] / norm, q[1] / norm, q[2] / norm, q[3] / norm);
    }

    private static double[] unit(double[] v) {
        var norm = Math.sqrt(dot(v, v));
        return new double[] {v[0] / norm, v[1] / norm, v[2] / norm};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double dot4(double[] q) {
        return q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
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
}
