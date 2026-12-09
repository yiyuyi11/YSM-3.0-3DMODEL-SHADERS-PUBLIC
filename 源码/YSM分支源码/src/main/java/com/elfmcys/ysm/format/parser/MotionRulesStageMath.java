package com.elfmcys.ysm.format.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The SciPy / NumPy geometry of the stage clip rules ({@link MotionRulesStage}, {@link MotionRulesStageJump}) that
 * {@link RuleRig} keeps private or lacks, in the same conventions: rotations are quaternions (x, y, z, w) composed and
 * normalized as SciPy's Rotation does, Euler angles in the scripts' axes (YSM's x and y negated, {@link #SIGN}).
 */
final class MotionRulesStageMath {
    /** The scripts' axes against YSM's: x and y turn the other way. */
    static final double[] SIGN = {-1, -1, 1};
    static final double[] IDENTITY = {0, 0, 0, 1};
    static final double DEGREES = Math.PI / 180.0;
    static final double RADIANS = 180.0 / Math.PI;

    private MotionRulesStageMath() {}

    // ---- vectors -----------------------------------------------------------------------------------------------------

    static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    static double norm(double[] v) {
        return Math.sqrt(dot(v, v));
    }

    static double[] unit(double[] v) {
        var n = norm(v);
        return new double[] {v[0] / n, v[1] / n, v[2] / n};
    }

    static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    static double[] minus(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    static double[] plus(double[] a, double[] b) {
        return new double[] {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    static double[] times(double[] v, double s) {
        return new double[] {v[0] * s, v[1] * s, v[2] * s};
    }

    // ---- rotations ---------------------------------------------------------------------------------------------------

    /** Rotation.from_quat (normalized). */
    static double[] fromQuat(double[] q) {
        var n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        return new double[] {q[0] / n, q[1] / n, q[2] / n, q[3] / n};
    }

    /** Rotation.magnitude (radians). */
    static double magnitude(double[] q) {
        return 2 * StrictMath.atan2(Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2]), Math.abs(q[3]));
    }

    /** Rotation.from_rotvec of a vector scaled (frac: a share of a turn). */
    static double[] share(double[] q, double share) {
        return RuleRig.fromRotvec(times(RuleRig.rotvec(q), share));
    }

    static double[][] share(double[][] q, double share) {
        var result = new double[q.length][];
        for (var i = 0; i < q.length; i++) {
            result[i] = share(q[i], share);
        }
        return result;
    }

    /** Rotation.from_euler("xyz", angles in degrees) of YSM degrees on a rest (rest + deg2rad(v * sign)). */
    static double[] local(double[] restEuler, double[] degrees) {
        return RuleRig.euler(new double[] {restEuler[0] + degrees[0] * SIGN[0] * DEGREES,
            restEuler[1] + degrees[1] * SIGN[1] * DEGREES, restEuler[2] + degrees[2] * SIGN[2] * DEGREES});
    }

    /** Rotation.from_euler("XYZ", angles) (intrinsic, radians): x * y * z, unnormalized as SciPy composes it. */
    static double[] eulerIntrinsic(double[] angles) {
        var x = elementary(0, angles[0]);
        var y = elementary(1, angles[1]);
        var z = elementary(2, angles[2]);
        return compose(compose(x, y), z);
    }

    private static double[] elementary(int axis, double angle) {
        var q = new double[] {0, 0, 0, StrictMath.cos(angle / 2.0)};
        q[axis] = StrictMath.sin(angle / 2.0);
        return q;
    }

    private static double[] compose(double[] p, double[] q) {
        var cx = p[1] * q[2] - p[2] * q[1];
        var cy = p[2] * q[0] - p[0] * q[2];
        var cz = p[0] * q[1] - p[1] * q[0];
        return new double[] {p[3] * q[0] + q[3] * p[0] + cx, p[3] * q[1] + q[3] * p[1] + cy,
            p[3] * q[2] + q[3] * p[2] + cz, p[3] * q[3] - p[0] * q[0] - p[1] * q[1] - p[2] * q[2]};
    }

    /** Rotation.as_euler("XYZ") (intrinsic, radians): Bernardes-Viollet on the reversed sequence, angles swapped. */
    static double[] toEulerIntrinsic(double[] q) {
        // seq "zyx": i = 2, j = 1, k = 0, sign = -1 (Tait-Bryan)
        var a = q[3] - q[1];
        var b = q[2] - q[0];
        var c = q[1] + q[3];
        var d = -q[0] - q[2];
        var angles = new double[3];
        angles[1] = 2 * StrictMath.atan2(StrictMath.hypot(c, d), StrictMath.hypot(a, b));
        var halfSum = StrictMath.atan2(b, a);
        var halfDiff = StrictMath.atan2(d, c);
        if (Math.abs(angles[1]) <= 1e-7) {
            angles[0] = 2 * halfSum;
            angles[2] = 0;
        } else if (Math.abs(angles[1] - Math.PI) <= 1e-7) {
            angles[0] = 2 * halfDiff;
            angles[2] = 0;
        } else {
            angles[0] = halfSum - halfDiff;
            angles[2] = halfSum + halfDiff;
        }
        angles[2] *= -1;
        angles[1] -= Math.PI / 2;
        var swap = angles[0];
        angles[0] = angles[2];
        angles[2] = swap;
        for (var i = 0; i < 3; i++) {
            if (angles[i] < -Math.PI) {
                angles[i] += 2 * Math.PI;
            } else if (angles[i] > Math.PI) {
                angles[i] -= 2 * Math.PI;
            }
        }
        return angles;
    }

    /** stage_motion.between: the shortest turn from a's direction to b's (half a turn about a x z when opposite). */
    static double[] between(double[] a, double[] b) {
        a = unit(a);
        b = unit(b);
        var c = cross(a, b);
        var q = new double[] {c[0], c[1], c[2], 1 + dot(a, b)};
        var n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n < 1e-6) {
            var axis = unit(cross(a, new double[] {0, 0, 1}));
            return RuleRig.fromRotvec(times(axis, Math.PI));
        }
        return fromQuat(new double[] {q[0] / n, q[1] / n, q[2] / n, q[3] / n});
    }

    /** hinged_jump_geometry.basis: the frame with y against the bone and x the axis made orthogonal to it. */
    static double[] basis(double[] axis, double[] bone) {
        var length = norm(bone);
        var y = new double[] {-bone[0] / length, -bone[1] / length, -bone[2] / length};
        var along = dot(axis, y);
        var x = new double[] {axis[0] - y[0] * along, axis[1] - y[1] * along, axis[2] - y[2] * along};
        var size = norm(x);
        x = new double[] {x[0] / size, x[1] / size, x[2] / size};
        var z = cross(x, y);
        return fromMatrix(new double[][] {{x[0], y[0], z[0]}, {x[1], y[1], z[1]}, {x[2], y[2], z[2]}});
    }

    /** Rotation.from_matrix of a rotation matrix. */
    static double[] fromMatrix(double[][] m) {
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
        return fromQuat(q);
    }

    /** The quaternion's rotation matrix (Rotation.as_matrix). */
    static double[][] matrix(double[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        double x2 = x * x, y2 = y * y, z2 = z * z, w2 = w * w;
        double xy = x * y, zw = z * w, xz = x * z, yw = y * w, yz = y * z, xw = x * w;
        return new double[][] {{x2 - y2 - z2 + w2, 2 * (xy - zw), 2 * (xz + yw)},
            {2 * (xy + zw), -x2 + y2 - z2 + w2, 2 * (yz - xw)}, {2 * (xz - yw), 2 * (yz + xw), -x2 - y2 + z2 + w2}};
    }

    // ---- many at once ------------------------------------------------------------------------------------------------

    static double[][] apply(double[][] q, double[] v) {
        var result = new double[q.length][];
        for (var i = 0; i < q.length; i++) {
            result[i] = RuleRig.apply(q[i], v);
        }
        return result;
    }

    static double[][] apply(double[][] q, double[][] v) {
        var n = Math.max(q.length, v.length);
        var result = new double[n][];
        for (var i = 0; i < n; i++) {
            result[i] = RuleRig.apply(q[q.length == 1 ? 0 : i], v[v.length == 1 ? 0 : i]);
        }
        return result;
    }

    static double[][] mul(double[][]... chain) {
        var result = chain[0];
        for (var i = 1; i < chain.length; i++) {
            result = RuleRig.mul(result, chain[i]);
        }
        return result;
    }

    static double[][] one(double[] q) {
        return new double[][] {q};
    }

    /** n rows of the same rotation (a Rotation repeated, R.concatenate([r] * n)). */
    static double[][] repeat(double[] q, int n) {
        var result = new double[n][];
        for (var i = 0; i < n; i++) {
            result[i] = q;
        }
        return result;
    }

    // ---- the scripts' rig helpers (handed.py) ------------------------------------------------------------------------

    /** handed.setup's world: a bone's turn in the posed chain (pose), rest below the posed ones. */
    static double[][] world(String j, Map<String, RuleRig.Joint> sk, Map<String, double[][]> pose) {
        var known = pose.get(j);
        if (known != null) {
            return known;
        }
        var joint = sk.get(j);
        if (joint == null) {
            return one(IDENTITY);
        }
        return RuleRig.mul(world(joint.parent(), sk, pose), one(joint.rest()));
    }

    /** handed.effective: the vector from a bone's pivot to a descendant's, through bind-posed helper bones. */
    static double[] effective(Map<String, RuleRig.Joint> sk, String b, String child) {
        var v = sk.get(child).pivot().clone();
        for (var par = sk.get(child).parent(); !par.equals(b); par = sk.get(par).parent()) {
            var joint = sk.get(par);
            v = plus(joint.pivot(), RuleRig.apply(joint.rest(), minus(v, joint.pivot())));
        }
        return minus(v, sk.get(b).pivot());
    }

    /** handed.angles: local turns as unwrapped Euler degrees from the rest, the first key within half a turn. */
    static double[][] angles(double[][] local, double[] restEuler) {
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

    /** A clip's rotation keys (degrees) as local turns on the rest, one per key (rest + deg2rad(v * sign)). */
    static double[][] locals(double[] restEuler, List<double[]> values) {
        var result = new double[values.size()][];
        for (var i = 0; i < result.length; i++) {
            result[i] = local(restEuler, values.get(i));
        }
        return result;
    }

    /** NumPy round to 3 decimals of every value. */
    static List<double[]> round3(double[][] rows) {
        var result = new ArrayList<double[]>(rows.length);
        for (var row : rows) {
            result.add(new double[] {RuleRig.round(row[0], 3), RuleRig.round(row[1], 3), RuleRig.round(row[2], 3)});
        }
        return result;
    }

    /** numpy.linspace(0, length, n) ("%.6f" key times when written). */
    static double[] linspace(double length, int n) {
        var result = new double[n];
        var step = length / (n - 1);
        for (var i = 0; i < n; i++) {
            result[i] = i * step;
        }
        result[n - 1] = length;
        return result;
    }
}
