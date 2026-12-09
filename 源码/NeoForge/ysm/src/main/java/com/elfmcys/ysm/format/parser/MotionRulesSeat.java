package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Seated clips that put an imported humanoid's seat on the vehicle's. Every vehicle (boat, minecart, horse, pig,
 * Create's seats and other mods' chairs) puts its rider so the point {@value #SEAT_HEIGHT} blocks above the rider's
 * feet rests on the seat (the player's vehicle attachment on 1.21; 1.20.1's riding offsets put the same point there
 * to within 0.04 block): the vanilla player's thighs. An imported humanoid stands two blocks tall with its hips about
 * a block up, so the clips that seat it must lower its body that much more than the builtin clips lower YSM's
 * default model.
 * <ul>
 * <li>Sitting (YSM's sit, which {@code StagePlayback} plays as stage:seat_low / medium / high, each in, loop and
 * out): the reference's pelvis height went with its own chairs, so the stage rules leave AllBody's height out and the
 * body sat at standing height, its seat 0.3 to 0.5 block above the vehicle's (VRM and PMX alike). Here AllBody drops
 * by what puts the loop's seat on the vehicle's, through the sitting down and the getting up with the thighs' bend.
 * The shipped overlays' copies of the earlier clips give way ({@link ImportMotionDefaults#withoutSuperseded}).</li>
 * <li>boat, ride and ride_pig (boats, saddled mounts, pigs): no import made them, so YSM played the builtin default
 * model's, whose 3 to 6 pixel body drop seats its 12-pixel legs; an imported body sat up to 0.2 block above a boat's
 * floor. Here they are the builtin clips with that drop set for this body.</li>
 * </ul>
 * The seat is the lowest point near the hips (pelvis and upper thighs, from {@value #BELOW} of the thigh below the
 * hips' joints to {@value #ABOVE} above at rest, cloth, trunk and shins left out) in the clip's pose, over its length.
 */
final class MotionRulesSeat {
    /** Height above the rider's feet that rests on the seat, blocks. */
    static final float SEAT_HEIGHT = 0.6f;
    /** The vehicle clips YSM plays by name (VehiclePredicate) that no import makes. */
    static final List<String> VEHICLE_CLIPS = List.of("boat", "ride", "ride_pig");
    /** The bone whose position channel carries each vehicle clip's drop in the builtin clip. */
    private static final Map<String, String> VEHICLE_DROP = Map.of("boat", "AllBody", "ride", "AllBody", "ride_pig",
        "Root");
    private static final String[] SIZES = {"low", "medium", "high"};
    private static final String PREFIX = "stage:seat_";
    private static final String BODY = "AllBody";
    /** The seat region at rest, as shares of the thigh below and above the hips' joints. */
    private static final float BELOW = 0.4f;
    private static final float ABOVE = 0.25f;
    /** Times sampled per clip when looking for its seat. */
    private static final int SAMPLES = 24;

    private MotionRulesSeat() {}

    /**
     * Seats the rule clips in place (see the class): the stage seats' AllBody drop, and the vehicle clips added (as
     * whole clips) unless the rules have them. body: the finished body's measures and mesh points
     * ({@link HumanoidImport#proneBody}). Returns, per stage seat it changed, the canonical hash of the clip before:
     * the form the shipped overlays carry, which then gives way to the changed clip.
     */
    static Map<String, Set<String>> seat(JsonObject rules, HumanoidMotion.ProneBody body) {
        var before = new LinkedHashMap<String, Set<String>>();
        var target = new EndfieldLocomotion.Target(body.skeleton());
        var points = seatPoints(body);
        if (points.isEmpty()) {
            return before;
        }
        var seat = SEAT_HEIGHT * body.pixelsPerBlock();
        for (var size : SIZES) {
            var loop = clip(rules, PREFIX + size + "_loop");
            if (loop == null) {
                continue;
            }
            var drop = lowest(target, points, loop) - seat;
            var flexed = flex(loop, 0f);
            for (var part : new String[] {"in", "loop", "out"}) {
                var name = PREFIX + size + "_" + part;
                var clip = clip(rules, name);
                if (clip == null) {
                    continue;
                }
                var hash = ImportMotionDefaults.canonicalHash(clip);
                var bones = clip.getAsJsonObject("bones");
                var allBody = bones.getAsJsonObject(BODY);
                if (allBody == null) {
                    allBody = new JsonObject();
                    bones.add(BODY, allBody);
                }
                allBody.add("position", part.equals("loop") ? vector(-drop)
                    : sitting(clip, drop, flexed, part.equals("in")));
                before.put(name, Set.of(hash));
            }
        }
        for (var name : VEHICLE_CLIPS) {
            if (rules.has(name)) {
                continue;
            }
            var clip = HumanoidMotion.defaultClip(name);
            var bone = clip.getAsJsonObject("bones").getAsJsonObject(VEHICLE_DROP.get(name));
            var given = PosedSkeleton.sample(bone.get("position"), 0f);
            if (given == null) {
                given = new float[3];
            }
            var drop = lowest(target, points, clip) - seat;
            bone.add("position", position(given[0], given[1] - drop, given[2]));
            clip.addProperty(AnimationOverlay.MODE_KEY, AnimationOverlay.REPLACE);
            rules.add(name, clip);
        }
        return before;
    }

    /**
     * AllBody's height through sitting down (in) or getting up: the drop by the thighs' bend between the clip's
     * standing end (its first key sitting down, its last getting up) and the loop's, at the thigh keys' times.
     */
    private static JsonObject sitting(JsonObject clip, float drop, @Nullable Float flexed, boolean in) {
        var times = new TreeMap<Float, String>();
        var bones = clip.getAsJsonObject("bones");
        for (var side : new String[] {"LeftLeg", "RightLeg"}) {
            var leg = bones.getAsJsonObject(side);
            if (leg != null && leg.get("rotation") != null && leg.get("rotation").isJsonObject()) {
                leg.getAsJsonObject("rotation").keySet().forEach(key -> times.put(Float.parseFloat(key), key));
            }
        }
        if (times.isEmpty()) {
            times.put(0f, MotionRules.fixed(0, 5));
        }
        var standing = flex(clip, in ? times.firstKey() : times.lastKey());
        var keys = new JsonObject();
        for (var time : times.entrySet()) {
            var bend = flex(clip, time.getKey());
            var share = flexed == null || standing == null || bend == null || Math.abs(flexed - standing) < 1e-3f
                ? 1f : Math.max(0f, Math.min(1f, (bend - standing) / (flexed - standing)));
            keys.add(time.getValue(), vector(-drop * share));
        }
        return keys;
    }

    /** The thighs' bend (their keys' mean X, degrees) at a time, or null without thigh keys. */
    @Nullable
    private static Float flex(JsonObject clip, float time) {
        var bones = clip.getAsJsonObject("bones");
        var sum = 0f;
        var count = 0;
        for (var side : new String[] {"LeftLeg", "RightLeg"}) {
            var leg = bones.getAsJsonObject(side);
            var value = leg == null ? null : PosedSkeleton.sample(leg.get("rotation"), time);
            if (value != null) {
                sum += value[0];
                count++;
            }
        }
        return count == 0 ? null : sum / count;
    }

    private static JsonArray vector(float height) {
        return position(0f, height, 0f);
    }

    private static JsonArray position(float x, float y, float z) {
        var result = new JsonArray();
        for (var value : new float[] {x, y, z}) {
            var rounded = MotionRules.round(value, 3);
            result.add(rounded == Math.rint(rounded) ? new JsonPrimitive((int)rounded) : new JsonPrimitive(rounded));
        }
        return result;
    }

    private static JsonObject clip(JsonObject rules, String name) {
        var clip = rules.get(name);
        return clip != null && clip.isJsonObject() && clip.getAsJsonObject().get("bones") != null
            && clip.getAsJsonObject().get("bones").isJsonObject() ? clip.getAsJsonObject() : null;
    }

    /**
     * The mesh points of the seat region: following the pelvis or a thigh (under AllBody, not the trunk above it nor
     * a shin), between BELOW and ABOVE of the thigh about the hips' joints at rest.
     */
    private static List<HumanoidMotion.Contact> seatPoints(HumanoidMotion.ProneBody body) {
        var skeleton = body.skeleton();
        var result = new ArrayList<HumanoidMotion.Contact>();
        if (!skeleton.containsKey(BODY) || !skeleton.containsKey("LeftLeg") || !skeleton.containsKey("RightLeg")) {
            return result;
        }
        var hips = (skeleton.get("LeftLeg").pivot().y + skeleton.get("RightLeg").pivot().y) / 2;
        var low = hips - BELOW * body.thigh();
        var high = hips + ABOVE * body.thigh();
        var seated = new HashMap<String, Boolean>();
        for (var contact : body.points()) {
            var y = contact.point().y;
            if (y >= low && y <= high && seated.computeIfAbsent(contact.bone(), bone -> inSeat(skeleton, bone))) {
                result.add(contact);
            }
        }
        return result;
    }

    /** Whether a bone moves with the pelvis or a thigh: under AllBody, not under the trunk or a shin. */
    private static boolean inSeat(Map<String, TaczRetarget.Bone> skeleton, String bone) {
        for (var current = bone; current != null; current = skeleton.containsKey(current)
            ? skeleton.get(current).parent() : null) {
            switch (current) {
                case "UpBody", "UpperBody", "LeftLowerLeg", "RightLowerLeg" -> {
                    return false;
                }
                case BODY -> {
                    return true;
                }
                default -> {
                }
            }
        }
        return false;
    }

    /** The seat points' lowest height (pixels) posed by a clip, over its length. */
    private static float lowest(EndfieldLocomotion.Target target, List<HumanoidMotion.Contact> points,
        JsonObject clip) {
        var length = clip.has("animation_length") ? clip.get("animation_length").getAsFloat() : 0f;
        var low = Float.POSITIVE_INFINITY;
        var point = new Vector3f();
        for (var sample = 0; sample < (length > 0f ? SAMPLES : 1); sample++) {
            var pose = PosedSkeleton.of(target, numeric(clip.getAsJsonObject("bones")), length * sample / SAMPLES);
            var transforms = new HashMap<String, Matrix4f>();
            for (var contact : points) {
                if (!target.bones.containsKey(contact.bone())) {
                    continue;
                }
                low = Math.min(low,
                    transforms.computeIfAbsent(contact.bone(), pose::transform)
                        .transformPosition(contact.point(), point).y);
            }
        }
        return low;
    }

    /**
     * A copy of a clip's bones with every Molang term at 0: the builtin mount clips' bobbing ("a ? b" without an else,
     * which {@link NeutralMolang} does not read) moves the chest and head, never the seat.
     */
    private static JsonObject numeric(JsonObject bones) {
        var result = bones.deepCopy();
        zero(result);
        return result;
    }

    private static void zero(com.google.gson.JsonElement element) {
        if (element.isJsonObject()) {
            element.getAsJsonObject().entrySet().forEach(entry -> {
                if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()) {
                    entry.setValue(new JsonPrimitive(0));
                } else {
                    zero(entry.getValue());
                }
            });
        } else if (element.isJsonArray()) {
            var array = element.getAsJsonArray();
            for (var i = 0; i < array.size(); i++) {
                if (array.get(i).isJsonPrimitive() && array.get(i).getAsJsonPrimitive().isString()) {
                    array.set(i, new JsonPrimitive(0));
                } else {
                    zero(array.get(i));
                }
            }
        }
    }
}
