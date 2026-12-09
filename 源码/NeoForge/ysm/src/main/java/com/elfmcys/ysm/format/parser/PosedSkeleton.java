package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The imported skeleton posed by a clip at one time, as YSM renders it: each bone turns about its pivot by its local
 * rotation (keyframe degrees, x and y negated, added to the rest) after its position offset (keyframe pixels, x
 * negated); bones the clip does not key rest. Molang in a key counts at its neutral value.
 */
final class PosedSkeleton {
    final EndfieldLocomotion.Target target;
    /** Local rotations of the posed bones; the others rest. */
    final Map<String, Matrix3f> turns = new HashMap<>();
    final Map<String, Vector3f> offsets = new HashMap<>();

    PosedSkeleton(EndfieldLocomotion.Target target) {
        this.target = target;
    }

    /** Every bone of the skeleton that the clip's bones key, at time. */
    static PosedSkeleton of(EndfieldLocomotion.Target target, JsonObject bones, float time) {
        var pose = new PosedSkeleton(target);
        for (var entry : bones.entrySet()) {
            if (!target.bones.containsKey(entry.getKey()) || !entry.getValue().isJsonObject()) {
                continue;
            }
            var channels = entry.getValue().getAsJsonObject();
            var rotation = sample(channels.get("rotation"), time);
            if (rotation != null) {
                pose.turns.put(entry.getKey(), local(target, entry.getKey(), rotation));
            }
            var position = sample(channels.get("position"), time);
            if (position != null) {
                pose.offsets.put(entry.getKey(), new Vector3f(-position[0], position[1], position[2]));
            }
        }
        return pose;
    }

    /** A bone's world transform, its own turn and offset included. */
    Matrix4f transform(String bone) {
        var chain = new ArrayList<String>();
        for (String current = bone; current != null; current = target.bone(current).parent()) {
            chain.add(0, current);
        }
        var result = new Matrix4f();
        for (var name : chain) {
            var pivot = target.pivot(name);
            var offset = offsets.get(name);
            if (offset != null) {
                result.translate(offset);
            }
            result.translate(pivot).mul(new Matrix4f().set(turns.getOrDefault(name, target.rest(name))))
                .translate(-pivot.x, -pivot.y, -pivot.z);
        }
        return result;
    }

    /** Where a bone's pivot is. */
    Vector3f joint(String bone) {
        return transform(bone).transformPosition(target.pivot(bone));
    }

    /** A bone's world rotation. */
    Matrix3f rotation(String bone) {
        return transform(bone).get3x3(new Matrix3f());
    }

    /** The world rotation of a bone's parent (identity for the root). */
    Matrix3f parentRotation(String bone) {
        var parent = target.bone(bone).parent();
        return parent == null ? new Matrix3f() : rotation(parent);
    }

    /** A bone's local rotation for a keyframe (degrees, x and y negated, added to the rest). */
    static Matrix3f local(EndfieldLocomotion.Target target, String bone, float[] key) {
        var rest = target.bone(bone).rest();
        return new Matrix3f().rotationZYX(rest.z + (float)Math.toRadians(key[2]),
            rest.y - (float)Math.toRadians(key[1]), rest.x - (float)Math.toRadians(key[0]));
    }

    /**
     * A channel's value at time as numbers, Molang at its neutral value: a constant vector, or keys blended linearly
     * from one key's leaving side (post) to the next key's arriving side (pre), the first and last held beyond them;
     * null without a channel.
     */
    @Nullable
    static float[] sample(@Nullable JsonElement channel, float time) {
        if (channel == null) {
            return null;
        }
        if (channel.isJsonArray()) {
            return vector(channel);
        }
        if (!channel.isJsonObject()) {
            return null;
        }
        var object = channel.getAsJsonObject();
        if (object.has("vector")) {
            return vector(object.get("vector"));
        }
        if (object.has("pre") || object.has("post")) {
            return side(object, "post");
        }
        var keys = new TreeMap<Float, JsonElement>();
        object.entrySet().forEach(key -> keys.put(Float.parseFloat(key.getKey()), key.getValue()));
        if (keys.isEmpty()) {
            return null;
        }
        var before = keys.floorEntry(time);
        var after = keys.higherEntry(time);
        if (before == null) {
            return side(keys.firstEntry().getValue(), "pre");
        }
        var from = side(before.getValue(), "post");
        if (after == null || from == null) {
            return from;
        }
        var to = side(after.getValue(), "pre");
        if (to == null) {
            return from;
        }
        var share = (time - before.getKey()) / (after.getKey() - before.getKey());
        return new float[] {from[0] + (to[0] - from[0]) * share, from[1] + (to[1] - from[1]) * share,
            from[2] + (to[2] - from[2]) * share};
    }

    @Nullable
    private static float[] side(JsonElement key, String side) {
        if (key.isJsonArray()) {
            return vector(key);
        }
        if (key.isJsonObject()) {
            var sides = key.getAsJsonObject();
            var value = sides.has(side) ? sides.get(side) : sides.has("post") ? sides.get("post") : sides.get("pre");
            return value == null ? null : vector(value);
        }
        return null;
    }

    @Nullable
    private static float[] vector(JsonElement element) {
        if (!element.isJsonArray() || element.getAsJsonArray().size() != 3) {
            return null;
        }
        var array = element.getAsJsonArray();
        var out = new float[3];
        for (var i = 0; i < 3; i++) {
            var value = array.get(i).getAsJsonPrimitive();
            out[i] = value.isNumber() ? value.getAsFloat() : NeutralMolang.evaluate(value.getAsString());
        }
        return out;
    }
}
