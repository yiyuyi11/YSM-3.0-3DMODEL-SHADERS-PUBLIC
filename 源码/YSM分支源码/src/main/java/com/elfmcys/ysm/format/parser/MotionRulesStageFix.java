package com.elfmcys.ysm.format.parser;

import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.DEGREES;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.IDENTITY;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.RADIANS;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.SIGN;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.cross;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.dot;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.fromQuat;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.magnitude;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.norm;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.repeat;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.share;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * The v19.63 jump fix package's generator (gen.py, "the torso carries the arms") on the jump clips of
 * {@link MotionRulesStageJump}: rotation-only on the importer's standard bind (every torso, clavicle, arm and head bone
 * at rest 0 except LeftArm z -15 and RightArm z +15 degrees), the chain rebuilt from the bone names the clips key.
 * The source pair's arm swing is kept in the pelvis frame and the chest made to carry it: lean = the source's own,
 * twist = 0.36 x (left minus right sagittal arm swing) soft-capped at 30 degrees; UpBody takes 0.55 of the lean and 0.3
 * of the twist, the spine bones the rest, the neck and head turn back 60 / 40. The arms are re-expressed in that chest
 * and soft-limited (forward 68, back 50, across 25, at least 12 out; elbow 15..125 on the source's elbow plane, no side
 * bend; clavicle a share of the swing; pronation by elevation; the hand trailing the forearm), then smoothed locally
 * until no arm bone turns more than 23 degrees in 1/30 s. stage:jump_arms' last 0.1 s eases into the new
 * stage:fall_arms' first frame. Legs, feet and every other clip stay.
 */
final class MotionRulesStageFix {
    private static final double[] DOWN = {0, -1, 0};
    private static final double FPS_KEYS = 60;
    private static final double TWIST_GAIN = 0.36;
    private static final double TWIST_MAX = 30.0;
    private static final double UP_LEAN = 0.55;
    private static final double UP_TWIST = 0.3;
    private static final double NECK_SHARE = 0.6;
    private static final double HEAD_PITCH = 2.0;
    private static final double ELEV_FWD = 68.0;
    private static final double EXT_MAX = 50.0;
    private static final double CROSS = 25.0;
    private static final double MIN_OUT = 12.0;
    private static final double KNEE = 14.0;
    private static final double FLEX_MIN = 15.0;
    private static final double FLEX_MAX = 125.0;
    private static final double ROLL_MAX = 60.0;
    private static final double FORE_IN = 0.05;
    private static final double CLAV_PROTRACT = 0.18;
    private static final double CLAV_RAISE = 0.2;
    private static final double CLAV_FROM = 25.0;
    private static final double CLAV_CAP = 12.0;
    private static final double PRON_BASE = 10.0;
    private static final double PRON_GAIN = 0.35;
    private static final double PRON_MAX = 40.0;
    private static final double WRIST_BASE = 10.0;
    private static final double WRIST_LAG = 18.0;
    private static final double WRIST_TAU = 0.06;
    private static final double WRIST_GAIN = 0.6;
    private static final double STEP_MAX = 23.0;
    private static final Pattern SPINE = Pattern.compile("^(Bip001_Spine\\d|上半身\\d)$");
    private static final String[] SIDES = {"Left", "Right"};

    private MotionRulesStageFix() {}

    // ---- rig.py ------------------------------------------------------------------------------------------------------

    /** rig.rest: the standard bind's rest turn of a bone (radians). */
    private static double[] rest(String b) {
        return switch (b) {
            case "LeftArm" -> new double[] {0.0, 0.0, -15.0 * DEGREES};
            case "RightArm" -> new double[] {0.0, 0.0, 15.0 * DEGREES};
            default -> new double[] {0, 0, 0};
        };
    }

    /** rig.Rig: the rotation chain of the standard bind from the bone names the jump clips key. */
    private static final class Rig {
        final List<String> spine = new ArrayList<>();
        final String top;
        final Map<String, String> parent = new LinkedHashMap<>();
        final Map<String, String> clavicle = new HashMap<>();
        final Map<String, String> helper = new HashMap<>();
        final Map<String, String> upperTwist = new HashMap<>();
        final Map<String, String> foreTwist = new HashMap<>();
        final List<String> order = new ArrayList<>();

        Rig(Set<String> names) {
            for (var n : names) {
                if (SPINE.matcher(n).matches()) {
                    spine.add(n);
                }
            }
            spine.sort((a, b) -> {
                var x = Boolean.compare(a.startsWith("Bip"), b.startsWith("Bip"));
                return x != 0 ? x : a.compareTo(b);
            });
            if (spine.isEmpty()) {
                throw new IllegalArgumentException("no spine bones in " + names);
            }
            parent.put("UpBody", "AllBody");
            parent.put("UpperBody", "UpBody");
            var prev = "UpperBody";
            for (var s : spine) {
                parent.put(s, prev);
                prev = s;
            }
            top = prev;
            var girdle = names.contains("左肩P") ? "左肩P" : top;
            if (names.contains("左肩P")) {
                parent.put("左肩P", top);
            }
            parent.put("Arm", girdle);
            parent.put("AllHead", top);
            parent.put("Head", "AllHead");
            for (var pair : new String[][] {{"Left", "左"}, {"Right", "右"}}) {
                var side = pair[0];
                var jp = pair[1];
                var bip = "Bip001_" + side.charAt(0) + "_Clavicle";
                var clav = names.contains(bip) ? bip : jp + "肩";
                if (!names.contains(clav)) {
                    throw new IllegalArgumentException("no clavicle for " + side);
                }
                parent.put(clav, "Arm");
                var p = clav;
                if (names.contains(jp + "肩C")) {
                    parent.put(jp + "肩C", clav);
                    p = jp + "肩C";
                    helper.put(side, p);
                }
                parent.put(side + "Arm", p);
                p = side + "Arm";
                if (names.contains(jp + "腕捩")) {
                    parent.put(jp + "腕捩", p);
                    p = jp + "腕捩";
                    upperTwist.put(side, p);
                }
                parent.put(side + "ForeArm", p);
                p = side + "ForeArm";
                if (names.contains(jp + "手捩")) {
                    parent.put(jp + "手捩", p);
                    p = jp + "手捩";
                    foreTwist.put(side, p);
                }
                parent.put(side + "Hand", p);
                clavicle.put(side, clav);
            }
            var seen = new LinkedHashSet<String>();
            for (var b : parent.keySet()) {
                visit(b, seen);
            }
        }

        private void visit(String b, Set<String> seen) {
            if (seen.contains(b) || !parent.containsKey(b)) {
                return;
            }
            visit(parent.get(b), seen);
            seen.add(b);
            order.add(b);
        }

        /** World turns of the chain (missing locals: identity), from the pelvis frame. */
        Map<String, double[][]> world(Map<String, double[][]> local) {
            var n = local.values().iterator().next().length;
            var ident = repeat(IDENTITY, n);
            var w = new HashMap<String, double[][]>();
            for (var b : order) {
                var pw = w.getOrDefault(parent.get(b), ident);
                w.put(b, local.containsKey(b) ? RuleRig.mul(pw, local.get(b)) : pw);
            }
            return w;
        }
    }

    /** rig.local_from_values: clip values (degrees) as local turns on the standard bind. */
    private static double[][] localFromValues(String b, double[][] v) {
        var r = rest(b);
        var result = new double[v.length][];
        for (var i = 0; i < v.length; i++) {
            result[i] = RuleRig.euler(new double[] {r[0] + v[i][0] * SIGN[0] * DEGREES, r[1] + v[i][1] * SIGN[1] * DEGREES,
                r[2] + v[i][2] * SIGN[2] * DEGREES});
        }
        return result;
    }

    /** rig.values_from_local: local turns as clip values, the Euler branch nearest the previous key (degrees). */
    private static double[][] valuesFromLocal(String b, double[][] rot) {
        var r = rest(b);
        var out = new double[rot.length][];
        double[] last = null;
        for (var i = 0; i < rot.length; i++) {
            var e = RuleRig.toEuler(rot[i]);
            var options = new double[][] {e, {e[0] + Math.PI, Math.PI - e[1], e[2] + Math.PI}};
            var ref = last == null ? r : last;
            double[] pick = null;
            var best = Double.POSITIVE_INFINITY;
            for (var option : options) {
                var o = new double[3];
                for (var c = 0; c < 3; c++) {
                    o[c] = option[c] + 2 * Math.PI * Math.rint((ref[c] - option[c]) / (2 * Math.PI));
                }
                var d = Math.sqrt((o[0] - ref[0]) * (o[0] - ref[0]) + (o[1] - ref[1]) * (o[1] - ref[1])
                    + (o[2] - ref[2]) * (o[2] - ref[2]));
                if (d < best) {
                    best = d;
                    pick = o;
                }
            }
            out[i] = pick;
            last = pick;
        }
        var result = new double[rot.length][];
        for (var i = 0; i < rot.length; i++) {
            result[i] = new double[3];
            for (var c = 0; c < 3; c++) {
                result[i][c] = (out[i][c] - r[c]) * RADIANS * SIGN[c];
            }
        }
        return result;
    }

    // ---- gen.py ------------------------------------------------------------------------------------------------------

    private static double softMax(double x, double top, double knee) {
        var k = top - knee;
        return x <= k ? x : k + knee * StrictMath.tanh((x - k) / knee);
    }

    private static double softMin(double x, double low, double knee) {
        return -softMax(-x, -low, knee);
    }

    private static double clip(double x, double low, double high) {
        return Math.min(Math.max(x, low), high);
    }

    /** gen.between: the shortest turns from directions a to b (normalized, the quaternion normalized twice). */
    private static double[] turn(double[] a, double[] b) {
        var na = norm(a);
        var nb = norm(b);
        a = new double[] {a[0] / na, a[1] / na, a[2] / na};
        b = new double[] {b[0] / nb, b[1] / nb, b[2] / nb};
        var c = cross(a, b);
        var q = new double[] {c[0], c[1], c[2], 1 + (a[0] * b[0] + a[1] * b[1] + a[2] * b[2])};
        var n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        return fromQuat(new double[] {q[0] / n, q[1] / n, q[2] / n, q[3] / n});
    }

    /** gen.unit: v / max(|v|, 1e-12). */
    private static double[] unit(double[] v) {
        var n = Math.max(norm(v), 1e-12);
        return new double[] {v[0] / n, v[1] / n, v[2] / n};
    }

    private static double sagittal(double[] u) {
        return StrictMath.atan2(-u[2], -u[1]) * RADIANS;
    }

    /** gen.polar: elevation from down and azimuth (0 forward, 90 out, 180 back), degrees. */
    private static double[] polar(double[] u, double s) {
        return new double[] {StrictMath.acos(clip(-u[1], -1, 1)) * RADIANS, StrictMath.atan2(s * u[0], -u[2]) * RADIANS};
    }

    private static double[] fromPolar(double e, double a, double s) {
        e = e * DEGREES;
        a = a * DEGREES;
        return new double[] {s * StrictMath.sin(e) * StrictMath.sin(a), -StrictMath.cos(e),
            -StrictMath.sin(e) * StrictMath.cos(a)};
    }

    /** gen.limit_arm: the upper arm's soft range in the chest frame. */
    private static double[] limitArm(double[] u, double s) {
        var p = polar(u, s);
        var e = p[0];
        var a = p[1];
        var a2 = a;
        if (a < 0 && a >= -90) {
            a2 = -softMax(-a, CROSS, 10.0);
        } else if (a < -90) {
            a2 = -180.0 + softMax(a + 180.0, CROSS, 10.0);
        }
        var behind = Math.max(-StrictMath.cos(a2 * DEGREES), 1e-6);
        var top = Math.min(ELEV_FWD, StrictMath.atan(StrictMath.tan(EXT_MAX * DEGREES) / behind) * RADIANS);
        var e2 = softMax(e, top, KNEE);
        var out = e < 1.0 ? u : fromPolar(e2, a2, s);
        var sag = StrictMath.atan2(-out[2], -out[1]);
        var lat = StrictMath.atan2(s * out[0], StrictMath.hypot(out[1], out[2])) * RADIANS;
        lat = softMin(lat, MIN_OUT, 6.0) * DEGREES;
        return new double[] {s * StrictMath.sin(lat), -StrictMath.cos(lat) * StrictMath.cos(sag),
            -StrictMath.cos(lat) * StrictMath.sin(sag)};
    }

    /** The parameters per frame: chest lean and twist, per arm direction, hinge, flexion, roll, pronation. */
    private static final class Params {
        double[] lean;
        double[] twist;
        final Map<String, Arm> arms = new LinkedHashMap<>();
    }

    private static final class Arm {
        double[][] u;
        double[][] hinge;
        double[] flexSource;
        double[] roll;
        double[] flex;
        double[] pron;
    }

    /** gen.lean_twist: (lean, twist) of chest turns, intrinsic X then Y (degrees). */
    private static double[][] leanTwist(double[][] rot) {
        var lean = new double[rot.length];
        var twist = new double[rot.length];
        for (var i = 0; i < rot.length; i++) {
            var e = MotionRulesStageMath.toEulerIntrinsic(rot[i]);
            lean[i] = -(e[0] * RADIANS);
            twist[i] = -(e[1] * RADIANS);
        }
        return new double[][] {lean, twist};
    }

    /** gen.chest_rot: from_euler("XYZ", radians(-lean * a, -twist * b, 0)). */
    private static double[][] chestRot(double[] lean, double[] twist, double leanShare, double twistShare) {
        var result = new double[lean.length][];
        for (var i = 0; i < lean.length; i++) {
            result[i] = MotionRulesStageMath.eulerIntrinsic(new double[] {-lean[i] * leanShare * DEGREES,
                -twist[i] * twistShare * DEGREES, 0.0 * DEGREES});
        }
        return result;
    }

    private static double[][] applyAll(double[][] q, double[] v) {
        return MotionRulesStageMath.apply(q, v);
    }

    private static double[][] applyAll(double[][] q, double[][] v) {
        return MotionRulesStageMath.apply(q, v);
    }

    /** gen.clavicle: the collarbone's share of the arm's swing (protraction, lift), capped at 12 degrees. */
    private static double[][] clavicle(double[][] u, double s) {
        var result = new double[u.length][];
        for (var i = 0; i < u.length; i++) {
            var e = polar(u[i], s)[0];
            var pro = clip(CLAV_PROTRACT * sagittal(u[i]), -CLAV_CAP, CLAV_CAP);
            var lift = clip(CLAV_RAISE * Math.max(0.0, e - CLAV_FROM), 0.0, CLAV_CAP);
            var clav = RuleRig.fromRotvec(new double[] {0.0 * DEGREES, s * pro * DEGREES, s * lift * DEGREES});
            var mag = magnitude(clav);
            var scale = Math.min(1.0, CLAV_CAP * DEGREES / Math.max(mag, 1e-9));
            var rv = RuleRig.rotvec(clav);
            result[i] = RuleRig.fromRotvec(new double[] {rv[0] * scale, rv[1] * scale, rv[2] * scale});
        }
        return result;
    }

    /** gen.upper_roll: the upper arm's roll (degrees, + internal) putting the elbow hinge on the source's plane. */
    private static double[] upperRoll(double[][] u, double[][] hinge, double[] flexSource, double[][] clav,
        double[][] rest, double s) {
        var n = u.length;
        var roll = new double[n];
        var ok = new boolean[n];
        var w = new double[n];
        for (var i = 0; i < n; i++) {
            var target = RuleRig.apply(RuleRig.inv(clav[i]), u[i]);
            var swing = turn(RuleRig.apply(rest[i], DOWN), target);
            var h0 = RuleRig.apply(RuleRig.mul(RuleRig.mul(clav[i], swing), rest[i]), new double[] {1.0, 0.0, 0.0});
            var along = dot(hinge[i], u[i]);
            var ht = new double[] {hinge[i][0] - u[i][0] * along, hinge[i][1] - u[i][1] * along,
                hinge[i][2] - u[i][2] * along};
            ok[i] = norm(ht) > 1e-6;
            ht = unit(ht);
            var axis = new double[] {-u[i][0], -u[i][1], -u[i][2]};
            var ang = StrictMath.atan2(dot(axis, cross(h0, ht)), dot(h0, ht)) * RADIANS;
            ang = ok[i] ? ang : 0.0;
            w[i] = clip((flexSource[i] - 8.0) / 20.0, 0, 1) * (ok[i] ? 1 : 0);
            roll[i] = s * ang;
        }
        var radians = new double[n][1];
        for (var i = 0; i < n; i++) {
            radians[i][0] = roll[i] * DEGREES;
        }
        radians = RuleRig.unwrap(radians);
        for (var i = 0; i < n; i++) {
            roll[i] = radians[i][0] * RADIANS;
        }
        var most = Double.NEGATIVE_INFINITY;
        for (var x : w) {
            most = Math.max(most, x);
        }
        if (most > 0) {
            var goodIdx = new ArrayList<Double>();
            var goodRoll = new ArrayList<Double>();
            for (var i = 0; i < n; i++) {
                if (w[i] > 0.5) {
                    goodIdx.add((double)i);
                    goodRoll.add(roll[i]);
                }
            }
            if (!goodIdx.isEmpty()) {
                var xp = goodIdx.stream().mapToDouble(Double::doubleValue).toArray();
                var fp = goodRoll.stream().mapToDouble(Double::doubleValue).toArray();
                for (var i = 0; i < n; i++) {
                    var filled = RuleRig.interp(i, xp, fp);
                    roll[i] = w[i] * roll[i] + (1 - w[i]) * filled;
                }
            }
        }
        for (var i = 0; i < n; i++) {
            roll[i] = softMax(softMin(roll[i], -ROLL_MAX, KNEE), ROLL_MAX, KNEE);
        }
        return roll;
    }

    /** gen.forearm_dirs for one frame and roll: the forearm's direction in the chest frame. */
    private static double[] forearm(double[] base, double roll, double flex, double s) {
        var turn = RuleRig.fromRotvec(new double[] {0, s * (roll * DEGREES), 0});
        var bend = RuleRig.fromRotvec(new double[] {flex * DEGREES, 0, 0});
        return RuleRig.apply(RuleRig.mul(RuleRig.mul(base, turn), bend), DOWN);
    }

    /** gen.clear_hip: the least extra roll (2 degree steps) keeping a hanging forearm from pointing into the hip. */
    private static double[] clearHip(Arm a, double[][] clav, double[][] rest, double s) {
        var n = a.u.length;
        var offsets = new double[41];
        for (var k = 0; k < offsets.length; k++) {
            offsets[k] = -40.0 + k * 2.0;
        }
        var picked = new double[n];
        for (var i = 0; i < n; i++) {
            var u = unit(a.u[i]);
            var swing = turn(RuleRig.apply(rest[i], DOWN), RuleRig.apply(RuleRig.inv(clav[i]), u));
            var base = RuleRig.mul(RuleRig.mul(clav[i], swing), rest[i]);
            var best = Double.POSITIVE_INFINITY;
            var pick = 0;
            for (var k = 0; k < offsets.length; k++) {
                var cand = softMax(softMin(a.roll[i] + offsets[k], -ROLL_MAX, KNEE), ROLL_MAX, KNEE);
                var v = forearm(base, cand, a.flex[i], s);
                var inward = -s * v[0];
                var low = v[1] < -0.5;
                var good = !low || inward <= FORE_IN;
                var cost = (good ? Math.abs(offsets[k]) : 1e9) + (good ? 0 : inward * 100);
                if (cost < best) {
                    best = cost;
                    pick = k;
                }
            }
            picked[i] = offsets[pick];
        }
        var shift = gaussian(picked, 1.5, true);
        var result = new double[n];
        for (var i = 0; i < n; i++) {
            result[i] = softMax(softMin(a.roll[i] + shift[i], -ROLL_MAX, KNEE), ROLL_MAX, KNEE);
        }
        return result;
    }

    /** gen.build: the parameters per frame from the source's world pose. */
    private static Params build(Rig rg, Map<String, double[][]> w0) {
        var p = new Params();
        var lt = leanTwist(w0.get(rg.top));
        p.lean = lt[0];
        var n = p.lean.length;
        var left = applyAll(w0.get("LeftArm"), DOWN);
        var right = applyAll(w0.get("RightArm"), DOWN);
        var twist = new double[n];
        for (var i = 0; i < n; i++) {
            twist[i] = softMax(softMin(TWIST_GAIN * (sagittal(left[i]) - sagittal(right[i])), -TWIST_MAX, 6.0),
                TWIST_MAX, 6.0);
        }
        p.twist = gaussian(twist, 2.0, true);
        var t = chestRot(p.lean, p.twist, 1.0, 1.0);
        for (var side : SIDES) {
            var s = side.equals("Right") ? 1.0 : -1.0;
            var a = new Arm();
            var tInv = RuleRig.inv(t);
            var u = applyAll(tInv, applyAll(w0.get(side + "Arm"), DOWN));
            var v = applyAll(tInv, applyAll(w0.get(side + "ForeArm"), DOWN));
            a.flexSource = new double[n];
            a.hinge = new double[n][];
            a.u = new double[n][];
            for (var i = 0; i < n; i++) {
                a.flexSource[i] = StrictMath.acos(clip(u[i][0] * v[i][0] + u[i][1] * v[i][1] + u[i][2] * v[i][2],
                    -1, 1)) * RADIANS;
                a.hinge[i] = unit(cross(u[i], v[i]));
                a.u[i] = limitArm(u[i], s);
            }
            var clav = clavicle(a.u, s);
            var rest = repeat(RuleRig.euler(rest(side + "Arm")), n);
            a.roll = upperRoll(a.u, a.hinge, a.flexSource, clav, rest, s);
            a.flex = new double[n];
            for (var i = 0; i < n; i++) {
                a.flex[i] = softMax(softMin(a.flexSource[i], FLEX_MIN, 10.0), FLEX_MAX, 10.0);
            }
            a.roll = clearHip(a, clav, rest, s);
            a.pron = new double[n];
            for (var i = 0; i < n; i++) {
                var e = polar(a.u[i], s)[0];
                a.pron[i] = clip(PRON_BASE + PRON_GAIN * Math.max(0.0, e - 20.0), 0, PRON_MAX);
            }
            p.arms.put(side, a);
        }
        return p;
    }

    /** gen.solve: the local turns from the parameters. */
    private static Map<String, double[][]> solve(Rig rg, Params p, double[] times) {
        var n = times.length;
        var ident = repeat(IDENTITY, n);
        var t = chestRot(p.lean, p.twist, 1.0, 1.0);
        var up = chestRot(p.lean, p.twist, UP_LEAN, UP_TWIST);
        var loc = new LinkedHashMap<String, double[][]>();
        loc.put("UpBody", up);
        loc.put("UpperBody", ident);
        loc.put("Arm", ident);
        for (var sp : rg.spine) {
            loc.put(sp, share(RuleRig.mul(RuleRig.inv(up), t), 1.0 / rg.spine.size()));
        }
        var pitch = new double[n][];
        for (var i = 0; i < n; i++) {
            pitch[i] = RuleRig.euler(new double[] {-HEAD_PITCH * DEGREES, 0.0 * DEGREES, 0.0 * DEGREES});
        }
        var back = RuleRig.mul(RuleRig.inv(t), pitch);
        loc.put("AllHead", share(back, NECK_SHARE));
        loc.put("Head", share(back, 1 - NECK_SHARE));
        if (rg.parent.containsKey("左肩P")) {
            loc.put("左肩P", ident);
        }
        for (var side : SIDES) {
            var s = side.equals("Right") ? 1.0 : -1.0;
            var a = p.arms.get(side);
            var u = new double[n][];
            for (var i = 0; i < n; i++) {
                u[i] = unit(a.u[i]);
            }
            var clav = clavicle(u, s);
            loc.put(rg.clavicle.get(side), clav);
            if (rg.helper.containsKey(side)) {
                loc.put(rg.helper.get(side), ident);
            }
            var restArm = RuleRig.euler(rest(side + "Arm"));
            var upper = new double[n][];
            var fore = new double[n][];
            var half = new double[n][];
            for (var i = 0; i < n; i++) {
                var swing = turn(RuleRig.apply(restArm, DOWN), RuleRig.apply(RuleRig.inv(clav[i]), u[i]));
                upper[i] = RuleRig.mul(RuleRig.mul(swing, restArm), RuleRig.fromRotvec(new double[] {0.0,
                    s * (a.roll[i] * DEGREES), 0.0}));
                half[i] = RuleRig.fromRotvec(new double[] {0.0, s * (a.pron[i] * DEGREES) / 2, 0.0});
                fore[i] = RuleRig.mul(RuleRig.fromRotvec(new double[] {a.flex[i] * DEGREES, 0.0, 0.0}), half[i]);
            }
            loc.put(side + "Arm", upper);
            if (rg.upperTwist.containsKey(side)) {
                loc.put(rg.upperTwist.get(side), ident);
            }
            loc.put(side + "ForeArm", fore);
            if (rg.foreTwist.containsKey(side)) {
                loc.put(rg.foreTwist.get(side), ident);
            }
            loc.put(side + "Hand", half);
        }
        var w = rg.world(loc);
        var dt = times[1] - times[0];
        var k = 1 - StrictMath.exp(-dt / WRIST_TAU);
        for (var side : SIDES) {
            var s = side.equals("Right") ? 1.0 : -1.0;
            var fore = w.get(side + "ForeArm");
            var lag = new double[n][];
            lag[0] = fore[0];
            for (var i = 1; i < n; i++) {
                var rv = RuleRig.rotvec(RuleRig.mul(RuleRig.inv(lag[i - 1]), fore[i]));
                lag[i] = RuleRig.mul(lag[i - 1], RuleRig.fromRotvec(new double[] {k * rv[0], k * rv[1], k * rv[2]}));
            }
            var pron = p.arms.get(side).pron;
            var hand = new double[n][];
            for (var i = 0; i < n; i++) {
                var rel = RuleRig.rotvec(RuleRig.mul(RuleRig.inv(fore[i]), lag[i]));
                var wf = WRIST_BASE + clip(WRIST_GAIN * ((-s * rel[2]) * RADIANS), -WRIST_LAG, WRIST_LAG);
                var half = RuleRig.fromRotvec(new double[] {0.0, s * (pron[i] * DEGREES) / 2, 0.0});
                hand[i] = RuleRig.mul(half, RuleRig.fromRotvec(new double[] {0.0, 0.0, -s * (wf * DEGREES)}));
            }
            loc.put(side + "Hand", hand);
        }
        return loc;
    }

    /** gen.arm_steps: per sample the largest world turn of an arm bone over 1/30 s (two 60 Hz samples), degrees. */
    private static double[] armSteps(Rig rg, Map<String, double[][]> loc) {
        var w = rg.world(loc);
        var n = loc.values().iterator().next().length;
        var st = new double[n];
        for (var side : SIDES) {
            for (var part : new String[] {"Arm", "ForeArm", "Hand"}) {
                var b = w.get(side + part);
                for (var i = 0; i + 2 < n; i++) {
                    var a = magnitude(RuleRig.mul(RuleRig.inv(b[i]), b[i + 2])) * RADIANS;
                    st[i + 2] = Math.max(st[i + 2], a);
                    st[i] = Math.max(st[i], a);
                }
            }
        }
        return st;
    }

    private static double[] smoothWhere(double[] x, boolean[] mask) {
        var any = false;
        for (var m : mask) {
            any |= m;
        }
        if (!any) {
            return x;
        }
        var y = gaussian(x, 1.5, true);
        var out = x.clone();
        for (var i = 0; i < x.length; i++) {
            if (mask[i]) {
                out[i] = y[i];
            }
        }
        return out;
    }

    private static double[][] smoothWhere(double[][] x, boolean[] mask) {
        var any = false;
        for (var m : mask) {
            any |= m;
        }
        if (!any) {
            return x;
        }
        var out = new double[x.length][];
        for (var i = 0; i < x.length; i++) {
            out[i] = x[i].clone();
        }
        for (var c = 0; c < x[0].length; c++) {
            var column = new double[x.length];
            for (var i = 0; i < x.length; i++) {
                column[i] = x[i][c];
            }
            var y = gaussian(column, 1.5, true);
            for (var i = 0; i < x.length; i++) {
                if (mask[i]) {
                    out[i][c] = y[i];
                }
            }
        }
        return out;
    }

    /** gen.settle: the arm parameters smoothed locally until every 1/30 s arm turn is at most 23 degrees. */
    private static Map<String, double[][]> settle(Rig rg, Params p, double[] times) {
        for (var it = 0; it < 80; it++) {
            var loc = solve(rg, p, times);
            var st = armSteps(rg, loc);
            var n = st.length;
            var bad = new boolean[n];
            var anyBad = false;
            for (var i = 0; i < n; i++) {
                bad[i] = st[i] > STEP_MAX;
                anyBad |= bad[i];
            }
            if (!anyBad) {
                return loc;
            }
            var mask = new boolean[n];
            for (var i = 0; i < n; i++) {
                for (var j = Math.max(0, i - 3); j <= Math.min(n - 1, i + 3); j++) {
                    mask[i] |= bad[j];
                }
            }
            if (it >= 40) {
                p.lean = smoothWhere(p.lean, mask);
                p.twist = smoothWhere(p.twist, mask);
            }
            for (var a : p.arms.values()) {
                var u = smoothWhere(a.u, mask);
                a.u = new double[u.length][];
                for (var i = 0; i < u.length; i++) {
                    a.u[i] = unit(u[i]);
                }
                a.roll = smoothWhere(a.roll, mask);
                a.flex = smoothWhere(a.flex, mask);
                a.pron = smoothWhere(a.pron, mask);
            }
        }
        throw new IllegalStateException("could not bring the arm turns under 23 deg per 1/30 s");
    }

    /** gen.track: clip values (4 decimals, a negative zero made positive) under "%.6f" times. */
    private static MotionRulesStageJump.Channel track(String bone, double[][] rot, double[] times) {
        var vals = valuesFromLocal(bone, rot);
        var keys = new ArrayList<String>();
        var values = new ArrayList<double[]>();
        for (var i = 0; i < times.length; i++) {
            keys.add(MotionRules.fixed(times[i], 6));
            values.add(new double[] {MotionRules.round(vals[i][0], 4) + 0.0, MotionRules.round(vals[i][1], 4) + 0.0,
                MotionRules.round(vals[i][2], 4) + 0.0});
        }
        return new MotionRulesStageJump.Channel(keys, values, false);
    }

    /** gen.write: the clip's rotation channels of the bones solved (only: those), identity as [0, 0, 0]. */
    private static void write(MotionRulesStageJump.Clip clip, Map<String, double[][]> loc, double[] times,
        @Nullable Set<String> only) {
        for (var entry : clip.bones.entrySet()) {
            var b = entry.getKey();
            if (!loc.containsKey(b) || entry.getValue() == null || only != null && !only.contains(b)) {
                continue;
            }
            var rot = loc.get(b);
            var still = true;
            for (var q : rot) {
                still &= Math.abs(magnitude(q)) <= 1e-9;
            }
            entry.setValue(still ? MotionRulesStageJump.Channel.zero() : track(b, rot, times));
        }
    }

    /** A solved pair: its rig, local turns and key times. */
    private record Solved(Rig rig, Map<String, double[][]> loc, double[] times) {}

    /** gen.generate: the pair's source world pose (the arms clip's keys first), its parameters settled. */
    private static Solved generate(MotionRulesStageJump.Clip body, MotionRulesStageJump.Clip arms) {
        var names = new LinkedHashSet<>(body.bones.keySet());
        names.addAll(arms.bones.keySet());
        var rg = new Rig(names);
        var count = (int)Math.rint(arms.length * FPS_KEYS) + 1;
        var times = MotionRulesStageMath.linspace(arms.length, count);
        for (var i = 0; i < times.length; i++) {
            times[i] = RuleRig.round(times[i], 6);
        }
        var local = new HashMap<String, double[][]>();
        for (var b : rg.order) {
            for (var clip : new MotionRulesStageJump.Clip[] {arms, body}) {
                var channel = clip.bones.get(b);
                if (channel != null) {
                    local.put(b, localFromValues(b, channel.at(times)));
                    break;
                }
            }
        }
        var w0 = rg.world(local);
        return new Solved(rg, settle(rg, build(rg, w0), times), times);
    }

    /** gen.ease_into: every bone's local turn into target's over the last span seconds (smoothstep), widened as needed. */
    private static Map<String, double[][]> easeInto(Rig rg, Map<String, double[][]> loc, double[] times,
        Map<String, double[][]> target, double span) {
        var n = times.length;
        var end = times[n - 1];
        while (true) {
            var w = new double[n];
            for (var i = 0; i < n; i++) {
                var x = clip((times[i] - (end - span)) / span, 0, 1);
                w[i] = x * x * (3 - 2 * x);
            }
            var out = new LinkedHashMap<String, double[][]>();
            for (var entry : loc.entrySet()) {
                var rot = entry.getValue();
                var goal = target.getOrDefault(entry.getKey(), repeat(IDENTITY, n));
                var eased = new double[n][];
                for (var i = 0; i < n; i++) {
                    var rv = RuleRig.rotvec(RuleRig.mul(RuleRig.inv(rot[i]), goal[i]));
                    eased[i] = RuleRig.mul(rot[i], RuleRig.fromRotvec(new double[] {rv[0] * w[i], rv[1] * w[i],
                        rv[2] * w[i]}));
                }
                out.put(entry.getKey(), eased);
            }
            var most = Double.NEGATIVE_INFINITY;
            for (var x : armSteps(rg, out)) {
                most = Math.max(most, x);
            }
            if (most <= STEP_MAX || span >= end) {
                return out;
            }
            span = Math.min(end, span + 1 / FPS_KEYS);
        }
    }

    /** gen.rewrite's pairs: the body (or legs) clip and the arms clip solved together. */
    private static final String[][] PAIRS = {{"stage:plain_jump_body", "stage:plain_jump_arms"},
        {"stage:fall", "stage:fall_arms"}, {"stage:jump_up", "stage:jump_arms"}};

    /**
     * Whether {@link #rewrite} can build its standard bind (rig.Rig) for the clips: every pair is there and keys a
     * spine bone of the Bip001 or MMD rig ({@link #SPINE}) and both collarbones (Bip001_L/R_Clavicle or 左肩/右肩). The
     * importer maps other rigs too (VRoid's J_Bip_*, Mixamo, Valve, Unity names): their jump clips stay as retargeted,
     * where the rewrite threw and failed the whole model's conversion.
     */
    static boolean fits(Map<String, MotionRulesStageJump.Clip> anims) {
        for (var pair : PAIRS) {
            var body = anims.get(pair[0]);
            var arms = anims.get(pair[1]);
            if (body == null || arms == null) {
                return false;
            }
            var names = new LinkedHashSet<>(body.bones.keySet());
            names.addAll(arms.bones.keySet());
            if (names.stream().noneMatch(n -> SPINE.matcher(n).matches())) {
                return false;
            }
            for (var side : new String[][] {{"L", "左"}, {"R", "右"}}) {
                if (!names.contains("Bip001_" + side[0] + "_Clavicle") && !names.contains(side[1] + "肩")) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * gen.rewrite: the plain jump pair (torso, head and arms; the body's legs and feet stay), stage:fall_arms, and
     * stage:jump_arms, whose last 0.1 s eases into the new stage:fall_arms' first frame. Only for clips that
     * {@link #fits}.
     */
    static void rewrite(Map<String, MotionRulesStageJump.Clip> anims) {
        var plain = generate(anims.get("stage:plain_jump_body"), anims.get("stage:plain_jump_arms"));
        write(anims.get("stage:plain_jump_arms"), plain.loc(), plain.times(), null);
        var torso = new LinkedHashSet<>(List.of("UpBody", "AllHead", "Head"));
        torso.addAll(plain.rig().spine);
        write(anims.get("stage:plain_jump_body"), plain.loc(), plain.times(), torso);
        var fall = generate(anims.get("stage:fall"), anims.get("stage:fall_arms"));
        write(anims.get("stage:fall_arms"), fall.loc(), fall.times(), null);
        var jump = generate(anims.get("stage:jump_up"), anims.get("stage:jump_arms"));
        var target = new HashMap<String, double[][]>();
        for (var b : jump.loc().keySet()) {
            if (fall.loc().containsKey(b)) {
                target.put(b, repeat(fall.loc().get(b)[0], jump.times().length));
            }
        }
        write(anims.get("stage:jump_arms"), easeInto(jump.rig(), jump.loc(), jump.times(), target, 0.1),
            jump.times(), null);
    }

    // ---- scipy.ndimage.gaussian_filter1d -------------------------------------------------------------------------------

    /**
     * scipy.ndimage.gaussian_filter1d(x, sigma) (truncate 4): the normalized kernel exp(-0.5 / sigma^2 * k^2) applied
     * as the symmetric correlation does (center, then each outer pair inward), the line extended with its edge values
     * (nearest) or mirrored (reflect, d c b a | a b c d).
     */
    static double[] gaussian(double[] x, double sigma, boolean nearest) {
        var radius = (int)(4.0 * sigma + 0.5);
        var sigma2 = sigma * sigma;
        var phi = new double[2 * radius + 1];
        for (var i = 0; i < phi.length; i++) {
            var k = (long)(i - radius);
            phi[i] = StrictMath.exp(-0.5 / sigma2 * (double)(k * k));
        }
        var sum = pairwiseSum(phi);
        for (var i = 0; i < phi.length; i++) {
            phi[i] = phi[i] / sum;
        }
        var n = x.length;
        var out = new double[n];
        for (var i = 0; i < n; i++) {
            var acc = at(x, i, nearest) * phi[radius];
            for (var jj = -radius; jj < 0; jj++) {
                acc += (at(x, i + jj, nearest) + at(x, i - jj, nearest)) * phi[radius + jj];
            }
            out[i] = acc;
        }
        return out;
    }

    private static double at(double[] x, int i, boolean nearest) {
        var n = x.length;
        if (i >= 0 && i < n) {
            return x[i];
        }
        if (nearest) {
            return x[i < 0 ? 0 : n - 1];
        }
        // reflect: half-sample symmetric, periodic over 2n
        var period = 2 * n;
        var k = Math.floorMod(i, period);
        return x[k < n ? k : period - 1 - k];
    }

    /** NumPy's pairwise sum of a short float array (eight partial sums from eight values on, as numpy adds). */
    private static double pairwiseSum(double[] a) {
        var n = a.length;
        if (n < 8) {
            var res = 0.0;
            for (var v : a) {
                res += v;
            }
            return res;
        }
        var r = new double[8];
        System.arraycopy(a, 0, r, 0, 8);
        var i = 8;
        for (; i < n - (n % 8); i += 8) {
            for (var j = 0; j < 8; j++) {
                r[j] += a[i + j];
            }
        }
        var res = ((r[0] + r[1]) + (r[2] + r[3])) + ((r[4] + r[5]) + (r[6] + r[7]));
        for (; i < n; i++) {
            res += a[i];
        }
        return res;
    }
}
