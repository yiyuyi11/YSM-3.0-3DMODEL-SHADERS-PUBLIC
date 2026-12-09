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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jetbrains.annotations.Nullable;

/**
 * The geometry of the tool swing, sword variant and item accent rules ({@link MotionRulesSwing}) on the model's own
 * skeleton, computed as the v19.63 scripts computed it with SciPy's Rotation and NumPy (through {@link RuleRig}'s
 * bitwise ports of their operations), from the HumanMega reference data {@value #RESOURCE} (derived from motion data
 * keyed by the author in Blender with AI assistance and brought back into Unity, made for the author's own game in
 * development; added to the build like humanmega_rules.json): per reference clip its frames
 * (stage_motion.read: the trunk, head and arm bones' turns from the bind pose in the character's axes, the arm bones'
 * bind positions), its arm accent curves (extra_fbx.curves) and the tool swings' chest-against-hips turn
 * (tool_reference_torso.torso). Without it (a build without the resources) the rules that need it make nothing.
 */
final class MotionRulesSwingRig {
    private static final String RESOURCE = "humanmega_rules_swing.json";
    /** The scripts' axes against YSM's: x and y turn the other way. */
    private static final double[] SIGN = {-1, -1, 1};
    private static final double[] IDENTITY = {0, 0, 0, 1};
    private static final double DEGREES = Math.PI / 180.0;
    private static final double RADIANS = 180.0 / Math.PI;
    /** stage_motion's mapped bones a reference clip drives (the trunk, head and arm chain of the data). */
    private static final List<String> MAPPING = mapping();
    /** stage_motion.retarget's candidates for the child a mapped bone's bind direction is aligned along. */
    private static final String[] CHILDREN = {"LeftForeArm", "LeftHand", "RightForeArm", "RightHand", "LeftLowerLeg",
        "LeftFoot", "RightLowerLeg", "RightFoot"};

    private MotionRulesSwingRig() {}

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

    // ---- reference data ----------------------------------------------------------------------------------------------

    private static final class Reference {
        @Nullable
        static final JsonObject DATA = load();
        static final Map<String, Clip> CLIPS = new ConcurrentHashMap<>();

        @Nullable
        static JsonObject load() {
            try (var stream = MotionRulesSwingRig.class.getResourceAsStream(RESOURCE)) {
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

    /**
     * A reference clip (stage_motion.read): frame times, per bone its turn from the bind pose in the character's axes
     * (row 0: the bind pose, then one per frame) and the arm bones' bind positions.
     */
    record Clip(double[] times, Map<String, double[][]> rotation, Map<String, double[]> bind) {
        /** The clip's length (s): its last frame time. */
        double length() {
            return times[times.length - 1];
        }
    }

    static Clip clip(String name) {
        return Reference.CLIPS.computeIfAbsent(name, key -> {
            var data = Reference.DATA.getAsJsonObject("clips").getAsJsonObject(key);
            var rotation = new LinkedHashMap<String, double[][]>();
            data.getAsJsonObject("rotation").entrySet().forEach(e -> rotation.put(e.getKey(), rows(e.getValue()
                .getAsJsonArray())));
            var bind = new HashMap<String, double[]>();
            data.getAsJsonObject("position").entrySet().forEach(e -> bind.put(e.getKey(), column(e.getValue()
                .getAsJsonArray())));
            return new Clip(column(data.getAsJsonArray("times")), rotation, bind);
        });
    }

    /** extra_fbx.curves: per frame (30 fps and both ends) an arm joint's accent turn in a reference clip, degrees. */
    static double[][] curve(String clip, String joint) {
        return rows(Reference.DATA.getAsJsonObject("curves").getAsJsonObject(clip).getAsJsonArray(joint));
    }

    /** tool_reference_torso.torso: per frame (30 fps and both ends) the chest's turn against the hips, degrees. */
    static double[][] torso(String clip) {
        return rows(Reference.DATA.getAsJsonObject("torso").getAsJsonArray(clip));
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

    // ---- stage_motion.retarget ---------------------------------------------------------------------------------------

    /**
     * stage_motion.retarget of some bones: per bone the model has and the reference drives, its local Euler angles per
     * frame (degrees in YSM's axes, 3 decimals, the first within half a turn) so the reference's character-space turns
     * act on the model's rest pose (each limb's bind direction aligned to the model's own child pivot). The keys'
     * times are the reference's frame times as the script wrote them ("%.5f").
     */
    record Retargeted(double length, List<String> times, Map<String, double[][]> bones) {}

    static Retargeted retarget(String name, Map<String, RuleRig.Joint> sk, List<String> wanted) {
        var ref = clip(name);
        var rests = new HashMap<String, double[]>();
        var poses = new HashMap<String, double[][]>();
        var out = new LinkedHashMap<String, double[][]>();
        for (var b : wanted) {
            if (!sk.containsKey(b) || !ref.rotation().containsKey(b)) {
                continue;
            }
            var joint = sk.get(b);
            var local = RuleRig.mul(RuleRig.inv(posed(joint.parent(), sk, ref, rests, poses)),
                posed(b, sk, ref, rests, poses));
            var angles = new double[local.length][];
            for (var i = 0; i < local.length; i++) {
                angles[i] = RuleRig.toEuler(local[i]);
            }
            angles = RuleRig.unwrap(angles);
            for (var row : angles) {
                for (var c = 0; c < 3; c++) {
                    row[c] = (row[c] - joint.restEuler()[c]) * RADIANS * SIGN[c];
                }
            }
            var turns = new double[3];
            for (var c = 0; c < 3; c++) {
                turns[c] = 360 * Math.rint(angles[0][c] / 360);
            }
            for (var row : angles) {
                for (var c = 0; c < 3; c++) {
                    row[c] = RuleRig.round(row[c] - turns[c], 3);
                }
            }
            out.put(b, angles);
        }
        var times = new ArrayList<String>();
        for (var t : ref.times()) {
            times.add(MotionRules.fixed(t, 5));
        }
        return new Retargeted(ref.length(), times, out);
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
            return new double[][] {IDENTITY};
        }
        var known = cache.get(b);
        if (known != null) {
            return known;
        }
        if (!MAPPING.contains(b) || !ref.rotation().containsKey(b)) {
            known = RuleRig.mul(posed(joint.parent(), sk, ref, rests, cache), new double[][] {joint.rest()});
        } else {
            var points = ref.bind();
            double[] align = IDENTITY;
            String child = null;
            for (var x : CHILDREN) {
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
            known = RuleRig.mul(RuleRig.mul(frames(ref.rotation().get(b)), new double[][] {RuleRig.inv(align)}),
                new double[][] {rest(b, sk, rests)});
        }
        cache.put(b, known);
        return known;
    }

    /** A reference bone's turns per frame (its rows without the bind pose). */
    private static double[][] frames(double[][] turns) {
        var result = new double[turns.length - 1][];
        System.arraycopy(turns, 1, result, 0, result.length);
        return result;
    }

    // ---- handed.arm_paths --------------------------------------------------------------------------------------------

    /** handed.arm_paths' joints, in its order. */
    static final List<String> PATH_JOINTS = List.of("UpBody", "LeftArm", "LeftForeArm", "LeftHand", "RightArm",
        "RightForeArm", "RightHand");

    /** Whether the skeleton has what handed.arm_paths and coherent.bodytool use (the trunk and both arms). */
    static boolean posable(Map<String, RuleRig.Joint> sk) {
        return sk.containsKey("AllBody") && PATH_JOINTS.stream().allMatch(sk::containsKey);
    }

    /**
     * handed.arm_paths: per frame the upper body's local turn as the reference's spine turns it, each upper arm and
     * forearm turned so the model's own bone (pivot to its child's pivot through bind-posed helper bones) points as
     * the reference's bone, each hand as the reference's hand from its forearm's direction; local Euler degrees (YSM's
     * axes, unwrapped, the first within half a turn), in {@link #PATH_JOINTS} order.
     */
    static Map<String, double[][]> armPaths(String name, Map<String, RuleRig.Joint> sk) {
        var ref = clip(name);
        var rot = ref.rotation();
        var pt = ref.bind();
        var pose = new HashMap<String, double[][]>();
        var out = new LinkedHashMap<String, double[][]>();
        assign("UpBody", RuleRig.mul(frames(rot.get("UpBody")), world("UpBody", sk, pose)), sk, pose, out);
        for (var side : new String[] {"Left", "Right"}) {
            double[] d = null;
            double[] authored = null;
            for (var pair : new String[][] {{side + "Arm", side + "ForeArm"}, {side + "ForeArm", side + "Hand"}}) {
                d = effective(sk, pair[0], pair[1]);
                authored = minus(pt.get(pair[1]), pt.get(pair[0]));
                assign(pair[0], RuleRig.mul(frames(rot.get(pair[0])), new double[][] {between(d, authored)}), sk, pose,
                    out);
            }
            var hand = side + "Hand";
            assign(hand, RuleRig.mul(RuleRig.mul(frames(rot.get(hand)), new double[][] {between(d, authored)}),
                new double[][] {sk.get(hand).rest()}), sk, pose, out);
        }
        return out;
    }

    private static void assign(String j, double[][] r, Map<String, RuleRig.Joint> sk, Map<String, double[][]> pose,
        Map<String, double[][]> out) {
        out.put(j, angles(RuleRig.mul(RuleRig.inv(world(sk.get(j).parent(), sk, pose)), r), sk.get(j).restEuler()));
        pose.put(j, r);
    }

    /** handed.setup's world: a bone's turn in the posed parent chain, rest below the posed ones. */
    private static double[][] world(String j, Map<String, RuleRig.Joint> sk, Map<String, double[][]> posed) {
        var known = posed.get(j);
        if (known != null) {
            return known;
        }
        var joint = sk.get(j);
        if (joint == null) {
            return new double[][] {IDENTITY};
        }
        return RuleRig.mul(world(joint.parent(), sk, posed), new double[][] {joint.rest()});
    }

    /** handed.effective: the vector from a bone's pivot to a descendant's, through bind-posed helper bones. */
    private static double[] effective(Map<String, RuleRig.Joint> sk, String b, String child) {
        var v = sk.get(child).pivot().clone();
        for (var par = sk.get(child).parent(); !par.equals(b); par = sk.get(par).parent()) {
            var joint = sk.get(par);
            v = plus(joint.pivot(), RuleRig.apply(joint.rest(), minus(v, joint.pivot())));
        }
        return minus(v, sk.get(b).pivot());
    }

    /** handed.angles: local turns as unwrapped Euler degrees from the rest, the first key within half a turn. */
    private static double[][] angles(double[][] local, double[] restEuler) {
        var a = new double[local.length][];
        for (var i = 0; i < local.length; i++) {
            a[i] = RuleRig.toEuler(local[i]);
        }
        a = RuleRig.unwrap(a);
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

    // ---- coherent.bodytool, coherent.continuous ----------------------------------------------------------------------

    /** Rotation.from_euler("xyz", degrees * sign, degrees=True) per row. */
    private static double[][] turns(double[][] degrees) {
        var result = new double[degrees.length][];
        for (var i = 0; i < degrees.length; i++) {
            result[i] = RuleRig.euler(radians(degrees[i]));
        }
        return result;
    }

    private static double[] radians(double[] degrees) {
        var result = new double[3];
        for (var c = 0; c < 3; c++) {
            result[c] = degrees[c] * SIGN[c] * DEGREES;
        }
        return result;
    }

    /**
     * coherent.bodytool's paths of a joint: its retargeted turn (the upper body's with the whole body's folded in,
     * body: AllBody's, else null) from the first frame, soft-capped (rotation vector, tanh to 108 degrees on arms and
     * forearms, 65 on the rest; the upper body's 0.82 of that), faded in over the first 12 % and out over the last
     * 18 % of the reference (smoothstep; u: the frames' phases), as weight * that on a base pose: per frame [main,
     * low] (Euler degrees in YSM's axes, unwrapped, 3 decimals).
     */
    static double[][][] toolPaths(String joint, double[][] retargeted, @Nullable double[][] body, double[] u,
        double mainWeight, double[] mainBase, double lowWeight, double[] lowBase) {
        var q = turns(retargeted);
        if (body != null) {
            q = RuleRig.mul(turns(body), q);
        }
        var delta = RuleRig.mul(q, new double[][] {RuleRig.inv(q[0])});
        var n = delta.length;
        var quat = new double[n][];
        for (var i = 0; i < n; i++) {
            quat[i] = delta[i].clone();
        }
        if (quat[0][3] < 0) {
            negate(quat[0]);
        }
        for (var i = 1; i < n; i++) {
            if (quat[i][0] * quat[i - 1][0] + quat[i][1] * quat[i - 1][1] + quat[i][2] * quat[i - 1][2]
                + quat[i][3] * quat[i - 1][3] < 0) {
                negate(quat[i]);
            }
        }
        var limit = (joint.endsWith("Arm") ? 108 : 65) * DEGREES;
        var rv = new double[n][3];
        var w = new double[n];
        for (var i = 0; i < n; i++) {
            var norm = Math.sqrt(quat[i][0] * quat[i][0] + quat[i][1] * quat[i][1] + quat[i][2] * quat[i][2]);
            var theta = 2 * StrictMath.atan2(norm, quat[i][3]);
            var scale = limit * StrictMath.tanh(theta / limit) / Math.max(norm, 1e-10);
            for (var c = 0; c < 3; c++) {
                rv[i][c] = quat[i][c] * scale;
                if (joint.equals("UpBody")) {
                    rv[i][c] *= .82;
                }
            }
            var f = Math.min(Math.min(u[i] / .12, (1 - u[i]) / .18), 1);
            w[i] = f * f * (3 - 2 * f);
        }
        return new double[][][] {path(rv, w, mainWeight, mainBase), path(rv, w, lowWeight, lowBase)};
    }

    private static double[][] path(double[][] rv, double[] w, double weight, double[] base) {
        var pose = RuleRig.euler(radians(base));
        var e = new double[rv.length][];
        for (var i = 0; i < rv.length; i++) {
            var k = w[i] * weight;
            e[i] = RuleRig.toEuler(RuleRig.mul(RuleRig.fromRotvec(new double[] {rv[i][0] * k, rv[i][1] * k,
                rv[i][2] * k}), pose));
        }
        e = RuleRig.unwrap(e);
        for (var row : e) {
            for (var c = 0; c < 3; c++) {
                row[c] = RuleRig.round(row[c] * RADIANS * SIGN[c], 3);
            }
        }
        return e;
    }

    private static void negate(double[] q) {
        for (var c = 0; c < 4; c++) {
            q[c] = -q[c];
        }
    }

    /**
     * coherent.continuous' signal of a joint in a loop: its retargeted turn (the upper body's with the whole body's
     * folded in) against the loop's mean turn (the chordal L2 mean, SciPy's Rotation.mean), as rotation vector degrees
     * in YSM's axes soft-capped (tanh) to cap, per frame.
     */
    static double[][] centered(double[][] retargeted, @Nullable double[][] body, double cap) {
        var r = turns(retargeted);
        if (body != null) {
            r = RuleRig.mul(turns(body), r);
        }
        var centered = RuleRig.mul(r, new double[][] {RuleRig.inv(mean(r))});
        var result = new double[centered.length][3];
        for (var i = 0; i < centered.length; i++) {
            var v = RuleRig.rotvec(centered[i]);
            for (var c = 0; c < 3; c++) {
                result[i][c] = cap * StrictMath.tanh(v[c] * 180 / Math.PI * SIGN[c] / cap);
            }
        }
        return result;
    }

    /** Rotation.mean: the eigenvector of the largest eigenvalue of the quaternions' mean outer product (Jacobi). */
    private static double[] mean(double[][] quats) {
        var k = new double[4][4];
        for (var q : quats) {
            for (var a = 0; a < 4; a++) {
                for (var b = 0; b < 4; b++) {
                    k[a][b] += q[a] * q[b];
                }
            }
        }
        for (var a = 0; a < 4; a++) {
            for (var b = 0; b < 4; b++) {
                k[a][b] /= quats.length;
            }
        }
        var v = new double[4][4];
        for (var a = 0; a < 4; a++) {
            v[a][a] = 1;
        }
        for (var sweep = 0; sweep < 100; sweep++) {
            var off = 0.0;
            for (var p = 0; p < 4; p++) {
                for (var q = p + 1; q < 4; q++) {
                    off += k[p][q] * k[p][q];
                }
            }
            if (off == 0) {
                break;
            }
            for (var p = 0; p < 4; p++) {
                for (var q = p + 1; q < 4; q++) {
                    if (k[p][q] == 0) {
                        continue;
                    }
                    var theta = (k[q][q] - k[p][p]) / (2 * k[p][q]);
                    var t = Math.signum(theta) / (Math.abs(theta) + Math.sqrt(theta * theta + 1));
                    if (theta == 0) {
                        t = 1;
                    }
                    var c = 1 / Math.sqrt(t * t + 1);
                    var s = t * c;
                    for (var r = 0; r < 4; r++) {
                        var kp = k[r][p];
                        var kq = k[r][q];
                        k[r][p] = c * kp - s * kq;
                        k[r][q] = s * kp + c * kq;
                    }
                    for (var r = 0; r < 4; r++) {
                        var kp = k[p][r];
                        var kq = k[q][r];
                        k[p][r] = c * kp - s * kq;
                        k[q][r] = s * kp + c * kq;
                    }
                    for (var r = 0; r < 4; r++) {
                        var vp = v[r][p];
                        var vq = v[r][q];
                        v[r][p] = c * vp - s * vq;
                        v[r][q] = s * vp + c * vq;
                    }
                }
            }
        }
        var best = 0;
        for (var a = 1; a < 4; a++) {
            if (k[a][a] > k[best][best]) {
                best = a;
            }
        }
        return new double[] {v[0][best], v[1][best], v[2][best], v[3][best]};
    }

    // ---- NumPy, vectors ----------------------------------------------------------------------------------------------

    /** numpy.linspace(start, stop, num): start + i * step, the last one stop. */
    static double[] linspace(double start, double stop, int num) {
        var result = new double[num];
        var step = (stop - start) / (num - 1);
        for (var i = 0; i < num; i++) {
            result[i] = i * step + start;
        }
        if (num > 1) {
            result[num - 1] = stop;
        }
        return result;
    }

    /** stage_motion.between: the shortest turn from a's direction to b's. */
    private static double[] between(double[] a, double[] b) {
        a = unit(a);
        b = unit(b);
        var c = cross(a, b);
        var q = new double[] {c[0], c[1], c[2], 1 + dot(a, b)};
        var norm = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (norm < 1e-6) {
            var axis = unit(cross(a, new double[] {0, 0, 1}));
            return RuleRig.fromRotvec(new double[] {axis[0] * Math.PI, axis[1] * Math.PI, axis[2] * Math.PI});
        }
        var x = q[0] / norm;
        var y = q[1] / norm;
        var z = q[2] / norm;
        var w = q[3] / norm;
        var size = Math.sqrt(x * x + y * y + z * z + w * w);
        return new double[] {x / size, y / size, z / size, w / size};
    }

    private static double[] unit(double[] v) {
        var norm = Math.sqrt(dot(v, v));
        return new double[] {v[0] / norm, v[1] / norm, v[2] / norm};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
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
