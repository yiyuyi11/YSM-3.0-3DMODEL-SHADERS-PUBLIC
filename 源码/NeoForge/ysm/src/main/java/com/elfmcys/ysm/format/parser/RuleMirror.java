package com.elfmcys.ysm.format.parser;

import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.RADIANS;
import static com.elfmcys.ysm.format.parser.MotionRulesStageMath.SIGN;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * The mirror image of a rule clip across the body's middle plane (model x negated): what the left side did the right
 * side does, every turn reflected. Endfield mirrors its left-lead locomotion clips at run time; the rules mirror the
 * jump clips the same way ({@link MotionRulesStageJump}) so a jump can lead with either side.
 *
 * <p>
 * The reflection works on turns against the rest pose, in model space: a bone's key is its local turn d against its
 * rest, seen from its parent's rest frame P as e = P d P^-1; the image of the partner's e is M e M (M the reflection,
 * a quaternion (x, -y, -z, w)), taken back into the bone's own parent rest frame. So the rest turns need not be mirror
 * images of each other (they are on a mirror-symmetric rig, where a key (x, y, z) simply becomes (x, -y, -z)); only the
 * rest shape must be symmetric. Of the two Euler forms of each result the one nearest (x, -y, -z) of the source key is
 * written, so keys stay continuous. Centre bones reflect onto themselves; a bone's partner is found by its name
 * (Left / Right, _L_ / _R_, L / R, 左 / 右, Lf / Rt).
 */
final class RuleMirror {
    /** The image of clip "x" is "x" + this: the source clips lead with the left side. */
    static final String SUFFIX = "_r";
    private static final String[][] SWAPS = {{"Left", "Right"}, {"left", "right"}, {"_L_", "_R_"}, {" L ", " R "},
        {".L.", ".R."}, {"左", "右"}, {"Lf", "Rt"}};

    private RuleMirror() {}

    /**
     * The mirror image of a clip of rotation channels (literal keys, the pre / post form included); null when it holds
     * another channel or a Molang key, which the reflection does not cover.
     */
    @Nullable
    static JsonObject clip(JsonObject clip, Map<String, RuleRig.Joint> sk) {
        var bones = clip.getAsJsonObject("bones");
        if (bones == null) {
            return null;
        }
        var mirrored = new JsonObject();
        for (var bone : bones.entrySet()) {
            var channels = bone.getValue().getAsJsonObject();
            var target = partner(bone.getKey(), sk);
            var image = new JsonObject();
            for (var channel : channels.entrySet()) {
                if (!channel.getKey().equals("rotation") || !sk.containsKey(bone.getKey()) || !sk.containsKey(target)) {
                    return null;
                }
                var track = track(channel.getValue(), sk.get(bone.getKey()), sk.get(target), sk);
                if (track == null) {
                    return null;
                }
                image.add("rotation", track);
            }
            mirrored.add(target, image);
        }
        var result = new JsonObject();
        for (var entry : clip.entrySet()) {
            result.add(entry.getKey(), entry.getKey().equals("bones") ? mirrored : entry.getValue().deepCopy());
        }
        return result;
    }

    /** A bone's mirror partner by name (itself for a centre bone or one without a partner in the skeleton). */
    static String partner(String bone, Map<String, RuleRig.Joint> sk) {
        for (var swap : SWAPS) {
            for (var side = 0; side < 2; side++) {
                var from = swap[side];
                if (bone.contains(from)) {
                    var other = bone.replace(from, swap[1 - side]);
                    if (sk.containsKey(other)) {
                        return other;
                    }
                }
            }
        }
        // A side letter at either end: Clavicle_L, L_Arm.
        for (var side = 0; side < 2; side++) {
            String from = side == 0 ? "L" : "R", to = side == 0 ? "R" : "L";
            if (bone.endsWith("_" + from) && sk.containsKey(bone.substring(0, bone.length() - 1) + to)) {
                return bone.substring(0, bone.length() - 1) + to;
            }
            if (bone.startsWith(from + "_") && sk.containsKey(to + bone.substring(1))) {
                return to + bone.substring(1);
            }
        }
        return bone;
    }

    /** A rotation track (keys or a constant) of the source bone as the target bone's image; null for Molang. */
    @Nullable
    private static JsonElement track(JsonElement track, RuleRig.Joint source, RuleRig.Joint target,
        Map<String, RuleRig.Joint> sk) {
        var frames = new Frames(source, target, sk);
        if (track.isJsonArray()) {
            return frames.key(track.getAsJsonArray());
        }
        if (!track.isJsonObject()) {
            return null;
        }
        var result = new JsonObject();
        for (var key : track.getAsJsonObject().entrySet()) {
            JsonElement image;
            if (key.getValue().isJsonArray()) {
                image = frames.key(key.getValue().getAsJsonArray());
            } else if (key.getValue().isJsonObject()) {
                var forms = new JsonObject();
                for (var form : key.getValue().getAsJsonObject().entrySet()) {
                    var value = form.getValue().isJsonArray() ? frames.key(form.getValue().getAsJsonArray())
                        : form.getValue().isJsonPrimitive() && form.getValue().getAsJsonPrimitive().isString()
                            && form.getKey().equals("lerp_mode") ? form.getValue() : null;
                    if (value == null) {
                        return null;
                    }
                    forms.add(form.getKey(), value);
                }
                image = forms;
            } else {
                image = null;
            }
            if (image == null) {
                return null;
            }
            result.add(key.getKey(), image);
        }
        return result;
    }

    /** The rest frames of a source bone and its image. */
    private static final class Frames {
        private final RuleRig.Joint source, target;
        private final double[] sourceParent, targetParent;

        Frames(RuleRig.Joint source, RuleRig.Joint target, Map<String, RuleRig.Joint> sk) {
            this.source = source;
            this.target = target;
            sourceParent = MotionRulesStageMath.world(source.parent(), sk, Map.of())[0];
            targetParent = MotionRulesStageMath.world(target.parent(), sk, Map.of())[0];
        }

        /** One key [x, y, z] (degrees) of the source as the target's; null for Molang. */
        @Nullable
        JsonArray key(JsonArray key) {
            if (key.size() != 3) {
                return null;
            }
            var degrees = new double[3];
            var integral = true;
            for (var i = 0; i < 3; i++) {
                var value = key.get(i);
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                    return null;
                }
                degrees[i] = value.getAsDouble();
                integral &= value.getAsString().indexOf('.') < 0 && value.getAsString().indexOf('e') < 0;
            }
            // e = P d P^-1 of the source, reflected, then seen from the target's parent rest frame.
            var local = MotionRulesStageMath.local(source.restEuler(), degrees);
            var turn = RuleRig.mul(RuleRig.mul(sourceParent, RuleRig.mul(local, RuleRig.inv(source.rest()))),
                RuleRig.inv(sourceParent));
            var reflected = new double[] {turn[0], -turn[1], -turn[2], turn[3]};
            var image = RuleRig.mul(RuleRig.mul(RuleRig.mul(RuleRig.inv(targetParent), reflected), targetParent),
                target.rest());
            var near = new double[] {degrees[0], -degrees[1], -degrees[2]};
            var first = RuleRig.toEuler(image);
            var best = keyNear(first, near);
            var second = keyNear(new double[] {first[0] + Math.PI, Math.PI - first[1], first[2] + Math.PI}, near);
            if (distance(second, near) < distance(best, near)) {
                best = second;
            }
            var result = new JsonArray();
            for (var value : best) {
                var rounded = RuleRig.round(value, 3);
                if (integral && rounded == Math.rint(rounded)) {
                    result.add((long)rounded);
                } else {
                    result.add(rounded == 0 ? 0.0 : rounded);
                }
            }
            return result;
        }

        /** An Euler form (radians, extrinsic xyz) as the target's key degrees, each within half a turn of near's. */
        private double[] keyNear(double[] euler, double[] near) {
            var key = new double[3];
            for (var i = 0; i < 3; i++) {
                var value = (euler[i] - target.restEuler()[i]) * RADIANS * SIGN[i];
                key[i] = value + 360 * Math.rint((near[i] - value) / 360);
            }
            return key;
        }
    }

    private static double distance(double[] a, double[] b) {
        return Math.abs(a[0] - b[0]) + Math.abs(a[1] - b[1]) + Math.abs(a[2] - b[2]);
    }
}
