package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Key jumps in the rule clips' rotation tracks that YSM's linear Euler blend plays as a spin or a one-key twitch,
 * removed after the rules ran ({@link MotionRules#clips}). Between two plain keys ([x, y, z] of numbers; keys with
 * pre / post or Molang are left alone and break the scan):
 * <ul>
 * <li>Wrap: a component jumps by over 90 degrees while the orientation turns under 45 (the Euler form flipped, e.g.
 * near the y = 90 pole, or a 360 step). The key becomes pre / post: reached in the equivalent form nearest the
 * previous key, left in its own, so its values for the following keys and the next clip stay as they were.</li>
 * <li>Spike: one key turns at least 60 degrees from both neighbours, which are within half that turn of each other
 * (a thumb or leg flipping out and back within two keys). The key takes the neighbours' blend at its time.</li>
 * </ul>
 * A track keeps its keys if the fix would raise its largest Euler step per 30 fps frame. New values are rounded to 4
 * places.
 */
final class RuleKeyJumps {
    private static final double WRAP_JUMP = 90;
    private static final double WRAP_TURN = 45;
    private static final double SPIKE_TURN = 60;

    private RuleKeyJumps() {
    }

    /** The clip with its rotation tracks fixed: a changed deep copy, or the clip itself when nothing changes. */
    static JsonObject fix(JsonObject clip) {
        if (!(clip.get("bones") instanceof JsonObject bones)) {
            return clip;
        }
        JsonObject copy = null;
        for (Map.Entry<String, JsonElement> bone : bones.entrySet()) {
            if (!(bone.getValue() instanceof JsonObject channels) || !(channels.get("rotation") instanceof JsonObject track)) {
                continue;
            }
            var fixed = fixTrack(track);
            if (fixed != null) {
                if (copy == null) {
                    copy = clip.deepCopy();
                }
                copy.getAsJsonObject("bones").getAsJsonObject(bone.getKey()).add("rotation", fixed);
            }
        }
        return copy == null ? clip : copy;
    }

    /** The fixed track, or null when it keeps its keys. */
    private static JsonObject fixTrack(JsonObject track) {
        var keys = new ArrayList<>(track.keySet());
        if (keys.size() < 2) {
            return null;
        }
        keys.sort(Comparator.comparingDouble(Double::parseDouble));
        var times = new double[keys.size()];
        var values = new double[keys.size()][];
        for (var i = 0; i < keys.size(); i++) {
            times[i] = Double.parseDouble(keys.get(i));
            values[i] = plain(track.get(keys.get(i)));
        }
        var before = worstStep(times, values, values);
        // Spikes first (by orientation, so the forms do not matter); the blend is in the previous key's form.
        var post = new double[values.length][];
        var spiked = new boolean[values.length];
        for (var i = 0; i < values.length; i++) {
            post[i] = values[i];
        }
        for (var i = 1; i + 1 < values.length; i++) {
            double[] previous = post[i - 1], current = values[i], next = values[i + 1];
            if (previous == null || current == null || next == null) {
                continue;
            }
            double in = turn(previous, current), out = turn(current, next), across = turn(previous, next);
            if (in >= SPIKE_TURN && out >= SPIKE_TURN && across <= 0.5 * Math.min(in, out)) {
                var target = nearest(next, previous);
                var share = (times[i] - times[i - 1]) / (times[i + 1] - times[i - 1]);
                var blend = new double[3];
                for (var axis = 0; axis < 3; axis++) {
                    blend[axis] = MotionRules.round(previous[axis] + (target[axis] - previous[axis]) * share, 4);
                }
                post[i] = blend;
                spiked[i] = true;
            }
        }
        // Wraps: the key is reached in the previous key's form ("pre") and left in its own ("post"), so the blend
        // takes the short way and the form switches at the key, where both forms are the same orientation.
        var pre = post.clone();
        var wrapped = new boolean[values.length];
        for (var i = 1; i < values.length; i++) {
            double[] previous = post[i - 1], current = post[i];
            if (previous == null || current == null) {
                continue;
            }
            if (jump(previous, current) > WRAP_JUMP && turn(previous, current) < WRAP_TURN) {
                var reached = nearest(current, previous);
                for (var axis = 0; axis < 3; axis++) {
                    reached[axis] = MotionRules.round(reached[axis], 4);
                }
                pre[i] = reached;
                wrapped[i] = true;
            }
        }
        var any = false;
        for (var i = 0; i < values.length; i++) {
            any |= spiked[i] || wrapped[i];
        }
        if (!any || worstStep(times, pre, post) > before) {
            return null;
        }
        var result = new JsonObject();
        for (var i = 0; i < keys.size(); i++) {
            var leave = spiked[i] ? array(post[i]) : track.get(keys.get(i)).deepCopy();
            if (wrapped[i]) {
                var key = new JsonObject();
                key.add("pre", array(pre[i]));
                key.add("post", leave);
                result.add(keys.get(i), key);
            } else {
                result.add(keys.get(i), leave);
            }
        }
        return result;
    }

    private static JsonArray array(double[] value) {
        var array = new JsonArray();
        for (var axis = 0; axis < 3; axis++) {
            array.add(new JsonPrimitive(value[axis]));
        }
        return array;
    }

    /** The Euler form of {@code value}'s orientation (itself or its pole flip, any 360 steps) nearest {@code to}. */
    private static double[] nearest(double[] value, double[] to) {
        double[] best = null;
        var bestJump = Double.MAX_VALUE;
        for (var form : List.of(value, new double[] {value[0] + 180, 180 - value[1], value[2] + 180})) {
            var candidate = new double[3];
            for (var axis = 0; axis < 3; axis++) {
                candidate[axis] = form[axis] - 360 * Math.rint((form[axis] - to[axis]) / 360);
            }
            var candidateJump = jump(candidate, to);
            if (candidateJump < bestJump) {
                best = candidate;
                bestJump = candidateJump;
            }
        }
        return best;
    }

    private static double jump(double[] a, double[] b) {
        return Math.max(Math.abs(a[0] - b[0]), Math.max(Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2])));
    }

    /** The largest Euler step per 30 fps frame, each blend from a key's leaving value to the next key's reached one. */
    private static double worstStep(double[] times, double[][] reached, double[][] left) {
        var worst = 0.0;
        for (var i = 1; i < reached.length; i++) {
            if (left[i - 1] != null && reached[i] != null) {
                worst = Math.max(worst, jump(left[i - 1], reached[i]) / Math.max((times[i] - times[i - 1]) * 30, 1e-9));
            }
        }
        return worst;
    }

    /** The angle in degrees between two keys' orientations (Euler ZYX, x and y negated as RawBoneKeyFrame). */
    private static double turn(double[] a, double[] b) {
        double[] p = matrix(a), q = matrix(b);
        var trace = 0.0;
        for (var i = 0; i < 9; i++) {
            trace += p[i] * q[i];
        }
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (trace - 1) / 2))));
    }

    private static double[] matrix(double[] euler) {
        double x = -Math.toRadians(euler[0]), y = -Math.toRadians(euler[1]), z = Math.toRadians(euler[2]);
        double cx = Math.cos(x), sx = Math.sin(x), cy = Math.cos(y), sy = Math.sin(y), cz = Math.cos(z), sz = Math.sin(z);
        // Rz * Ry * Rx, row major.
        return new double[] {
            cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx,
            sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx,
            -sy, cy * sx, cy * cx};
    }

    private static double[] plain(JsonElement key) {
        if (!(key instanceof JsonArray array) || array.size() != 3) {
            return null;
        }
        var value = new double[3];
        for (var axis = 0; axis < 3; axis++) {
            if (!(array.get(axis) instanceof JsonPrimitive primitive) || !primitive.isNumber()) {
                return null;
            }
            value[axis] = primitive.getAsDouble();
        }
        return value;
    }
}
